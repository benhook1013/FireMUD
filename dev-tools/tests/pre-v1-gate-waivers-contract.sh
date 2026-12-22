#!/usr/bin/env bash
# Pre-v1 gate waivers (ADR 0185) may only be switched on in Compose smoke and preview
# environments. Fail if shared service, production or release configuration sets them.
set -euo pipefail
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
cd "$ROOT_DIR"
pattern="PRE_?V1_?GATE_?WAIVERS|pre-v1\.gate-waivers|(pre-v1|\"pre-v1\"|'pre-v1')[[:space:]]*:"
# grep status 1 means no matches; anything else means we could not establish
# the contract. Keep diagnostics and fail instead of treating an error as clean.
if ! hits="$(grep -rniIE -- "$pattern" k8s charts dev-tools/release || [[ $? -eq 1 ]])"; then
  echo "Could not scan deployment and release configuration for pre-v1 gate waivers." >&2
  exit 1
fi
if ! service_hits="$(find services -type f \
  \( -path '*/src/main/resources/application.yml' -o -path '*/src/main/resources/application.yaml' \
     -o -path '*/src/main/resources/application-prod.yml' -o -path '*/src/main/resources/application-prod.yaml' \
     -o -path '*/src/main/resources/application.properties' -o -path '*/src/main/resources/application-prod.properties' \) \
  -exec bash -c 'grep -niIEH -- "$@" || [[ $? -eq 1 ]]' _ "$pattern" {} +)"; then
  echo "Could not scan shared and production service configuration for pre-v1 gate waivers." >&2
  exit 1
fi
if [[ -n "$hits$service_hits" ]]; then
  echo "Pre-v1 gate waivers must not be set in shared or production configuration:" >&2
  printf '%s\n%s\n' "$hits" "$service_hits" | sed '/^$/d' >&2
  exit 1
fi
echo "Pre-v1 gate waiver contract passed"
