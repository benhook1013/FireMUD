#!/usr/bin/env bash
# Lightweight contract check for dev-tools/restores/reset-service-db.sh, and for every restore
# refusing while Account may still be running.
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
mkdir "$TMP_DIR/bin"
cat >"$TMP_DIR/bin/psql" <<'SH'
#!/usr/bin/env bash
if [[ "$*" == *pg_stat_activity* ]]; then
  [[ "$FAKE_CLIENTS" == "unreachable" ]] && exit 2
  echo "$FAKE_CLIENTS"
else
  cat >/dev/null
  echo "psql $*" >>"$FAKE_CHANGES"
fi
SH
cat >"$TMP_DIR/bin/docker" <<'SH'
#!/usr/bin/env bash
while [[ $# -gt 0 && "$1" != "exec" ]]; do shift; done
[[ "${4:-}" == "psql" ]] || exit 0
shift 4
exec psql "$@"
SH
cat >"$TMP_DIR/bin/kubectl" <<'SH'
#!/usr/bin/env bash
if [[ "$1 $2" == "get pods" ]]; then
  [[ "$FAKE_CLIENTS" == "unreachable" ]] && exit 1
  [[ "$FAKE_CLIENTS" == "0" ]] || echo "pod/account-service-1"
else
  echo "kubectl $*" >>"$FAKE_CHANGES"
fi
SH
for tool in pg_restore velero; do
  # shellcheck disable=SC2016 # The written script expands these.
  printf '#!/usr/bin/env bash\necho "%s $*" >>"$FAKE_CHANGES"\n' "$tool" >"$TMP_DIR/bin/$tool"
done
cat >"$TMP_DIR/bin/aws" <<'SH'
#!/usr/bin/env bash
if [[ "$1" == "s3api" ]]; then
  printf '2026-08-24T12:00:00Z\t15min/firemud_20260824120000.sql.gz\n'
else
  echo "-- dump" | gzip >"$4"
fi
SH
chmod +x "$TMP_DIR"/bin/*
export FAKE_CHANGES="$TMP_DIR/changes" PG_DUMP_BUCKET=firemud-test

check_restore() {
  local clients
  for clients in 3 unreachable; do
    : >"$FAKE_CHANGES"
    if PATH="$TMP_DIR/bin:$PATH" FAKE_CLIENTS="$clients" "$@" >"$TMP_DIR/output" 2>&1; then
      echo "$1 went ahead although Account may be running (clients: $clients)" >&2
      exit 1
    fi
    grep -q "nothing was changed" "$TMP_DIR/output" || { cat "$TMP_DIR/output" >&2; exit 1; }
    [[ ! -s "$FAKE_CHANGES" ]] || { cat "$FAKE_CHANGES" >&2; exit 1; }
  done
}

check_restore_goes_ahead() {
  : >"$FAKE_CHANGES"
  PATH="$TMP_DIR/bin:$PATH" FAKE_CLIENTS=0 "$@" >"$TMP_DIR/output" 2>&1 || { cat "$TMP_DIR/output" >&2; exit 1; }
  [[ -s "$FAKE_CHANGES" ]] || { echo "$1 restored nothing" >&2; exit 1; }
}

RESTORES="$ROOT_DIR/dev-tools/restores"
check_restore "$SCRIPT" account-service
for restore in "restore-db.sh dump" "restore-latest-db.sh" "restore-cluster.sh backup"; do
  read -r -a command <<<"$restore"
  check_restore "$RESTORES/${command[0]}" "${command[@]:1}"
  check_restore_goes_ahead "$RESTORES/${command[0]}" "${command[@]:1}"
done

echo "reset-service-db contract checks passed"
