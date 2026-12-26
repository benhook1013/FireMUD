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
while [[ $# -gt 0 && "$1" != "exec" ]]; do shift; done
[[ $# -gt 0 ]] || exit 0
# Compose exec: -T postgres [sh -ec <script> sh] <client> <arguments...>
shift 3
if [[ "$1" == "sh" ]]; then shift 4; fi
[[ "$1" != "pg_isready" ]] || exit 0
exec "$@"
SH
cat >"$TMP_DIR/bin/psql" <<'SH'
#!/usr/bin/env bash
case "$*" in
  *"SELECT 1"*) ;;
  *" SET listen_addresses"*) echo close >>"$FAKE_CHANGES" ;;
  *"RESET listen_addresses"*) echo open >>"$FAKE_CHANGES" ;;
  *current_setting*) if [[ "$FAKE_FAULT" != "still-open" ]]; then echo closed; fi ;;
  *) cat >/dev/null; echo restore >>"$FAKE_CHANGES"; [[ "$FAKE_FAULT" != "restore" ]] ;;
esac
SH
cat >"$TMP_DIR/bin/pg_restore" <<'SH'
#!/usr/bin/env bash
if [[ "$1" == "--list" ]]; then
  cat "$2"
  exit 0
fi
echo restore >>"$FAKE_CHANGES"
[[ "$FAKE_FAULT" != "restore" ]]
SH
cat >"$TMP_DIR/bin/kubectl" <<'SH'
#!/usr/bin/env bash
case "$1 $2" in
  "get deployment") [[ "$FAKE_FAULT" != "unreachable" ]] || exit 1; echo -n "${FAKE_WANTED:-}" ;;
  "get pods") echo -n "${FAKE_PODS:-}" ;;
  *) echo restore >>"$FAKE_CHANGES" ;;
esac
SH
cat >"$TMP_DIR/bin/velero" <<'SH'
#!/usr/bin/env bash
echo restore >>"$FAKE_CHANGES"
SH
cat >"$TMP_DIR/bin/aws" <<'SH'
#!/usr/bin/env bash
if [[ "$1" == "s3api" ]]; then
  printf '2026-08-24T12:00:00Z\t15min/firemud_20260824120000.sql.gz\n'
else
  gzip <"$FAKE_DUMP" >"$4"
fi
SH
chmod +x "$TMP_DIR"/bin/*
export FAKE_CHANGES="$TMP_DIR/changes" FAKE_DUMP="$TMP_DIR/dump" PG_DUMP_BUCKET=firemud-test
unset FIREMUD_POSTGRES_HOST
RESTORES="$ROOT_DIR/dev-tools/restores"
echo "CREATE SCHEMA account_service;" >"$FAKE_DUMP"

# Usage: expect <pass|refuse> <changes, in order> <NAME=value...> -- <command...>
expect() {
  local outcome="$1" changes="$2" actual=refuse
  shift 2
  local settings=(FAKE_FAULT=)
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
  # A failed restore still opens the server again, after a restart.
  expect refuse "$CLOSED_RESTORE" FAKE_FAULT=restore -- "${restore[@]}"
  expect refuse "close restart open restart" FAKE_FAULT=still-open -- "${restore[@]}"
  # Nothing can close another server, so it never gets Account's data.
  expect refuse "" FIREMUD_POSTGRES_HOST=db.example -- "${restore[@]}"
  echo "CREATE SCHEMA world;" >"$FAKE_DUMP"
  expect pass restore FIREMUD_POSTGRES_HOST=db.example -- "${restore[@]}"
  echo "CREATE SCHEMA account_service;" >"$FAKE_DUMP"
done

expect refuse "" FAKE_FAULT=ps -- "$SCRIPT" account-service
expect refuse "" FIREMUD_POSTGRES_HOST=db.example -- "$SCRIPT" account-service
expect refuse "$CLOSED_RESTORE" FAKE_FAULT=restore -- "$SCRIPT" account-service

expect pass "restore restore restore" -- "$RESTORES/restore-cluster.sh" backup
expect pass "restore restore restore" FAKE_WANTED=0 -- "$RESTORES/restore-cluster.sh" backup
expect refuse "" FAKE_WANTED=1 -- "$RESTORES/restore-cluster.sh" backup
expect refuse "" FAKE_WANTED=0 FAKE_PODS=pod/account-service-1 -- "$RESTORES/restore-cluster.sh" backup
expect refuse "" FAKE_FAULT=unreachable -- "$RESTORES/restore-cluster.sh" backup

echo "reset-service-db contract checks passed"
