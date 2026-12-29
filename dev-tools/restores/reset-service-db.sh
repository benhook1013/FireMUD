#!/usr/bin/env bash
# Reset one service's local PostgreSQL state by dropping the tables declared in
# that service's migrations plus the service's Flyway history table, then rerun
# the service's Flyway migrations.
#
# Usage:
#   reset-service-db.sh <service> [--dry-run]
#
# The script is local-development tooling for the shared docker compose Postgres
# stack. It does not touch other services' history tables.

set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
# shellcheck disable=SC1090,SC1091 # The helper path is resolved from this script.
source "$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)/closed-postgres.shlib"

declare -A SERVICE_PROJECT=(
  [account-service]=account-service
  [automation-scripting-service]=automation-scripting-service
  [entity-management-service]=entity-management-service
  [game-design-service]=game-design-service
  [game-logic-service]=game-logic-service
  [game-session-service]=game-session-service
  [gateway]=spring-cloud-gateway
  [logging-admin-service]=logging-admin-service
  [social-groups-service]=social-groups-service
  [spring-cloud-gateway]=spring-cloud-gateway
  [tcp-proxy-service]=tcp-proxy-service
  [world-management-service]=world-management-service
)

declare -A SERVICE_COMPOSE=(
  [account-service]=account-service
  [automation-scripting-service]=automation-scripting-service
  [entity-management-service]=entity-management-service
  [game-design-service]=game-design-service
  [game-logic-service]=game-logic-service
  [game-session-service]=game-session-service
  [gateway]=gateway
  [logging-admin-service]=logging-admin-service
  [social-groups-service]=social-groups-service
  [spring-cloud-gateway]=gateway
  [tcp-proxy-service]=tcp-proxy-service
  [world-management-service]=world-management-service
)

declare -A SERVICE_FLYWAY_TABLE=(
  [account-service]=flyway_schema_history_account_service
  [automation-scripting-service]=flyway_schema_history_automation_scripting_service
  [entity-management-service]=flyway_schema_history_entity_management_service
  [game-design-service]=flyway_schema_history_game_design_service
  [game-logic-service]=flyway_schema_history_game_logic_service
  [game-session-service]=flyway_schema_history_game_session_service
  [gateway]=flyway_schema_history_gateway
  [logging-admin-service]=flyway_schema_history_logging_admin_service
  [social-groups-service]=flyway_schema_history_social_groups_service
  [spring-cloud-gateway]=flyway_schema_history_gateway
  [tcp-proxy-service]=flyway_schema_history_tcp_proxy_service
  [world-management-service]=flyway_schema_history_world_management_service
)

declare -A SERVICE_SCHEMA_NAME=(
  [account-service]=account_service
  [automation-scripting-service]=automation_scripting_service
  [entity-management-service]=entity_management_service
  [game-design-service]=game_design_service
  [game-logic-service]=game_logic_service
  [game-session-service]=game_session_service
  [gateway]=gateway
  [logging-admin-service]=logging_admin_service
  [social-groups-service]=social_groups_service
  [spring-cloud-gateway]=gateway
  [tcp-proxy-service]=tcp_proxy_service
  [world-management-service]=world_management_service
)

usage() {
  cat <<'EOF'
Usage: reset-service-db.sh <service> [--dry-run]

Known services:
  account-service
  automation-scripting-service
  entity-management-service
  game-design-service
  game-logic-service
  game-session-service
  gateway
  logging-admin-service
  social-groups-service
  spring-cloud-gateway
  tcp-proxy-service
  world-management-service

--dry-run prints the derived destructive scope without touching the database.
EOF
}

quote_identifier() {
  local identifier="$1"
  local quoted=()
  IFS='.' read -r -a quoted <<<"$identifier"

  local part
  local result=""
  for part in "${quoted[@]}"; do
    if [[ -z "$result" ]]; then
      result="\"$part\""
    else
      result+=".\"$part\""
    fi
  done
  printf '%s' "$result"
}

discover_owned_tables() {
  local migration_dir="$1"
  python3 - "$migration_dir" <<'PY'
import pathlib
import re
import sys

migration_dir = pathlib.Path(sys.argv[1])
pattern = re.compile(
    r"^\s*CREATE\s+TABLE(?:\s+IF\s+NOT\s+EXISTS)?\s+"
    r"(?:(?P<schema>[A-Za-z_][A-Za-z0-9_]*)\.)?"
    r"(?P<table>[A-Za-z_][A-Za-z0-9_]*)\b",
    re.IGNORECASE,
)

tables = []
seen = set()
for path in sorted(migration_dir.rglob("*.sql")):
    for line in path.read_text(encoding="utf-8").splitlines():
        match = pattern.match(line)
        if match is None:
            continue
        if match.group("schema"):
            table = f'{match.group("schema")}.{match.group("table")}'
        else:
            table = match.group("table")
        if table in seen:
            continue
        seen.add(table)
        tables.append(table)

for table in tables:
    print(table)
PY
}

service_uses_saga_migrations() {
  local project="$1"
  local application_file="$ROOT_DIR/services/$project/src/main/resources/application.yml"
  [[ -f "$application_file" ]] && grep -Fq 'classpath:db/migration/saga' "$application_file"
}

append_unique_tables() {
  local -n target_ref="$1"
  shift

  local table
  for table in "$@"; do
    [[ -z "$table" ]] && continue
    if [[ " ${target_ref[*]} " == *" $table "* ]]; then
      continue
    fi
    target_ref+=("$table")
  done
}

qualify_table_for_schema() {
  local schema_name="$1"
  local table_name="$2"

  if [[ "$table_name" == *.* ]]; then
    printf '%s' "$table_name"
  else
    printf '%s.%s' "$schema_name" "$table_name"
  fi
}

SERVICE="${1:-}"
DRY_RUN=0

if [[ $# -lt 1 ]]; then
  usage
  exit 1
fi

if [[ "$SERVICE" == "-h" || "$SERVICE" == "--help" ]]; then
  usage
  exit 0
fi

shift
while [[ $# -gt 0 ]]; do
  case "$1" in
    --dry-run)
      DRY_RUN=1
      ;;
    -h|--help)
      usage
      exit 0
      ;;
    *)
      echo "Unknown argument: $1" >&2
      usage
      exit 1
      ;;
  esac
  shift
done

PROJECT="${SERVICE_PROJECT[$SERVICE]:-}"
COMPOSE_SERVICE="${SERVICE_COMPOSE[$SERVICE]:-}"
HISTORY_TABLE="${SERVICE_FLYWAY_TABLE[$SERVICE]:-}"
SERVICE_SCHEMA_NAME_VALUE="${SERVICE_SCHEMA_NAME[$SERVICE]:-}"

if [[ -z "$PROJECT" || -z "$COMPOSE_SERVICE" || -z "$HISTORY_TABLE" || -z "$SERVICE_SCHEMA_NAME_VALUE" ]]; then
  echo "Unknown service: $SERVICE" >&2
  usage >&2
  exit 1
fi

MIGRATION_DIR="$ROOT_DIR/services/$PROJECT/src/main/resources/db/migration"
if [[ ! -d "$MIGRATION_DIR" ]]; then
  echo "No migration directory found for $SERVICE: $MIGRATION_DIR" >&2
  exit 1
fi

mapfile -t OWNED_TABLES < <(discover_owned_tables "$MIGRATION_DIR")

if service_uses_saga_migrations "$PROJECT"; then
  append_unique_tables OWNED_TABLES saga_instance saga_step
fi

QUALIFIED_HISTORY_TABLE="$(qualify_table_for_schema "$SERVICE_SCHEMA_NAME_VALUE" "$HISTORY_TABLE")"
QUALIFIED_OWNED_TABLES=()
for table in "${OWNED_TABLES[@]}"; do
  QUALIFIED_OWNED_TABLES+=("$(qualify_table_for_schema "$SERVICE_SCHEMA_NAME_VALUE" "$table")")
done

if [[ "$DRY_RUN" -eq 1 ]]; then
  echo "Service: $SERVICE"
  echo "Gradle project: $PROJECT"
  echo "Service schema: $SERVICE_SCHEMA_NAME_VALUE"
  echo "Flyway history table: $QUALIFIED_HISTORY_TABLE"
  echo "Owned tables:"
  if [[ "${#QUALIFIED_OWNED_TABLES[@]}" -eq 0 ]]; then
    echo "  (none discovered)"
  else
    printf '  %s\n' "${QUALIFIED_OWNED_TABLES[@]}"
  fi
  exit 0
fi

if ! command -v docker >/dev/null 2>&1; then
  echo "Error: docker is required" >&2
  exit 1
fi

GRADLEW="$ROOT_DIR/gradlew"
if [[ ! -x "$GRADLEW" ]]; then
  echo "Error: gradlew not found or not executable at $GRADLEW" >&2
  exit 1
fi

: "${FIREMUD_POSTGRES_PASSWORD:=firemud}"

# Both readiness and reset pass this selector to libpq inside Compose.
# Validate before stopping a service or acquiring the server-wide lock.
validate_compose_postgres_database "${FIREMUD_POSTGRES_DB:-}" || exit 1
if [[ "$SERVICE" == "account-service" ]] && ! restores_compose_postgres; then
  echo "Account's data can only be reset in the local Compose PostgreSQL; nothing was changed" >&2
  exit 1
fi
require_explicit_compose_target || exit 1

export FIREMUD_POSTGRES_HOST FIREMUD_POSTGRES_PORT FIREMUD_POSTGRES_DB FIREMUD_POSTGRES_USER FIREMUD_POSTGRES_PASSWORD
export FLYWAY_URL="jdbc:postgresql://${FIREMUD_POSTGRES_HOST}:${FIREMUD_POSTGRES_PORT}/${FIREMUD_POSTGRES_DB}"
export FLYWAY_USER="$FIREMUD_POSTGRES_USER"
export FLYWAY_PASSWORD="$FIREMUD_POSTGRES_PASSWORD"
export SERVICE_SCHEMA="$SERVICE_SCHEMA_NAME_VALUE"
export SPRING_FLYWAY_TABLE="$HISTORY_TABLE"
export FLYWAY_SCHEMAS="$SERVICE_SCHEMA_NAME_VALUE"
export FLYWAY_DEFAULT_SCHEMA="$SERVICE_SCHEMA_NAME_VALUE"
export FLYWAY_TABLE="$HISTORY_TABLE"

# A running service must already be associated with the selected database.
# Preserve its existing container configuration; rendering Compose with the
# workstation's host-side endpoint would change the service's own routing.
verify_reset_service_container() {
  local running="$1" observed details routing expected database_ip addresses entrypoint mounts
  # Docker 29 prints an unset IPv6 address as "invalid IP". JSON encodes it as an empty string.
  local ipv4_only='^([0-9]{1,3}[.]){3}[0-9]{1,3} ""$'
  local effective_database=firemud effective_user=firemud database_entries=0 user_entries=0 line
  local profile_entries=0 enabled_entries=0 schema_entries=0 override_schema_entries=0
  local declared_schema=public effective_schema=""
  if ! observed="$(compose_project ps -a -q "$COMPOSE_SERVICE" 2>/dev/null)" \
    || [[ "$observed" != "$COMPOSE_CONTAINER" ]] \
    || [[ ! "$COMPOSE_CONTAINER" =~ ^[a-f0-9]{64}$ ]] \
    || ! details="$(docker --context "$COMPOSE_TARGET_CONTEXT" inspect --type container \
      --format '{{.Id}}|{{.State.Running}}|{{index .Config.Labels "com.docker.compose.project"}}|{{index .Config.Labels "com.docker.compose.service"}}' "$COMPOSE_CONTAINER" 2>/dev/null)" \
    || [[ "$details" != "$COMPOSE_CONTAINER|$running|$COMPOSE_PROJECT_NAME|$COMPOSE_SERVICE" ]]; then
    compose_target_refusal "existing service container identity unavailable or ambiguous"
    return 1
  fi
  # The common application's actual properties are database/username, not
  # the Compose DB/USER aliases. Only the supported local launch shape and
  # explicitly matching effective properties (or their canonical defaults)
  # can establish an association. Never print other environment values.
  entrypoint="$(docker --context "$COMPOSE_TARGET_CONTEXT" inspect --type container \
    --format '{{if eq (json .Config.Entrypoint) "[\"/usr/local/bin/start-service.sh\"]"}}standard{{end}}' \
    "$COMPOSE_CONTAINER" 2>/dev/null)" || {
      compose_target_refusal "existing service launch unreadable"
      return 1
    }
  mounts="$(docker --context "$COMPOSE_TARGET_CONTEXT" inspect --type container \
    --format '{{range .Mounts}}{{if or (ne .Destination "/app/certs") .RW}}{{println "unsupported"}}{{end}}{{end}}' \
    "$COMPOSE_CONTAINER" 2>/dev/null)" || {
      compose_target_refusal "existing service configuration mounts unreadable"
      return 1
    }
  routing="$(docker --context "$COMPOSE_TARGET_CONTEXT" inspect --type container \
    --format '{{range .Config.Env}}{{ $key := index (split . "=") 0 }}{{if or (eq $key "FIREMUD_POSTGRES_HOST") (eq $key "FIREMUD_POSTGRES_PORT") (eq $key "FIREMUD_POSTGRES_DB") (eq $key "FIREMUD_POSTGRES_USER") (eq $key "FIREMUD_POSTGRES_DATABASE") (eq $key "FIREMUD_POSTGRES_USERNAME") (eq $key "SPRING_PROFILES_ACTIVE") (eq $key "FIREMUD_DATABASE_ENABLED") (eq $key "SERVICE_SCHEMA") (eq $key "FIREMUD_POSTGRES_SCHEMA")}}{{println .}}{{else if or (eq $key "SPRING_APPLICATION_JSON") (eq $key "SPRING_CONFIG_LOCATION") (eq $key "SPRING_CONFIG_ADDITIONAL_LOCATION") (eq $key "SPRING_CONFIG_IMPORT") (eq $key "SPRING_CONFIG_NAME") (eq $key "SPRING_PROFILES_INCLUDE") (and (ge (len $key) 22) (eq (slice $key 0 22) "SPRING_PROFILES_GROUP_")) (and (ge (len $key) 18) (eq (slice $key 0 18) "SPRING_DATASOURCE_")) (eq $key "SPRING_FLYWAY_URL") (eq $key "SPRING_FLYWAY_USER") (eq $key "JAVA_TOOL_OPTIONS") (eq $key "JDK_JAVA_OPTIONS") (eq $key "_JAVA_OPTIONS") (eq $key "JAVA_OPTS")}}{{println "unsupported-override"}}{{end}}{{end}}' \
    "$COMPOSE_CONTAINER" 2>/dev/null)" || {
      compose_target_refusal "existing service routing unreadable"
      return 1
    }
  if [[ "$entrypoint" != standard || -n "$mounts" ]]; then
    compose_target_refusal "existing service has an unsupported launch or configuration mount"
    return 1
  fi
  local -a declared=()
  while IFS= read -r line; do
    case "$line" in
      FIREMUD_POSTGRES_DATABASE=*) effective_database="${line#*=}"; database_entries=$((database_entries + 1)) ;;
      FIREMUD_POSTGRES_USERNAME=*) effective_user="${line#*=}"; user_entries=$((user_entries + 1)) ;;
      SPRING_PROFILES_ACTIVE=dev | SPRING_PROFILES_ACTIVE=local-fixture)
        profile_entries=$((profile_entries + 1)) ;;
      FIREMUD_DATABASE_ENABLED=true) enabled_entries=$((enabled_entries + 1)) ;;
      SERVICE_SCHEMA=*) declared_schema="${line#*=}"; schema_entries=$((schema_entries + 1)) ;;
      FIREMUD_POSTGRES_SCHEMA=*) effective_schema="${line#*=}"; override_schema_entries=$((override_schema_entries + 1)) ;;
      FIREMUD_POSTGRES_HOST=* | FIREMUD_POSTGRES_PORT=* | FIREMUD_POSTGRES_DB=* | FIREMUD_POSTGRES_USER=*)
        declared+=("$line") ;;
      *) compose_target_refusal "existing service configuration is unsupported or ambiguous"; return 1 ;;
    esac
  done <<<"$routing"
  if [[ "$override_schema_entries" -eq 0 ]]; then effective_schema="$declared_schema"; fi
  routing="$(printf '%s\n' "${declared[@]}" | LC_ALL=C sort)"
  expected="$(printf '%s\n' "FIREMUD_POSTGRES_HOST=postgres" "FIREMUD_POSTGRES_PORT=5432" \
    "FIREMUD_POSTGRES_DB=$FIREMUD_POSTGRES_DB" "FIREMUD_POSTGRES_USER=$FIREMUD_POSTGRES_USER" | LC_ALL=C sort)"
  if [[ "$routing" != "$expected" || "$effective_database" != "$FIREMUD_POSTGRES_DB" \
    || "$effective_user" != "$FIREMUD_POSTGRES_USER" || "$effective_schema" != "$SERVICE_SCHEMA_NAME_VALUE" ]] \
    || ((database_entries > 1 || user_entries > 1 || profile_entries > 1 || enabled_entries > 1 || schema_entries > 1 || override_schema_entries > 1)) \
    || ! database_ip="$(docker --context "$COMPOSE_TARGET_CONTEXT" inspect --type container \
      --format '{{range .NetworkSettings.Networks}}{{println .IPAddress (json .GlobalIPv6Address)}}{{end}}' \
      "$COMPOSE_TARGET_CONTAINER" 2>/dev/null)" \
    || [[ ! "$database_ip" =~ $ipv4_only ]]; then
    compose_target_refusal "existing service database routing or selected database address ambiguous"
    return 1
  fi
  database_ip="${database_ip%%[[:blank:]]*}"
  if [[ "$running" == true ]]; then
    addresses="$(docker --context "$COMPOSE_TARGET_CONTEXT" exec "$COMPOSE_CONTAINER" \
      getent ahosts postgres </dev/null 2>/dev/null | awk '{print $1}' | LC_ALL=C sort -u)" || {
        compose_target_refusal "existing service database address unreadable"
        return 1
      }
    if [[ "$addresses" != "$database_ip" ]]; then
      compose_target_refusal "existing service database address does not match the selected container"
      return 1
    fi
    COMPOSE_SERVICE_DATABASE_IP="$database_ip"
  elif [[ "$database_ip" != "$COMPOSE_SERVICE_DATABASE_IP" ]]; then
    compose_target_refusal "selected database address changed while the service was stopped"
    return 1
  fi
}

# The lock must cover service startup/stop, database closure and loading,
# schema repair and the final service restart, even for non-Account resets.
reset_service_db() {
  qualify_compose_postgres_target || return
  WAS_RUNNING=0
  if ! COMPOSE_CONTAINER="$(compose_project ps -q "$COMPOSE_SERVICE")"; then
    echo "Can't check whether $COMPOSE_SERVICE is running, so nothing was changed" >&2
    exit 1
  fi
  if [[ -z "$COMPOSE_CONTAINER" ]]; then
    compose_target_refusal "cannot establish association for stopped or missing service $COMPOSE_SERVICE in project $COMPOSE_PROJECT_NAME; have the owner start the correct service through the approved local procedure before retrying"
    return 1
  fi
  if [[ -n "$COMPOSE_CONTAINER" ]]; then
    verify_open_compose_postgres same || return
    verify_reset_service_container true || return
    WAS_RUNNING=1
    COMPOSE_OPERATION_MUTATED=1
    docker --context "$COMPOSE_TARGET_CONTEXT" stop "$COMPOSE_CONTAINER" >/dev/null
  fi

  SQL="CREATE SCHEMA IF NOT EXISTS $(quote_identifier "$SERVICE_SCHEMA_NAME_VALUE");"
  SQL+=$'\n'"DROP TABLE IF EXISTS $(quote_identifier "$QUALIFIED_HISTORY_TABLE") CASCADE;"
  for table in "${QUALIFIED_OWNED_TABLES[@]}"; do
    SQL+=$'\n'"DROP TABLE IF EXISTS $(quote_identifier "$table") CASCADE;"
  done

  reset_owned_tables() {
    # Read by compose_target_refusal in the sourced helper after this mutation.
    # shellcheck disable=SC2034
    COMPOSE_OPERATION_MUTATED=1
    compose_postgres_database "$FIREMUD_POSTGRES_DB" psql \
      -v ON_ERROR_STOP=1 -c "$SQL" >/dev/null
  }

  if [[ "$SERVICE" == "account-service" ]]; then
    _with_closed_compose_postgres_locked reset_owned_tables
  else
    verify_open_compose_postgres same || return
    reset_owned_tables
  fi

  verify_open_compose_postgres same || return
  "$GRADLEW" --no-configuration-cache ":$PROJECT:flywayMigrate"
  verify_open_compose_postgres same || return

  if [[ "$WAS_RUNNING" -eq 1 ]]; then
    verify_reset_service_container false || return
    docker --context "$COMPOSE_TARGET_CONTEXT" start "$COMPOSE_CONTAINER" >/dev/null
    verify_reset_service_container true || return
  fi

  echo "Reset complete for $SERVICE"
}

with_compose_postgres_lock reset_service_db
