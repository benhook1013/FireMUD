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
if [[ "$arguments" == *" ps -q "* && "$FAKE_FAULT" == "ps" ]]; then exit 1; fi
if [[ "$arguments" == *" restart postgres" ]]; then echo restart >>"$FAKE_CHANGES"; fi
# These administrative commands must not be fed the dump.
if [[ "$arguments" == *" up -d "* || "$arguments" == *" restart postgres" ]]; then
  [[ -z "$(cat)" ]] || exit 2
fi
while [[ $# -gt 0 && "$1" != "exec" ]]; do shift; done
[[ $# -gt 0 ]] || exit 0
# Compose exec: -T postgres [sh -ec <script> sh] <client> <arguments...>
shift 3
if [[ "$1" == "sh" ]]; then
  # Exercise the actual container shell and its independent DB setting.
  POSTGRES_USER=compose_user POSTGRES_DB=compose_default exec "$@"
fi
[[ "$1" != "pg_isready" ]] || exit 0
exec "$@"
SH
cat >"$TMP_DIR/bin/psql" <<'SH'
#!/usr/bin/env bash
case "$*" in
  *"SELECT 1"*|*" SET listen_addresses"*|*"RESET listen_addresses"*|*current_setting*)
    # Control queries must not use the explicit restore target.
    [[ " $* " == *" -d postgres "* ]] || exit 2 ;;
esac
case "$*" in
  *"SELECT 1"*) ;;
  *" SET listen_addresses"*) echo close >>"$FAKE_CHANGES" ;;
  *"RESET listen_addresses"*) echo open >>"$FAKE_CHANGES" ;;
  *current_setting*) if [[ "$FAKE_FAULT" != "still-open" ]]; then echo closed; fi ;;
  *" -c CREATE SCHEMA "*) echo restore >>"$FAKE_CHANGES"; exit 1 ;;
  *)
    [[ "$*" == *"-X -v ON_ERROR_STOP=1 --single-transaction -f -"* ]] || exit 2
    expected="${FAKE_EXPECT_DB}"
    if [[ " $* " == *" -h "* ]]; then expected="${FIREMUD_POSTGRES_DB:-firemud}"; fi
    [[ " $* " == *" -d $expected "* ]] || { echo "Expected restore database $expected, got $*" >&2; exit 2; }
    cmp - "$FAKE_DUMP" || exit 2
    echo restore >>"$FAKE_CHANGES"
    [[ "$FAKE_FAULT" != "restore" ]]
    ;;
esac
SH
cat >"$TMP_DIR/bin/pg_restore" <<'SH'
#!/usr/bin/env bash
if [[ "$1" == "--list" ]]; then
  cat "$2"
  exit 0
fi
[[ "$*" == *"--single-transaction --clean --if-exists"* ]] || exit 2
expected="${FAKE_EXPECT_DB}"
if [[ " $* " == *" -h "* ]]; then expected="${FIREMUD_POSTGRES_DB:-firemud}"; fi
[[ " $* " == *" -d $expected "* ]] || { echo "Expected restore database $expected, got $*" >&2; exit 2; }
echo restore >>"$FAKE_CHANGES"
[[ "$FAKE_FAULT" != "restore" ]]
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
mapping=""
if [[ "$FAKE_NAMESPACE" != firemud ]]; then mapping=" --namespace-mappings firemud:$FAKE_NAMESPACE"; fi
if [[ "$*" != "restore create --from-backup backup --include-namespaces firemud$mapping --include-resources configmaps --include-cluster-resources=false --wait" ]]; then
  echo workloads >>"$FAKE_CHANGES"
  exit 1
fi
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
export FAKE_CHANGES="$TMP_DIR/changes" FAKE_DUMP="$TMP_DIR/dump" PG_DUMP_BUCKET=firemud-test
unset FIREMUD_POSTGRES_HOST FIREMUD_POSTGRES_DB
RESTORES="$ROOT_DIR/dev-tools/restores"
echo "CREATE SCHEMA account_service;" >"$FAKE_DUMP"

# Usage: expect <pass|refuse> <changes, in order> <NAME=value...> -- <command...>
expect() {
  local outcome="$1" changes="$2" actual=refuse
  shift 2
  local settings=(FAKE_EXPECT_DB=compose_default FAKE_FAULT= FAKE_NAMESPACE=firemud FAKE_QUOTA= FAKE_WANTED= FAKE_PODS= FIREMUD_K8S_NAMESPACE=firemud)
  while [[ "$1" != "--" ]]; do settings+=("$1"); shift; done
  shift
  : >"$FAKE_CHANGES"
  if env PATH="$TMP_DIR/bin:$PATH" TMPDIR="$TMP_DIR/left" "${settings[@]}" "$@" </dev/null >"$TMP_DIR/output" 2>&1; then actual=pass; fi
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
for command in "restore-db.sh $FAKE_DUMP" restore-latest-db.sh; do
  read -r -a restore <<<"$command"
  restore[0]="$RESTORES/${restore[0]}"
  expect pass "$CLOSED_RESTORE" -- "${restore[@]}"
  expect pass "$CLOSED_RESTORE" FIREMUD_POSTGRES_DB=restore_target FAKE_EXPECT_DB=restore_target -- "${restore[@]}"
  # A libpq connection string is not a database name and could override the local socket.
  expect refuse "" FIREMUD_POSTGRES_DB=postgresql://other.example/db -- "${restore[@]}"
  expect refuse "" FIREMUD_POSTGRES_DB=host=other.example -- "${restore[@]}"
  # No reset of listen_addresses or second restart on any failed load.
  expect refuse "close restart restore" FAKE_FAULT=restore -- "${restore[@]}"
  expect refuse "close restart" FAKE_FAULT=still-open -- "${restore[@]}"
  # Nothing can close another server, so it never gets Account's data.
  expect refuse "" FIREMUD_POSTGRES_HOST=db.example -- "${restore[@]}"
  echo "CREATE SCHEMA world;" >"$FAKE_DUMP"
  expect pass restore FIREMUD_POSTGRES_HOST=db.example -- "${restore[@]}"
  expect pass restore FIREMUD_POSTGRES_HOST=db.example FIREMUD_POSTGRES_DB=remote_target -- "${restore[@]}"
  echo "CREATE SCHEMA account_service;" >"$FAKE_DUMP"
done

expect refuse "" FAKE_FAULT=truncated -- "$RESTORES/restore-latest-db.sh"
expect refuse "" FAKE_FAULT=truncated FIREMUD_POSTGRES_HOST=db.example -- "$RESTORES/restore-latest-db.sh"
expect refuse "" FAKE_FAULT=ps -- "$SCRIPT" account-service
expect refuse "" FIREMUD_POSTGRES_HOST=db.example -- "$SCRIPT" account-service
expect refuse "close restart restore" FAKE_FAULT=restore -- "$SCRIPT" account-service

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

echo "reset-service-db contract checks passed"
