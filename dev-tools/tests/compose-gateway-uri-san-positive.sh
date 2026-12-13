#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TEST_ROOT="$(mktemp -d "${TMPDIR:-/tmp}/firemud-gateway-uri-san.XXXXXX")"
trap 'rm -rf -- "$TEST_ROOT"' EXIT
umask 077
mkdir -m 700 "$TEST_ROOT/ownership"
# This fixture constructs its own local identity, also when invoked by CI.
unset GITHUB_ACTIONS
export FIREMUD_SMOKE_TEST_MODE=1
export FIREMUD_SMOKE_OWNERSHIP_DIR="$TEST_ROOT/ownership"
export FIREMUD_SMOKE_RUN_ID="gateway-uri-san-${BASHPID}"
export COMPOSE_PROJECT_NAME="firemud-smoke-$FIREMUD_SMOKE_RUN_ID"
project_key="$(printf '%s' "$COMPOSE_PROJECT_NAME" | sha256sum | awk '{print $1}')"
fixture_root="$FIREMUD_SMOKE_OWNERSHIP_DIR/$project_key.grpc-mtls"

bash "$ROOT_DIR/dev-tools/certs/ensure-dev-certs.sh" --compose-mtls "$fixture_root"
gateway="$fixture_root/workloads/gateway/client.crt"
# The ordinary generated certificate has unrelated DNS SANs. Checking its
# service identity must not strip those aliases or rewrite the retained leaf.
openssl verify -CAfile "$fixture_root/authority/ca.crt" -verify_hostname gateway "$gateway" >/dev/null
before="$(sha256sum "$gateway")"
bash "$ROOT_DIR/dev-tools/certs/ensure-dev-certs.sh" --compose-mtls "$fixture_root"
[[ "$(sha256sum "$gateway")" == "$before" ]]
