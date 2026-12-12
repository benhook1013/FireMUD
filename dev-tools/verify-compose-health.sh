#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
if (( $# > 0 )); then
  COMPOSE_FILES=("$@")
else
  COMPOSE_FILES=(-f "$ROOT_DIR/docker/docker-compose.yml" -f "$ROOT_DIR/docker/docker-compose.override.yml")
fi
# Game Session starts only after Account publishes its first JWT signer, and signer readiness waits
# out the 300 s maximum validator JWKS cache age (AccountJwtReadinessProbeRepository) first.
WAIT_TIMEOUT_SECONDS="${SMOKE_HEALTH_TIMEOUT_SECONDS:-600}"
POLL_INTERVAL_SECONDS="${SMOKE_HEALTH_POLL_INTERVAL_SECONDS:-5}"
REQUIRED_SERVICES=(
  account-service
  automation-scripting-service
  entity-management-service
  game-design-service
  game-logic-service
  game-session-service
  gateway
  logging-admin-service
  minio
  postgres
  redis-cache
  redis-coord
  social-groups-service
  tcp-proxy-service
  world-management-service
)

# Only a PR carrying the canonical-play-transition label sets this. Gateway and TCP Proxy then
# correctly report OUT_OF_SERVICE until PLAY lands; the wait accepts that state only when liveness
# is UP and the readiness body names the gameplay route, and nothing else, as out of service.
PLAY_TRANSITION_READINESS="${FIREMUD_SMOKE_CANONICAL_PLAY_TRANSITION:-false}"
case "$PLAY_TRANSITION_READINESS" in
  true|false) ;;
  *)
    echo "FIREMUD_SMOKE_CANONICAL_PLAY_TRANSITION must be true or false." >&2
    exit 1
    ;;
esac

status_file="$(mktemp)"
transition_file="$(mktemp)"
trap 'rm -f "$status_file" "$transition_file"' EXIT

# Prints nothing and succeeds only for the gameplay-route-only OUT_OF_SERVICE state.
gameplay_transition_ready() {
  local service="$1" component dependency liveness readiness
  case "$service" in
    gateway) component=gameplayRouteReadiness dependency=gameplayRoute ;;
    tcp-proxy-service) component=trafficAdmissionReadiness dependency=gatewayGameplayPath ;;
    *) return 1 ;;
  esac
  liveness="$(docker compose "${COMPOSE_FILES[@]}" exec -T "$service" \
    curl -fsS --max-time 5 http://localhost:8080/actuator/health/liveness)" || return 1
  readiness="$(docker compose "${COMPOSE_FILES[@]}" exec -T "$service" \
    curl -sS --max-time 5 -w '\n%{http_code}' http://localhost:8080/actuator/health/readiness)" || return 1
  python3 - "$component" "$dependency" "$liveness" "$readiness" <<'PY'
import json
import sys

component, dependency, liveness, readiness = sys.argv[1:]
body, _, code = readiness.rpartition("\n")
try:
    live = json.loads(liveness)
    ready = json.loads(body)
except ValueError:
    sys.exit(1)
if live.get("status") != "UP" or code != "503" or ready.get("status") != "OUT_OF_SERVICE":
    sys.exit(1)
components = ready.get("components")
if not isinstance(components, dict) or component not in components:
    sys.exit(1)
for name, entry in components.items():
    expected = "OUT_OF_SERVICE" if name == component else "UP"
    if not isinstance(entry, dict) or entry.get("status") != expected:
        sys.exit(1)
details = components[component].get("details")
if not isinstance(details, dict) or details.get("failingDependency") != dependency:
    sys.exit(1)
dependencies = details.get("dependencies")
if not isinstance(dependencies, dict) or dependency not in dependencies:
    sys.exit(1)
for name, entry in dependencies.items():
    if not isinstance(entry, dict) or (entry.get("status") == "UP") == (name == dependency):
        sys.exit(1)
PY
}

deadline=$((SECONDS + WAIT_TIMEOUT_SECONDS))

while (( SECONDS < deadline )); do
  if docker compose "${COMPOSE_FILES[@]}" ps --format json >"$status_file"; then
    if python3 - "$status_file" "$PLAY_TRANSITION_READINESS" "$transition_file" "${REQUIRED_SERVICES[@]}" <<'PY'
import json
import pathlib
import sys

status_path = pathlib.Path(sys.argv[1])
play_transition = sys.argv[2] == "true"
transition_path = pathlib.Path(sys.argv[3])
required = sys.argv[4:]
transition = []

services = {}
for raw_line in status_path.read_text().splitlines():
    line = raw_line.strip()
    if not line:
        continue
    entry = json.loads(line)
    services[entry["Service"]] = entry

missing = []
not_ready = []
for service in required:
    entry = services.get(service)
    if entry is None:
        missing.append(service)
        continue
    state = entry.get("State", "")
    health = entry.get("Health", "")
    if (play_transition and service in ("gateway", "tcp-proxy-service")
            and state == "running" and health in ("starting", "unhealthy")):
        # Checked by the caller against the live readiness body.
        transition.append(service)
        continue
    if state != "running" or health != "healthy":
        rendered = f"{service}: state={state or 'unknown'}"
        if health:
            rendered += f", health={health}"
        status = entry.get("Status")
        if status:
            rendered += f", status={status}"
        not_ready.append(rendered)

if missing or not_ready:
    if missing:
        print("Missing required services:")
        for service in missing:
            print(f"  - {service}")
    if not_ready:
        print(f"Services not healthy yet ({len(not_ready)} pending):")
        for line in not_ready:
            print(f"  - {line}")
    sys.exit(1)

transition_path.write_text("".join(f"{service}\n" for service in transition))
if transition:
    sys.exit(0)
print("All required compose services are running and healthy.")
PY
    then
      transition_ready=true
      while IFS= read -r service; do
        if ! gameplay_transition_ready "$service"; then
          echo "$service is not yet out of service for the gameplay route alone."
          transition_ready=false
        fi
      done <"$transition_file"
      if [[ "$transition_ready" == true ]]; then
        if [[ -s "$transition_file" ]]; then
          echo "All required compose services are healthy, except gateway/TCP Proxy readiness OUT_OF_SERVICE for the gameplay route alone (canonical PLAY transition)."
        fi
        exit 0
      fi
    fi
  fi

  sleep "$POLL_INTERVAL_SECONDS"
done

echo "Timed out waiting for required compose services to become healthy."
docker compose "${COMPOSE_FILES[@]}" ps
echo
echo "Recent logs for required services that are missing, not running, or not healthy:"
python3 - "$status_file" "${REQUIRED_SERVICES[@]}" <<'PY' | while IFS= read -r service; do
import json
import pathlib
import sys

status_path = pathlib.Path(sys.argv[1])
required = sys.argv[2:]

services = {}
if status_path.exists():
    for raw_line in status_path.read_text().splitlines():
        line = raw_line.strip()
        if not line:
            continue
        entry = json.loads(line)
        services[entry["Service"]] = entry

for service in required:
    entry = services.get(service)
    if entry is None or entry.get("State") != "running" or entry.get("Health") != "healthy":
        print(service)
PY
  echo
  echo "=== ${service} ==="
  docker compose "${COMPOSE_FILES[@]}" logs --tail 80 "$service" || true
done

exit 1
