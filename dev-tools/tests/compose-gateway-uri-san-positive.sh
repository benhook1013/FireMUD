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
tcp_proxy="$fixture_root/workloads/tcp-proxy-service/client.crt"
authority="$fixture_root/authority/ca.crt"
# The ordinary generated certificate has unrelated DNS SANs. Checking its
# service identity must not strip those aliases or rewrite the retained leaf.
openssl verify -CAfile "$authority" -purpose sslserver -verify_hostname gateway "$gateway" >/dev/null
openssl verify -CAfile "$authority" -purpose sslclient "$tcp_proxy" >/dev/null
for ca in "$fixture_root"/workloads/*/ca.crt; do
  cmp -s "$authority" "$ca"
done
before="$(sha256sum "$gateway" "$tcp_proxy")"
bash "$ROOT_DIR/dev-tools/certs/ensure-dev-certs.sh" --compose-mtls "$fixture_root"
bash "$ROOT_DIR/dev-tools/certs/ensure-dev-certs.sh" --compose-mtls "$fixture_root" reuse-only
[[ "$(sha256sum "$gateway" "$tcp_proxy")" == "$before" ]]
