#!/usr/bin/env bash
# Restores a PostgreSQL backup created by backup-db.sh.
set -euo pipefail

# shellcheck disable=SC1090,SC1091 # The helper path is resolved from this script.
source "$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)/closed-postgres.shlib"

FILE=${1:?"Usage: restore-db.sh <backup-file>"}
[[ -r "$FILE" ]] || {
  echo "Can't read $FILE" >&2
  exit 1
}

if restores_compose_postgres; then
  close_compose_postgres
  compose_postgres pg_restore --single-transaction --clean --if-exists <"$FILE"
  open_compose_postgres
else
  CONTENTS=$(mktemp)
  trap 'rm -f "$CONTENTS"' EXIT
  pg_restore --list "$FILE" >"$CONTENTS"
  refuse_account_data "$CONTENTS"
  pg_restore -h "$FIREMUD_POSTGRES_HOST" \
             -U "${FIREMUD_POSTGRES_USER:-firemud}" \
             -d "${FIREMUD_POSTGRES_DB:-firemud}" \
             --single-transaction --clean --if-exists "$FILE"
fi

echo "Database restored from $FILE"
