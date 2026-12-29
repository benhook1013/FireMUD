#!/usr/bin/env bash
# Lightweight contract check for dev-tools/restores/reset-service-db.sh, and for every restore of
# Account's data keeping PostgreSQL closed to the network and restarting it before it opens.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCRIPT="$ROOT_DIR/dev-tools/restores/reset-service-db.sh"

account_output="$("$SCRIPT" account-service --dry-run)"
gateway_output="$("$SCRIPT" gateway --dry-run)"

grep -q "Flyway history table: account_service.flyway_schema_history_account_service" <<<"$account_output"
grep -q "  account_service.accounts" <<<"$account_output"
grep -q "  account_service.profiles" <<<"$account_output"

grep -q "Flyway history table: gateway.flyway_schema_history_gateway" <<<"$gateway_output"
grep -q "  gateway.route_config" <<<"$gateway_output"

TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT
mkdir "$TMP_DIR/bin" "$TMP_DIR/left"
cat >"$TMP_DIR/bin/docker" <<'SH'
#!/usr/bin/env bash
arguments="$*"
if [[ -n "${FAKE_RESET_TRACE:-}" ]]; then printf 'docker %s\n' "$arguments" >>"$FAKE_RESET_TRACE"; fi
container="$(printf 'a%.0s' {1..64})"
service_container="$(printf 'd%.0s' {1..64})"
case "$1 $2" in
  "context show") echo fixture-context; exit 0 ;;
  "context inspect") echo unix:///fixture/docker.sock; exit 0 ;;
esac
[[ "$1 $2" == "--context fixture-context" ]] || exit 2
shift 2
case "$1" in
  inspect)
    if [[ "${@: -1}" == "$container" ]]; then
      if [[ "$*" == *NetworkSettings.Networks* ]]; then
        [[ "$*" == *'(json .GlobalIPv6Address)'* ]] || exit 2
        echo '172.20.0.2 ""'
      else
        echo "$container|true|$COMPOSE_PROJECT_NAME|postgres"; fi
    else
      [[ "${@: -1}" == "$service_container" ]] || exit 2
      if [[ "$*" == *Config.Entrypoint* ]]; then echo standard
      elif [[ "$*" == *.Mounts* ]]; then :
      elif [[ "$*" == *Config.Env* ]]; then
        printf '%s\n' "FIREMUD_POSTGRES_HOST=postgres" "FIREMUD_POSTGRES_PORT=5432" \
          "FIREMUD_POSTGRES_DB=$FIREMUD_POSTGRES_DB" "FIREMUD_POSTGRES_USER=$FIREMUD_POSTGRES_USER" \
          "FIREMUD_POSTGRES_DATABASE=$FIREMUD_POSTGRES_DB" "FIREMUD_POSTGRES_USERNAME=$FIREMUD_POSTGRES_USER" "SERVICE_SCHEMA=account_service"
      else
        echo "$service_container|$(cat "$FAKE_SERVICE_RUNNING")|$COMPOSE_PROJECT_NAME|$(cat "$FAKE_SERVICE_NAME")"
      fi
    fi
    exit 0 ;;
  port)
    [[ "$2 $3" == "$container 5432/tcp" ]] || exit 2
    echo "0.0.0.0:$FIREMUD_POSTGRES_PORT"; exit 0 ;;
  stop | start)
    [[ "$2" == "$service_container" ]] || exit 2
    if [[ "$1" == stop ]]; then echo false >"$FAKE_SERVICE_RUNNING"; else echo true >"$FAKE_SERVICE_RUNNING"; fi
    exit 0 ;;
  restart)
    [[ "$2" == "$container" ]] || exit 2
    echo restart >>"$FAKE_CHANGES"
    echo "$(( $(cat "$FAKE_RUN") + 1 ))" >"$FAKE_RUN"
    [[ -z "$(cat)" ]] || exit 2
    exit 0 ;;
  exec)
    if [[ "$2" == "$service_container" ]]; then
      [[ "$3 $4 $5" == "getent ahosts postgres" ]] || exit 2
      echo "172.20.0.2 STREAM postgres"; exit 0
    fi
    [[ "$2 $3" == "-i $container" ]] || exit 2
    shift 3
    # Exercise only the fixed client-selection shell against synthetic clients.
    if [[ "$*" == *'test "$POSTGRES_USER" = "$1"'* ]]; then
      [[ "${@: -1}" == "$FIREMUD_POSTGRES_USER" ]] || exit 2
      exit 0
    fi
    [[ "$1 $2" == "sh -ec" ]] || exit 2
    FAKE_INSIDE_COMPOSE=1 POSTGRES_USER="$FIREMUD_POSTGRES_USER" POSTGRES_DB="$FAKE_EXPECT_DB" exec "$@" ;;
  compose)
    shift
    while [[ "$1" == "-f" ]]; do shift 2; done
    [[ "$1 $2" == "-p $COMPOSE_PROJECT_NAME" ]] || exit 2
    shift 2
    case "$1" in
      ps)
        if [[ "${@: -1}" == postgres ]]; then echo "$container"; exit 0; fi
        [[ "$FAKE_FAULT" != "ps" ]] || exit 1
        if [[ -n "${FAKE_RESET_TRACE:-}" ]]; then
          echo "${@: -1}" >"$FAKE_SERVICE_NAME"
          if [[ "$(cat "$FAKE_SERVICE_RUNNING")" == true || " $* " == *" -a "* ]]; then
            echo "$service_container"
          fi
        fi ;;
      *) exit 2 ;;
    esac ;;
  *) exit 2 ;;
esac
SH
cat >"$TMP_DIR/bin/psql" <<'SH'
#!/usr/bin/env bash
if [[ "$*" == *'pg_control_system()'* ]]; then
  database= user=
  while [[ $# -gt 0 ]]; do
    case "$1" in
      -d) database="$2"; shift ;;
      -U) user="$2"; shift ;;
    esac
    shift
  done
  printf '100|10|%s|%s|%s\n' "$database" "$user" "$(cat "$FAKE_RUN")"
  exit 0
fi
if [[ -n "${FAKE_REMOTE_TRACE:-}" && -z "${FAKE_INSIDE_COMPOSE:-}" && " $* " == *" -h "* ]]; then
  echo psql >>"$FAKE_REMOTE_TRACE"
fi
case "$*" in
  *"SELECT 1"*|*pg_file_settings*|*" SET listen_addresses"*|*"RESET listen_addresses"*|*current_setting*)
    # Control queries must not use the explicit restore target.
    [[ " $* " == *" -d postgres "* ]] || exit 2 ;;
esac
case "$*" in
  *"SELECT 1"*) ;;
  *pg_file_settings*) echo 0 ;;
  *" SET listen_addresses"*)
    echo close >>"$FAKE_CHANGES"
    [[ "$FAKE_FAULT" != "close" ]] || exit 1 ;;
  *"RESET listen_addresses"*) echo open >>"$FAKE_CHANGES" ;;
  *current_setting*) if [[ "$FAKE_FAULT" != "still-open" ]]; then echo closed; fi ;;
  *" -c CREATE SCHEMA "*)
    echo restore >>"$FAKE_CHANGES"
    if [[ -n "${FAKE_RESET_TRACE:-}" ]]; then
      [[ " $* " == *" -d $FAKE_EXPECT_DB "* ]] || exit 2
      [[ "$FAKE_FAULT" != "restore" ]]
      exit $?
    fi
    exit 1 ;;
  *)
    [[ "$*" == *"-X -v ON_ERROR_STOP=1 --single-transaction -f -"* ]] || exit 2
    expected="${FAKE_EXPECT_DB}"
    if [[ -z "${FAKE_INSIDE_COMPOSE:-}" && " $* " == *" -h "* ]]; then expected="${FIREMUD_POSTGRES_DB:-firemud}"; fi
    [[ " $* " == *" -d $expected "* ]] || { echo "Expected restore database $expected, got $*" >&2; exit 2; }
    cmp - "$FAKE_DUMP" || exit 2
    echo restore >>"$FAKE_CHANGES"
    [[ "$FAKE_FAULT" != "restore" ]]
    ;;
esac
SH
cat >"$TMP_DIR/bin/pg_restore" <<'SH'
#!/usr/bin/env bash
if [[ -n "${FAKE_REMOTE_TRACE:-}" && -z "${FAKE_INSIDE_COMPOSE:-}" && " $* " == *" -h "* ]]; then
  echo pg_restore >>"$FAKE_REMOTE_TRACE"
fi
if [[ "$1" == "--list" ]]; then
  cat "$2"
  exit 0
fi
[[ "$*" == *"--single-transaction --clean --if-exists"* ]] || exit 2
expected="${FAKE_EXPECT_DB}"
if [[ -z "${FAKE_INSIDE_COMPOSE:-}" && " $* " == *" -h "* ]]; then expected="${FIREMUD_POSTGRES_DB:-firemud}"; fi
[[ " $* " == *" -d $expected "* ]] || { echo "Expected restore database $expected, got $*" >&2; exit 2; }
if [[ -z "${FAKE_INSIDE_COMPOSE:-}" && " $* " == *" -h "* ]]; then
  [[ "${@: -1}" == "$FAKE_DUMP" ]] || exit 2
else
  cmp - "$FAKE_DUMP" || exit 2
fi
echo restore >>"$FAKE_CHANGES"
if [[ -n "${FAKE_LOAD_STARTED:-}" ]]; then
  : >"$FAKE_LOAD_STARTED"
  until [[ -e "$FAKE_LOAD_RELEASE" ]]; do sleep 0.01; done
fi
[[ "$FAKE_FAULT" != "restore" ]]
SH
cat >"$TMP_DIR/bin/grep" <<'SH'
#!/usr/bin/env bash
if [[ "${FAKE_FAULT:-}" == scan && "$*" == *account_service* ]]; then exit 2; fi
exec "$FAKE_REAL_GREP" "$@"
SH
cat >"$TMP_DIR/bin/flock" <<'SH'
#!/usr/bin/env bash
[[ "$FAKE_FAULT" != "lock" ]] || exit 1
if [[ -n "${FAKE_RESET_TRACE:-}" ]]; then echo flock >>"$FAKE_RESET_TRACE"; fi
if [[ -n "${FAKE_CONTENDED:-}" ]] && ! "$FAKE_REAL_FLOCK" -n "${@: -1}"; then
  : >"$FAKE_CONTENDED"
fi
exec "$FAKE_REAL_FLOCK" "$@"
SH
cat >"$TMP_DIR/bin/kubectl" <<'SH'
#!/usr/bin/env bash
[[ " $* " == *" -n $FAKE_NAMESPACE "* ]] || exit 2
case "$1 $2" in
  "get resourcequota")
    [[ "$3" == firemud-restore-quarantine && "$FAKE_FAULT" != unreachable ]] || exit 1
    if [[ "$FAKE_FAULT" == lost && -s "$FAKE_CHANGES" ]]; then exit 1; fi
    echo -n "$FAKE_QUOTA" ;;
  "get deployment") echo -n "${FAKE_WANTED:-}" ;;
  "get pods")
    if [[ "$*" != *"-l "* || "$FAKE_PODS" == pod/account-service-* ]]; then echo -n "$FAKE_PODS"; fi ;;
  *) echo unexpected >>"$FAKE_CHANGES" ;;
esac
SH
cat >"$TMP_DIR/bin/velero" <<'SH'
#!/usr/bin/env bash
# The backup contains an Account deployment with replicas and pods. Only
# a namespace-bound ConfigMap restore can leave them out of this target.
if [[ "$1 $2" == "restore get" ]]; then
  name="$(cat "$FAKE_RESTORE_NAME")"
  [[ -n "$name" && "$*" == "restore get $name -o json" ]] || exit 2
  phase=Completed
  backup=backup
  deletion=null
  case "$FAKE_FAULT" in
    status-unreachable) exit 1 ;;
    status-malformed) echo '{'; exit 0 ;;
    status-missing) echo '{}'; exit 0 ;;
    status-wrong-name) name=other ;;
    status-wrong-backup) backup=other ;;
    status-deleting) deletion='"2026-10-01T00:00:00Z"' ;;
    status-validation) phase=FailedValidation ;;
    status-partial) phase=PartiallyFailed ;;
    status-failed) phase=Failed ;;
    status-inprogress) phase=InProgress ;;
  esac
  printf '{"metadata":{"name":"%s","deletionTimestamp":%s},"spec":{"backupName":"%s"},"status":{"phase":"%s"}}\n' \
    "$name" "$deletion" "$backup" "$phase"
  exit 0
fi
mapping=""
if [[ "$FAKE_NAMESPACE" != firemud ]]; then mapping=" --namespace-mappings firemud:$FAKE_NAMESPACE"; fi
if [[ ! "${3:-}" =~ ^firemud-config-bootstrap-[a-f0-9]{32}$ ||
      "$*" != "restore create $3 --from-backup backup --include-namespaces firemud$mapping --include-resources configmaps --include-cluster-resources=false --wait" ]]; then
  echo workloads >>"$FAKE_CHANGES"
  exit 1
fi
printf '%s\n' "$3" >"$FAKE_RESTORE_NAME"
echo config >>"$FAKE_CHANGES"
[[ "$FAKE_FAULT" != velero ]]
SH
cat >"$TMP_DIR/bin/aws" <<'SH'
#!/usr/bin/env bash
if [[ "$1" == "s3api" ]]; then
  printf '2026-08-24T12:00:00Z\t15min/firemud_20260824120000.sql.gz\n'
else
  gzip <"$FAKE_DUMP" >"$4"
  if [[ "$FAKE_FAULT" == "truncated" ]]; then truncate -s -4 "$4"; fi
fi
SH
chmod +x "$TMP_DIR"/bin/*
FAKE_REAL_FLOCK="$(command -v flock)"
FAKE_REAL_GREP="$(command -v grep)"
export FAKE_REAL_FLOCK FAKE_REAL_GREP
export FAKE_CHANGES="$TMP_DIR/changes" FAKE_DUMP="$TMP_DIR/dump" FAKE_RUN="$TMP_DIR/run" PG_DUMP_BUCKET=firemud-test
export FAKE_SERVICE_RUNNING="$TMP_DIR/service-running" FAKE_SERVICE_NAME="$TMP_DIR/service-name"
export FAKE_RESTORE_NAME="$TMP_DIR/restore-name"
unset FIREMUD_POSTGRES_HOST FIREMUD_POSTGRES_DB FIREMUD_POSTGRES_PORT FIREMUD_POSTGRES_USER COMPOSE_PROJECT_NAME
unset PGHOST PGHOSTADDR PGPORT PGDATABASE PGUSER PGSERVICE PGSERVICEFILE PGOPTIONS PGTARGETSESSIONATTRS PGLOADBALANCEHOSTS DOCKER_HOST PGPASSWORD
RESTORES="$ROOT_DIR/dev-tools/restores"
echo "CREATE SCHEMA account_service;" >"$FAKE_DUMP"

# Usage: expect <pass|refuse> <changes, in order> <NAME=value...> -- <command...>
expect() {
  local outcome="$1" changes="$2" actual=refuse
  shift 2
  local settings=(FAKE_EXPECT_DB=compose_default FAKE_FAULT= FAKE_NAMESPACE=firemud FAKE_QUOTA= FAKE_WANTED= FAKE_PODS= FIREMUD_K8S_NAMESPACE=firemud)
  local target=(FIREMUD_POSTGRES_HOST=127.0.0.1 FIREMUD_POSTGRES_PORT=5432 FIREMUD_POSTGRES_DB=compose_default FIREMUD_POSTGRES_USER=compose_user COMPOSE_PROJECT_NAME=fixture)
  while [[ "$1" != "--" ]]; do
    # Remote cases retain the old client defaults, while local successes
    # explicitly name the synthetic Compose endpoint and database.
    if [[ "$1" == FIREMUD_POSTGRES_HOST=db.example ]]; then
      target=(FIREMUD_POSTGRES_HOST= FIREMUD_POSTGRES_PORT= FIREMUD_POSTGRES_DB= FIREMUD_POSTGRES_USER= COMPOSE_PROJECT_NAME=)
    fi
    settings+=("$1"); shift
  done
  shift
  : >"$FAKE_CHANGES"
  : >"$FAKE_RESTORE_NAME"
  echo 1 >"$FAKE_RUN"
  echo true >"$FAKE_SERVICE_RUNNING"
  if env PATH="$TMP_DIR/bin:$PATH" TMPDIR="$TMP_DIR/left" "${target[@]}" "${settings[@]}" "$@" </dev/null >"$TMP_DIR/output" 2>&1; then actual=pass; fi
  if [[ "$actual" != "$outcome" || "$(paste -sd' ' "$FAKE_CHANGES")" != "$changes" ]]; then
    echo "${settings[*]} $*: expected $outcome with '$changes', got $actual with '$(paste -sd' ' "$FAKE_CHANGES")'" >&2
    cat "$TMP_DIR/output" >&2
    exit 1
  fi
  # A downloaded or unpacked dump holds Account's data, so no script may leave one behind.
  if [[ -n "$(ls -A "$TMP_DIR/left")" ]]; then
    echo "${settings[*]} $*: left temporary files behind" >&2
    exit 1
  fi
  if [[ "$outcome" == "refuse" && -z "$changes" ]]; then
    grep -q "nothing was changed" "$TMP_DIR/output" || { cat "$TMP_DIR/output" >&2; exit 1; }
  fi
}

CLOSED_RESTORE="close restart restore open restart"
for command in restore-db.sh restore-latest-db.sh; do
  restore=("$RESTORES/$command")
  if [[ "$command" == restore-db.sh ]]; then restore+=("$FAKE_DUMP"); fi
  expect pass "$CLOSED_RESTORE" -- "${restore[@]}"
  expect pass "$CLOSED_RESTORE" FIREMUD_POSTGRES_DB=restore_target FAKE_EXPECT_DB=restore_target -- "${restore[@]}"
  # A libpq connection string is not a database name and could override the local socket.
  expect refuse "" FIREMUD_POSTGRES_DB=postgresql://other.example/db -- "${restore[@]}"
  expect refuse "" FIREMUD_POSTGRES_DB=host=other.example -- "${restore[@]}"
  # No reset of listen_addresses or second restart on any failed load.
  expect refuse "close restart restore" FAKE_FAULT=restore -- "${restore[@]}"
  grep -Fq "PostgreSQL remains closed" "$TMP_DIR/output"
  grep -Fq "dev-tools/restores/README.md" "$TMP_DIR/output"
  expect refuse "close restart" FAKE_FAULT=still-open -- "${restore[@]}"
  expect refuse "close" FAKE_FAULT=close -- "${restore[@]}"
  expect refuse "" FAKE_FAULT=lock -- "${restore[@]}"
  # Nothing can close another server, so it never gets Account's data.
  expect refuse "" FIREMUD_POSTGRES_HOST=db.example -- "${restore[@]}"
  echo "CREATE SCHEMA world;" >"$FAKE_DUMP"
  : >"$TMP_DIR/scan-trace"
  expect refuse "" FAKE_FAULT=scan "FAKE_REMOTE_TRACE=$TMP_DIR/scan-trace" FIREMUD_POSTGRES_HOST=db.example -- "${restore[@]}"
  [[ ! -s "$TMP_DIR/scan-trace" ]]
  grep -q "ownership is ambiguous" "$TMP_DIR/output"
  expect pass restore FIREMUD_POSTGRES_HOST=db.example -- "${restore[@]}"
  expect pass restore FIREMUD_POSTGRES_HOST=db.example FIREMUD_POSTGRES_DB=remote_target -- "${restore[@]}"
  echo "CREATE SCHEMA account_service;" >"$FAKE_DUMP"
done

# Data-only dumps do not contain CREATE SCHEMA. Check both the SQL COPY
# stream and the custom archive's TOC as inspected by pg_restore --list.
# Record remote client entry independently of completion or payload validity.
REMOTE_TRACE="$TMP_DIR/remote-trace"
for schema in account_service world_management_service; do
  outcome=pass
  changes=restore
  if [[ "$schema" == account_service ]]; then outcome=refuse; changes=""; fi

  printf 'COPY %s.fixture (id) FROM stdin;\n1\n\\.\n' "$schema" >"$FAKE_DUMP"
  : >"$REMOTE_TRACE"
  expect "$outcome" "$changes" "FAKE_REMOTE_TRACE=$REMOTE_TRACE" FIREMUD_POSTGRES_HOST=db.example -- "$RESTORES/restore-latest-db.sh"
  if [[ "$outcome" == refuse ]]; then
    [[ ! -s "$REMOTE_TRACE" ]]
    grep -q "This dump may hold Account's data" "$TMP_DIR/output"
  else
    [[ "$(cat "$REMOTE_TRACE")" == psql ]]
  fi

  printf '1234; 0 12345 TABLE DATA %s fixture firemud\n' "$schema" >"$FAKE_DUMP"
  : >"$REMOTE_TRACE"
  expect "$outcome" "$changes" "FAKE_REMOTE_TRACE=$REMOTE_TRACE" FIREMUD_POSTGRES_HOST=db.example -- "$RESTORES/restore-db.sh" "$FAKE_DUMP"
  if [[ "$outcome" == refuse ]]; then
    [[ ! -s "$REMOTE_TRACE" ]]
    grep -q "This dump may hold Account's data" "$TMP_DIR/output"
  else
    [[ "$(cat "$REMOTE_TRACE")" == pg_restore ]]
  fi
done
echo "CREATE SCHEMA account_service;" >"$FAKE_DUMP"

expect refuse "" FAKE_FAULT=truncated -- "$RESTORES/restore-latest-db.sh"
expect refuse "" FAKE_FAULT=truncated FIREMUD_POSTGRES_HOST=db.example -- "$RESTORES/restore-latest-db.sh"
expect refuse "" FAKE_FAULT=ps -- "$SCRIPT" account-service
expect refuse "" FIREMUD_POSTGRES_HOST=db.example -- "$SCRIPT" account-service

# Use an isolated miniature checkout so an accepted reset can run its entire
# lifecycle with synthetic Compose, psql and Gradle. Trace every Docker/lock
# call, including the service stop that precedes the closed-server callback.
RESET_FIXTURE="$TMP_DIR/reset-checkout"
mkdir -p "$RESET_FIXTURE/dev-tools/restores" "$RESET_FIXTURE/services/account-service/src/main/resources/db/migration"
cp "$RESTORES/reset-service-db.sh" "$RESTORES/closed-postgres.shlib" "$RESET_FIXTURE/dev-tools/restores/"
echo "CREATE TABLE accounts (id integer);" >"$RESET_FIXTURE/services/account-service/src/main/resources/db/migration/V1__fixture.sql"
cat >"$RESET_FIXTURE/gradlew" <<'SH'
#!/usr/bin/env bash
[[ "$*" == "--no-configuration-cache :account-service:flywayMigrate" ]] || exit 2
[[ "$FLYWAY_URL" == "jdbc:postgresql://127.0.0.1:5432/$FAKE_EXPECT_DB" ]] || exit 2
echo migrate >>"$FAKE_CHANGES"
SH
chmod +x "$RESET_FIXTURE/gradlew"
RESET_SCRIPT="$RESET_FIXTURE/dev-tools/restores/reset-service-db.sh"
RESET_TRACE="$TMP_DIR/reset-trace"
service_container="$(printf 'd%.0s' {1..64})"
# Without the synthetic service association, refuse before any change.
expect refuse "" FAKE_RESET_TRACE= -- "$RESET_SCRIPT" account-service
grep -q 'cannot establish association for stopped or missing service' "$TMP_DIR/output"
# With the correct existing synthetic service, a failed load must leave it
# stopped and the database closed. Never migrate or reopen after that failure.
: >"$RESET_TRACE"
expect refuse "close restart restore" "FAKE_RESET_TRACE=$RESET_TRACE" FAKE_FAULT=restore -- "$RESET_SCRIPT" account-service
grep -q " stop $service_container$" "$RESET_TRACE"
grep -Fq "PostgreSQL remains closed" "$TMP_DIR/output"
grep -Fq "dev-tools/restores/README.md" "$TMP_DIR/output"
[[ "$(cat "$FAKE_SERVICE_RUNNING")" == false ]]
if grep -q " start $service_container$" "$RESET_TRACE"; then
  echo "Failed reset restarted the existing service container" >&2
  exit 1
fi
for selector in 'host=other.example dbname=firemud' 'postgresql://other.example/db' 'postgres://other.example/db'; do
  : >"$RESET_TRACE"
  expect refuse "" "FAKE_RESET_TRACE=$RESET_TRACE" "FIREMUD_POSTGRES_DB=$selector" -- "$RESET_SCRIPT" account-service
  [[ ! -s "$RESET_TRACE" ]] || { echo "Invalid selector touched Compose or acquired its lock" >&2; exit 1; }
  grep -q 'must be a database name, not a connection string' "$TMP_DIR/output"
done
: >"$RESET_TRACE"
expect pass "close restart restore open restart migrate" "FAKE_RESET_TRACE=$RESET_TRACE" FIREMUD_POSTGRES_PORT=5432 FIREMUD_POSTGRES_DB=restore_target FAKE_EXPECT_DB=restore_target -- "$RESET_SCRIPT" account-service
grep -q " stop $service_container$" "$RESET_TRACE"
grep -q '^flock$' "$RESET_TRACE"
grep -q " start $service_container$" "$RESET_TRACE"
if grep -q ' up -d --no-deps account-service$' "$RESET_TRACE"; then
  echo "Reset must not recreate the existing service container" >&2
  exit 1
fi

# Hold one real script at the load boundary. The second script must contend on
# the actual OS lock even when it selects another database, or is the Account reset.
# Both commands use only the synthetic Compose clients above.
python3 - "$TMP_DIR" "$RESTORES" "$RESET_SCRIPT" "$RESET_TRACE" <<'PYTHON'
import os
import pathlib
import signal
import subprocess
import sys
import time

tmp = pathlib.Path(sys.argv[1])
restores = pathlib.Path(sys.argv[2])
reset_script = sys.argv[3]
reset_trace = pathlib.Path(sys.argv[4])
changes = pathlib.Path(os.environ["FAKE_CHANGES"])
common = dict(os.environ, PATH=f"{tmp / 'bin'}:{os.environ['PATH']}",
              TMPDIR=str(tmp / "left"), FAKE_FAULT="", FAKE_EXPECT_DB="compose_default",
              FIREMUD_POSTGRES_HOST="127.0.0.1", FIREMUD_POSTGRES_PORT="5432",
              FIREMUD_POSTGRES_DB="compose_default", FIREMUD_POSTGRES_USER="compose_user",
              COMPOSE_PROJECT_NAME="fixture")

def wait_until(predicate, message):
    deadline = time.monotonic() + 5
    while not predicate():
        if time.monotonic() >= deadline:
            raise AssertionError(message)
        time.sleep(0.01)

for other, extra_env, expected_status, expected_tail in (
    ([str(restores / "restore-latest-db.sh")], {}, 0, ["open", "restart"]),
    ([reset_script, "account-service"],
     {"FAKE_RESET_TRACE": str(reset_trace), "FAKE_FAULT": "restore"}, 1, []),
):
    changes.write_text("")
    reset_trace.write_text("")
    pathlib.Path(os.environ["FAKE_RUN"]).write_text("1\n")
    pathlib.Path(os.environ["FAKE_SERVICE_RUNNING"]).write_text("true\n")
    started = tmp / "load-started"
    release = tmp / "load-release"
    contended = tmp / "lock-contended"
    for marker in (started, release, contended):
        marker.unlink(missing_ok=True)
    children = []
    try:
        first = subprocess.Popen([str(restores / "restore-db.sh"), os.environ["FAKE_DUMP"]],
                                 env=dict(common, FAKE_LOAD_STARTED=str(started),
                                          FAKE_LOAD_RELEASE=str(release)),
                                 stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                                 start_new_session=True)
        children.append(first)
        wait_until(started.exists, "first restore did not enter its held load")
        assert changes.read_text().splitlines() == ["close", "restart", "restore"]
        second = subprocess.Popen(other, env=dict(common, FAKE_CONTENDED=str(contended),
                                                    FIREMUD_POSTGRES_DB="other_target",
                                                    FAKE_EXPECT_DB="other_target", **extra_env),
                                  stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL,
                                  start_new_session=True)
        children.append(second)
        wait_until(lambda: contended.exists() or second.poll() is not None
                   or len(changes.read_text().splitlines()) > 3,
                   "second operation neither contended nor reached the server")
        assert contended.exists(), "second operation bypassed the held server lock"
        assert second.poll() is None
        assert changes.read_text().splitlines() == ["close", "restart", "restore"]
        release.touch()
        assert first.wait(timeout=5) == 0
        assert second.wait(timeout=5) == expected_status
        assert changes.read_text().splitlines() == [
            "close", "restart", "restore", "open", "restart", "close", "restart", "restore",
            *expected_tail,
        ]
        if other[0] == reset_script:
            trace = reset_trace.read_text().splitlines()
            container = "d" * 64
            assert any(line.endswith(f" stop {container}") for line in trace)
            assert not any(line.endswith(f" start {container}") for line in trace)
            assert pathlib.Path(os.environ["FAKE_SERVICE_RUNNING"]).read_text().strip() == "false"
    finally:
        release.touch()
        for process in children:
            if process.poll() is None:
                os.killpg(process.pid, signal.SIGTERM)
                process.wait(timeout=5)
print("concurrent Compose restore/reset server lock contract passed")
PYTHON

cluster=("$RESTORES/restore-cluster.sh" backup)
fence=FAKE_QUOTA=0/0/0///
# Neither a missing Account deployment nor a stopped one is sufficient.
expect refuse "" -- "${cluster[@]}"
expect refuse "" FAKE_WANTED=0 -- "${cluster[@]}"
expect refuse "" FAKE_QUOTA=0/1/0/// -- "${cluster[@]}"
expect refuse "" FAKE_QUOTA=0/0/0/BestEffort// -- "${cluster[@]}"
expect refuse "" "$fence" FAKE_WANTED=1 -- "${cluster[@]}"
expect refuse "" "$fence" FAKE_PODS=pod/gateway-1 -- "${cluster[@]}"
expect refuse "" "$fence" FAKE_FAULT=unreachable -- "${cluster[@]}"
expect refuse "" "$fence" -- "${cluster[@]}" 'foo,other'
expect pass config "$fence" FAKE_WANTED=0 -- "${cluster[@]}"
expect pass config "$fence" FAKE_NAMESPACE=drill -- "${cluster[@]}" drill
expect pass config "$fence" FAKE_NAMESPACE=drill FIREMUD_K8S_NAMESPACE=drill -- "${cluster[@]}"
expect refuse config "$fence" FAKE_FAULT=velero -- "${cluster[@]}"
expect refuse config "$fence" FAKE_FAULT=lost -- "${cluster[@]}"
# Velero --wait may return zero on terminal failures or lost watch; the exact
# readback must still prove the selected configuration restore completed.
for fault in status-unreachable status-malformed status-missing status-wrong-name status-wrong-backup \
  status-deleting status-validation status-partial status-failed status-inprogress; do
  expect refuse config "$fence" FAKE_FAULT="$fault" -- "${cluster[@]}"
done

python3 "$ROOT_DIR/dev-tools/tests/reset-restore-lock-contract.py"

echo "reset-service-db contract checks passed"
