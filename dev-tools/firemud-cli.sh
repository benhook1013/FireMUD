#!/usr/bin/env bash
# Simple CLI for local FireMUD management
set -e

function usage() {
  echo "Usage: $0 {up|status|down|ping}" >&2
  exit 1
}

case "${1:-}" in
  up|status)
    root_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
    exec python3 "$root_dir/dev-tools/local-compose-status.py" "$1"
    ;;
  down)
    ./gradlew devDown
    ;;
  ping)
    curl -fsSL http://localhost:8080/ping
    ;;
  *)
    usage
    ;;
esac
