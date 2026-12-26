#!/usr/bin/env bash
# Restores a PostgreSQL backup created by backup-db.sh.
set -euo pipefail

# shellcheck disable=SC1090,SC1091 # The helper path is resolved from this script.
source "$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)/require-stopped-services.shlib"

FILE=${1:?"Usage: restore-db.sh <backup-file>"}

require_no_database_clients psql -h "${FIREMUD_POSTGRES_HOST:-localhost}" \
                                 -U "${FIREMUD_POSTGRES_USER:-firemud}" \
                                 -d "${FIREMUD_POSTGRES_DB:-firemud}"

pg_restore -h "${FIREMUD_POSTGRES_HOST:-localhost}" \
           -U "${FIREMUD_POSTGRES_USER:-firemud}" \
           -d "${FIREMUD_POSTGRES_DB:-firemud}" \
           --clean "$FILE"

echo "Database restored from $FILE"
