#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
real_jq="$(command -v jq)" || {
  echo "jq is required for the dev-demo workflow contract." >&2
  exit 1
}
command -v python3 >/dev/null 2>&1 || {
  echo "python3 with PyYAML is required for the dev-demo workflow contract." >&2
  exit 1
}
python3 -c 'import yaml' >/dev/null 2>&1 || {
  echo "python3 with PyYAML is required for the dev-demo workflow contract." >&2
  exit 1
}
python3 "$ROOT_DIR/dev-tools/validation/check_dev_demo_summary.py" "$ROOT_DIR"
python3 "$ROOT_DIR/dev-tools/validation/test_check_dev_demo_summary.py"
bash "$ROOT_DIR/dev-tools/tests/v2-schema-migration-quiescence-contract.sh"
bash "$ROOT_DIR/dev-tools/tests/hosted-v2-migration-activation-contract.sh"
bash "$ROOT_DIR/dev-tools/tests/standalone-grpc-certificates-contract.sh"
bash "$ROOT_DIR/dev-tools/tests/ensure-grpc-tls-secret-contract.sh"

mode_resolver="$ROOT_DIR/dev-tools/hosted/shared/resolve-certificate-identity-mode.py"
mode_action="$ROOT_DIR/.github/actions/resolve-certificate-identity-mode/action.yml"
workflow="$ROOT_DIR/.github/workflows/dev-demo.yml"
reconciler="$ROOT_DIR/.github/workflows/dev-demo-reconciler.yml"
runner_label_validator="$ROOT_DIR/dev-tools/tests/preview_runner_labels.py"
reconcile_step="$ROOT_DIR/dev-tools/hosted/dev-demo/reconcile-dev-demo.sh"
requester="$ROOT_DIR/dev-tools/hosted/shared/request-hosted-identity.sh"
waiter="$ROOT_DIR/dev-tools/hosted/preview/wait-for-hosted-identity.sh"
annotator="$ROOT_DIR/dev-tools/hosted/dev-demo/annotate-dev-demo-namespace.sh"
target_validator="$ROOT_DIR/dev-tools/hosted/dev-demo/validate-dev-demo-target.sh"
runtime_rollout_waiter="$ROOT_DIR/dev-tools/hosted/shared/wait-for-hosted-runtime-rollouts.sh"
standalone_grpc_tls="$ROOT_DIR/dev-tools/hosted/shared/ensure-grpc-tls-secret.sh"
standalone_grpc_certificates="$ROOT_DIR/dev-tools/hosted/shared/ensure-standalone-grpc-certificates.sh"
certificate_generator="$ROOT_DIR/dev-tools/certs/generate-dev-certs.sh"

contains_literal() {
  grep -Fq -- "$2" "$1" || {
    echo "$1 must contain: $2" >&2
    exit 1
  }
}

bash -n "$standalone_grpc_tls"
bash -n "$standalone_grpc_certificates"
bash -n "$certificate_generator"
# This is a literal source snippet; expansion would change what the contract checks.
# shellcheck disable=SC2016
contains_literal "$certificate_generator" \
  'openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 -out "$output_key"'
# These are literal source snippets; expansion would change what the contract checks.
# shellcheck disable=SC2016
for required in \
  'escaped_key="${key//./\\.}"' \
  'get secret "$secret_name" --ignore-not-found -o name' \
  'failed to look up Kubernetes Secret ${namespace}/${secret_name}' \
  'jsonpath+="{\"|\"}{.data.${escaped_key}}"' \
  'if read_secret_snapshot "$shared_secret"' \
  "local jsonpath='{.metadata.name}'" \
  'jsonpath=${jsonpath}' \
  'failed to fetch Kubernetes Secret snapshot ${namespace}/${secret_name}' \
  'if ((shared_snapshot_status == 0)); then' \
  'assert_certificate_unexpired "$shared_cert"' \
  'shared gRPC TLS client certificate in Secret ${namespace}/${shared_secret}' \
  'assert_certificate_unexpired "$workload_cert"' \
  'cert-manager workload certificate in Secret' \
  'cert-manager CA projection' \
  'openssl verify -CAfile "$workload_ca" "$workload_cert"' \
  'kubectl -n "$namespace" delete secret firemud-grpc-ca --ignore-not-found' \
  'kubectl -n "$namespace" delete secret "${namespace}-grpc-${workload}" --ignore-not-found' \
  'URI:${expected_uri}' \
  '"${workload}.${namespace}.svc.cluster.local"' \
  'basic_constraints' \
  'workload certificate must be a non-CA leaf' \
  'key_usage' \
  'DigitalSignature,KeyEncipherment' \
  'extended_key_usage' \
  'TLSWebServerAuthentication,TLSWebClientAuthentication' \
  '  game-design-service' \
  '  world-management-service' \
  '  entity-management-service' \
  '  game-logic-service' \
  '  account-service' \
  '  game-session-service' \
  '  social-groups-service' \
  '  spring-cloud-gateway' \
  '  automation-scripting-service'; do
  contains_literal "$standalone_grpc_tls" "$required"
done
for required in \
  "INTERNAL_ISSUER='firemud-ca-issuer'" \
  'runtime namespace must be dev or canonical pr-N' \
  "secretName: firemud-grpc-\${workload}" \
  'rotationPolicy: Always' \
  "Certificate/\${certificate} did not become Ready" \
  'certificates=ready'; do
  contains_literal "$standalone_grpc_certificates" "$required"
done
python3 "$runner_label_validator" --self-test
python3 "$runner_label_validator" "$workflow" "$reconciler"
[[ -x "$runtime_rollout_waiter" ]] || {
  echo "$runtime_rollout_waiter must be executable" >&2
  exit 1
}
fixture_dir="$(mktemp -d)"
trap 'rm -rf "$fixture_dir"' EXIT

# Extract a literal source range only when both delimiters occur exactly once
# and the ending delimiter follows the start. The start line is included and
# the ending line is excluded, matching the function bodies exercised below.
extract_source_range() {
  local source_path="$1"
  local start_pattern="$2"
  local end_pattern="$3"
  awk -v start_pattern="$start_pattern" -v end_pattern="$end_pattern" '
    {
      source_lines[NR] = $0
      if ($0 ~ start_pattern) {
        start_count++
        start_line = NR
      }
      if ($0 ~ end_pattern) {
        end_count++
        end_line = NR
      }
    }
    END {
      if (start_count != 1 || end_count != 1 || end_line <= start_line) {
        printf "invalid source range in %s: start=%d end=%d\n", FILENAME, start_count, end_count > "/dev/stderr"
        exit 2
      }
      for (line = start_line; line < end_line; line++) {
        print source_lines[line]
      }
    }
  ' "$source_path"
}

# Keep the extractor's fail-closed delimiter checks explicit: missing either
# marker and reversed marker order must not produce a partial source snippet.
range_fixture="$fixture_dir/source-range-fixture.sh"
printf 'start\nbody\nend\n' >"$range_fixture"
if extract_source_range "$range_fixture" '^missing$' '^end$' \
  >"$fixture_dir/missing-start.out" 2>"$fixture_dir/missing-start.err"; then
  echo "source range extraction accepted a missing start marker" >&2
  exit 1
fi
if extract_source_range "$range_fixture" '^start$' '^missing$' \
  >"$fixture_dir/missing-end.out" 2>"$fixture_dir/missing-end.err"; then
  echo "source range extraction accepted a missing end marker" >&2
  exit 1
fi
printf 'end\nbody\nstart\n' >"$range_fixture"
if extract_source_range "$range_fixture" '^start$' '^end$' \
  >"$fixture_dir/reversed-markers.out" 2>"$fixture_dir/reversed-markers.err"; then
  echo "source range extraction accepted reversed markers" >&2
  exit 1
fi

# Exercise the certificate workspace setup and EXIT cleanup directly. A caller
# supplied root may contain unrelated files, so only the private child created
# for this invocation may be removed.
cert_workspace_setup="$fixture_dir/cert-workspace-setup.sh"
{
  extract_source_range "$standalone_grpc_tls" '^provided_cert_dir=' '^workloads=[(]'
  cat <<'EOF'
printf 'generated certificate material\n' >"$cert_dir/generated.crt"
printf '%s\n' "$cert_dir" >"$CERT_DIR_CAPTURE"
EOF
} >"$cert_workspace_setup"
cert_workspace_root="$fixture_dir/caller-owned-certs"
mkdir -p "$cert_workspace_root"
printf 'preserve me\n' >"$cert_workspace_root/unrelated.txt"
CERT_DIR_CAPTURE="$fixture_dir/supplied-cert-dir" \
  PREVIEW_GRPC_TLS_CERT_DIR="$cert_workspace_root" bash "$cert_workspace_setup"
supplied_cert_dir="$(<"$fixture_dir/supplied-cert-dir")"
[[ -d "$cert_workspace_root" && "$(<"$cert_workspace_root/unrelated.txt")" == 'preserve me' ]] || {
  echo "certificate cleanup removed or changed the caller-supplied root" >&2
  exit 1
}
[[ ! -e "$supplied_cert_dir" && "$(find "$cert_workspace_root" -mindepth 1 -maxdepth 1 | wc -l)" -eq 1 ]] || {
  echo "certificate cleanup did not remove only its private child directory" >&2
  exit 1
}
CERT_DIR_CAPTURE="$fixture_dir/default-cert-dir" \
  PREVIEW_GRPC_TLS_CERT_DIR='' bash "$cert_workspace_setup"
default_cert_dir="$(<"$fixture_dir/default-cert-dir")"
[[ ! -e "$default_cert_dir" ]] || {
  echo "certificate cleanup left the default temporary directory behind" >&2
  exit 1
}

# A missing Secret is an ordinary false result. Lookup errors must stop the
# caller so it cannot take the bootstrap generation/apply branch.
secret_lookup_test="$fixture_dir/test-secret-exists.sh"
{
  extract_source_range "$standalone_grpc_tls" '^secret_exists[(][)]' '^read_secret_snapshot[(][)]'
  cat <<'EOF'
namespace=contract
cert_dir="$OUTPUT_DIR"
lookup_mode="$1"
generation_or_apply_marker="$2"
kubectl() {
  [[ "$*" == "-n contract get secret target --ignore-not-found -o name" ]] || {
    echo "unexpected kubectl arguments: $*" >&2
    return 2
  }
  case "$lookup_mode" in
    missing) return 0 ;;
    present) printf '%s\n' secret/target ;;
    denied) echo 'Error from server (Forbidden): secrets is forbidden' >&2; return 1 ;;
    transport) echo 'Unable to connect to the server: connection refused' >&2; return 1 ;;
  esac
}

generation_or_apply_ran=false
if secret_exists target; then
  :
else
  : >"$generation_or_apply_marker"
  generation_or_apply_ran=true
fi
expected_generation_or_apply=false
[[ "$lookup_mode" == missing ]] && expected_generation_or_apply=true
[[ "$generation_or_apply_ran" == "$expected_generation_or_apply" ]]
EOF
} >"$secret_lookup_test"
missing_generation_or_apply_marker="$fixture_dir/missing-generation-or-apply"
OUTPUT_DIR="$fixture_dir" bash "$secret_lookup_test" missing "$missing_generation_or_apply_marker"
[[ -f "$missing_generation_or_apply_marker" ]] || {
  echo "Missing Secret did not enter the generation/apply branch" >&2
  exit 1
}
present_generation_or_apply_marker="$fixture_dir/present-generation-or-apply"
OUTPUT_DIR="$fixture_dir" bash "$secret_lookup_test" present "$present_generation_or_apply_marker"
[[ ! -e "$present_generation_or_apply_marker" ]] || {
  echo "Present Secret incorrectly entered the generation/apply branch" >&2
  exit 1
}
for lookup_failure in denied transport; do
  lookup_failure_marker="$fixture_dir/${lookup_failure}-generation-or-apply"
  if lookup_output="$(OUTPUT_DIR="$fixture_dir" bash "$secret_lookup_test" "$lookup_failure" "$lookup_failure_marker" 2>&1)"; then
    echo "Secret lookup unexpectedly continued after ${lookup_failure} failure" >&2
    exit 1
  fi
  [[ ! -e "$lookup_failure_marker" ]] || {
    echo "Secret lookup entered the generation/apply branch after ${lookup_failure} failure" >&2
    exit 1
  }
  [[ "$lookup_output" == *"failed to look up Kubernetes Secret contract/target"* ]] || {
    echo "Secret lookup diagnostic omitted the target for ${lookup_failure} failure" >&2
    printf '%s\n' "$lookup_output" >&2
    exit 1
  }
  case "$lookup_failure" in
    denied) expected_lookup_error='Forbidden): secrets is forbidden' ;;
    transport) expected_lookup_error='connection refused' ;;
  esac
  [[ "$lookup_output" == *"$expected_lookup_error"* ]] || {
    echo "Secret lookup diagnostic omitted kubectl's ${lookup_failure} error" >&2
    printf '%s\n' "$lookup_output" >&2
    exit 1
  }
done

# Exercise the actual single-snapshot Secret reader with mocked kubectl. Verify
# dotted JSONPath keys, one read for all requested fields, and fail-closed errors.
secret_snapshot_reader="$fixture_dir/read-secret-snapshot.sh"
{
  extract_source_range "$standalone_grpc_tls" '^read_secret_snapshot[(][)]' '^apply_secret[(][)]'
  cat <<'EOF'
namespace=contract
lookup_mode="$1"
kubectl() {
  local expected='-n contract get secret target --ignore-not-found -o jsonpath={.metadata.name}{"|"}{.data.ca\.crt}{"|"}{.data.tls\.crt}{"|"}{.data.tls\.key}'
  [[ "$*" == "$expected" ]] || {
    echo "unexpected kubectl arguments: $*" >&2
    return 2
  }
  printf '%s\n' "$*" >>"$MOCK_KUBECTL_LOG"
  case "$lookup_mode" in
    present) printf 'target|Y2E=|Y2VydA==|a2V5' ;;
    missing) return 0 ;;
    denied) echo 'Error from server (Forbidden): secrets is forbidden' >&2; return 1 ;;
  esac
}

if read_secret_snapshot target ca.crt "$OUTPUT_DIR/ca.crt" \
  tls.crt "$OUTPUT_DIR/tls.crt" tls.key "$OUTPUT_DIR/tls.key"; then
  snapshot_status=0
else
  snapshot_status=$?
fi
printf '%s\n' "$snapshot_status" >"$OUTPUT_DIR/status"
[[ "$snapshot_status" -ne 3 ]]
EOF
} >"$secret_snapshot_reader"
MOCK_KUBECTL_LOG="$fixture_dir/snapshot-kubectl.log" OUTPUT_DIR="$fixture_dir" \
  bash "$secret_snapshot_reader" present
expected_snapshot_jsonpath='-n contract get secret target --ignore-not-found -o jsonpath={.metadata.name}{"|"}{.data.ca\.crt}{"|"}{.data.tls\.crt}{"|"}{.data.tls\.key}'
[[ "$(wc -l <"$fixture_dir/snapshot-kubectl.log")" -eq 1 && \
  "$(<"$fixture_dir/snapshot-kubectl.log")" == "$expected_snapshot_jsonpath" ]] || {
  echo "Secret snapshot did not use one read with escaped dotted keys" >&2
  cat "$fixture_dir/snapshot-kubectl.log" >&2
  exit 1
}
[[ "$(<"$fixture_dir/status")" == 0 && "$(<"$fixture_dir/ca.crt")" == ca && \
  "$(<"$fixture_dir/tls.crt")" == cert && "$(<"$fixture_dir/tls.key")" == key ]] || {
  echo "Secret snapshot did not decode all requested fields" >&2
  exit 1
}
MOCK_KUBECTL_LOG="$fixture_dir/missing-snapshot-kubectl.log" OUTPUT_DIR="$fixture_dir" \
  bash "$secret_snapshot_reader" missing
[[ "$(<"$fixture_dir/status")" == 1 ]] || {
  echo "Missing Secret snapshot did not return the ordinary missing status" >&2
  exit 1
}
snapshot_failure_log="$fixture_dir/denied-snapshot-kubectl.log"
if snapshot_failure_output="$(
  MOCK_KUBECTL_LOG="$snapshot_failure_log" OUTPUT_DIR="$fixture_dir" \
    bash "$secret_snapshot_reader" denied 2>&1
)"; then
  echo "Secret snapshot continued after a Kubernetes read failure" >&2
  exit 1
fi
[[ "$(<"$fixture_dir/status")" == 3 && \
  "$snapshot_failure_output" == *"failed to fetch Kubernetes Secret snapshot contract/target"* && \
  "$snapshot_failure_output" == *"Forbidden): secrets is forbidden"* ]] || {
  echo "Secret snapshot failure did not fail closed with a useful diagnostic" >&2
  printf '%s\n' "$snapshot_failure_output" >&2
  exit 1
}

# Exercise the standalone reuse validator with one canonical leaf and three
# malformed profiles. This sources only the target helper functions so the
# contract remains independent of Kubernetes and tests the exact checks used
# before an existing Secret is projected again.
echo "dev-demo certificate fixture: begin" >&2
certificate_fixture_dir="$fixture_dir/certificates"
mkdir -p "$certificate_fixture_dir"
echo "dev-demo certificate fixture: generating CA" >&2
openssl req -x509 -newkey rsa:2048 -nodes \
  -keyout "$certificate_fixture_dir/ca.key" \
  -out "$certificate_fixture_dir/ca.crt" \
  -days 365 -subj '/CN=FireMUD standalone contract CA' >/dev/null 2>&1
echo "dev-demo certificate fixture: generating canonical workload certificate" >&2
"$ROOT_DIR/dev-tools/certs/generate-dev-certs.sh" --workload \
  "$certificate_fixture_dir/ca.crt" "$certificate_fixture_dir/ca.key" \
  "$certificate_fixture_dir/valid.crt" "$certificate_fixture_dir/valid.key" \
  pr-42 game-design-service
key_pem_label="$(head -n 1 "$certificate_fixture_dir/valid.key")"
[[ "$key_pem_label" == '-----BEGIN PRIVATE KEY-----' ]] || {
  echo "generated publication key is not PKCS#8: $key_pem_label" >&2
  exit 1
}
key_profile="$(openssl pkey -in "$certificate_fixture_dir/valid.key" -text -noout 2>/dev/null \
  | head -n 1)"
if ! grep -Eq '^Private-Key: \(2048 bit(, [0-9]+ primes)?\)$' <<<"$key_profile"; then
  echo "generated publication key does not match the RSA 2048 profile: $key_profile" >&2
  exit 1
fi
openssl pkey -in "$certificate_fixture_dir/valid.key" -check -noout >/dev/null 2>&1 || {
  echo "generated publication key failed OpenSSL key validation" >&2
  exit 1
}
"$ROOT_DIR/dev-tools/certs/generate-dev-certs.sh" --workload \
  "$certificate_fixture_dir/ca.crt" "$certificate_fixture_dir/ca.key" \
  "$certificate_fixture_dir/social-groups.crt" "$certificate_fixture_dir/social-groups.key" \
  pr-42 social-groups-service
social_groups_sans="$(openssl x509 -in "$certificate_fixture_dir/social-groups.crt" \
  -noout -ext subjectAltName)"
grep -Fq 'URI:spiffe://firemud/ns/pr-42/sa/social-groups-service' \
  <<<"$social_groups_sans" || {
  echo "generated Social Groups certificate is missing its exact SPIFFE identity" >&2
  exit 1
}
grep -Fq 'DNS:social-groups-service.pr-42.svc.cluster.local' \
  <<<"$social_groups_sans" || {
  echo "generated Social Groups certificate is missing its exact Service DNS SAN" >&2
  exit 1
}
if "$ROOT_DIR/dev-tools/certs/generate-dev-certs.sh" --workload \
  "$certificate_fixture_dir/ca.crt" "$certificate_fixture_dir/ca.key" \
  "$certificate_fixture_dir/unsupported.crt" "$certificate_fixture_dir/unsupported.key" \
  pr-42 unsupported-service >"$certificate_fixture_dir/unsupported.stdout" \
  2>"$certificate_fixture_dir/unsupported.stderr"; then
  echo "workload certificate helper accepted an unlisted service" >&2
  exit 1
fi
grep -Fq 'unsupported gRPC workload identity: unsupported-service' \
  "$certificate_fixture_dir/unsupported.stderr" || {
  echo "workload certificate helper rejected an unknown service without the expected diagnostic" >&2
  exit 1
}
echo "dev-demo certificate fixture: canonical workload certificate generated" >&2

make_profile_certificate() {
  local name="$1"
  local basic_constraints="$2"
  local key_usage="$3"
  local extended_key_usage="$4"
  local config="$certificate_fixture_dir/${name}.cnf"
  local key="$certificate_fixture_dir/${name}.key"
  local csr="$certificate_fixture_dir/${name}.csr"
  local serial="$certificate_fixture_dir/${name}.srl"
  echo "dev-demo certificate fixture: generating profile ${name}" >&2
  cat >"$config" <<EOF
[req]
distinguished_name = req_distinguished_name
req_extensions = v3_req
prompt = no

[req_distinguished_name]
CN = firemud-grpc-game-design-service

[v3_req]
basicConstraints = ${basic_constraints}
keyUsage = ${key_usage}
extendedKeyUsage = ${extended_key_usage}
subjectAltName = @alt_names

[alt_names]
URI.1 = spiffe://firemud/ns/pr-42/sa/game-design-service
DNS.1 = game-design-service
DNS.2 = game-design-service.pr-42
DNS.3 = game-design-service.pr-42.svc
DNS.4 = game-design-service.pr-42.svc.cluster.local
EOF
  openssl genrsa -out "$key" 2048 >/dev/null 2>&1
  openssl req -new -key "$key" -config "$config" -out "$csr" >/dev/null 2>&1
  openssl x509 -req -in "$csr" \
    -CA "$certificate_fixture_dir/ca.crt" \
    -CAkey "$certificate_fixture_dir/ca.key" \
    -CAserial "$serial" -CAcreateserial -out "$certificate_fixture_dir/${name}.crt" \
    -days 365 -sha256 -extensions v3_req -extfile "$config" >/dev/null 2>&1
  echo "dev-demo certificate fixture: profile ${name} generated" >&2
}

make_profile_certificate \
  ca-leaf critical,CA:true critical,keyCertSign,cRLSign serverAuth,clientAuth
make_profile_certificate \
  missing-key-usage critical,CA:false critical,digitalSignature serverAuth,clientAuth
make_profile_certificate \
  missing-eku critical,CA:false critical,digitalSignature,keyEncipherment serverAuth
echo "dev-demo certificate fixture: malformed profiles generated" >&2
printf 'not a certificate\n' >"$certificate_fixture_dir/unparseable.crt"

validator_source="$certificate_fixture_dir/validate-workload-certificate.sh"
{
  extract_source_range "$standalone_grpc_tls" '^assert_key_matches_certificate[(][)]' '^ca_bundle_contains[(][)]'
  extract_source_range "$standalone_grpc_tls" '^assert_certificate_unexpired[(][)]' '^validate_workload_certificate[(][)]'
  extract_source_range "$standalone_grpc_tls" '^validate_workload_certificate[(][)]' '^shared_ca='
} >"$validator_source"
echo "dev-demo certificate fixture: validator extracted" >&2

expiry_helper_source="$certificate_fixture_dir/validate-certificate-expiry.sh"
extract_source_range "$standalone_grpc_tls" '^assert_certificate_unexpired[(][)]' '^validate_workload_certificate[(][)]' >"$expiry_helper_source"
expiry_fixture_dir="$certificate_fixture_dir/expiry"
mkdir -p "$expiry_fixture_dir/newcerts"
: >"$expiry_fixture_dir/index.txt"
printf '1000\n' >"$expiry_fixture_dir/serial"
cat >"$expiry_fixture_dir/openssl.cnf" <<EOF
[ ca ]
default_ca = CA_default
[ CA_default ]
database = $expiry_fixture_dir/index.txt
serial = $expiry_fixture_dir/serial
new_certs_dir = $expiry_fixture_dir/newcerts
private_key = $certificate_fixture_dir/ca.key
certificate = $certificate_fixture_dir/ca.crt
default_md = sha256
policy = policy_any
[ policy_any ]
commonName = supplied
[ v3_ca ]
basicConstraints = critical,CA:true,pathlen:0
keyUsage = critical,keyCertSign,cRLSign
[ v3_leaf ]
basicConstraints = critical,CA:false
keyUsage = critical,digitalSignature,keyEncipherment
extendedKeyUsage = serverAuth,clientAuth
EOF
openssl req -newkey rsa:2048 -nodes \
  -keyout "$expiry_fixture_dir/expired-ca.key" \
  -out "$expiry_fixture_dir/expired-ca.csr" \
  -subj '/CN=expired-contract-CA' >/dev/null 2>&1
openssl ca -selfsign -batch -config "$expiry_fixture_dir/openssl.cnf" \
  -keyfile "$expiry_fixture_dir/expired-ca.key" \
  -in "$expiry_fixture_dir/expired-ca.csr" \
  -out "$expiry_fixture_dir/expired-ca.crt" \
  -startdate 20200101000000Z -enddate 20200102000000Z \
  -extensions v3_ca >/dev/null 2>&1
openssl req -newkey rsa:2048 -nodes \
  -keyout "$expiry_fixture_dir/expired-leaf.key" \
  -out "$expiry_fixture_dir/expired-leaf.csr" \
  -subj '/CN=expired-contract-leaf' >/dev/null 2>&1
openssl ca -batch -config "$expiry_fixture_dir/openssl.cnf" \
  -in "$expiry_fixture_dir/expired-leaf.csr" \
  -out "$expiry_fixture_dir/expired-leaf.crt" \
  -startdate 20200101000000Z -enddate 20200102000000Z \
  -extensions v3_leaf >/dev/null 2>&1

expect_expired_certificate() {
  local description="$1"
  local rotation_resources="$2"
  local expected_message="$3"
  local certificate="$4"
  local output
  if output="$(
    {
      # shellcheck disable=SC1090 # The test extracts the exact expiry helper body.
      source "$expiry_helper_source"
      assert_certificate_unexpired "$certificate" "$description" "$rotation_resources"
    } 2>&1
  )"; then
    echo "accepted expired certificate for ${description}" >&2
    exit 1
  fi
  [[ "$output" == *"$expected_message"* ]] || {
    echo "expired certificate diagnostic lacked: ${expected_message}" >&2
    printf '%s\n' "$output" >&2
    exit 1
  }
}

expect_expired_certificate \
  'cert-manager CA projection in Secret pr-42/firemud-grpc-game-design-service' \
  'Certificate/pr-42/pr-42-grpc-game-design-service Secret/pr-42/firemud-grpc-game-design-service' \
  'delete these retained Certificates and Secrets before rerunning: Certificate/pr-42/pr-42-grpc-game-design-service Secret/pr-42/firemud-grpc-game-design-service' \
  "$expiry_fixture_dir/expired-ca.crt"
expect_expired_certificate \
  'shared gRPC TLS client certificate in Secret pr-42/firemud-grpc-tls' \
  'Secret/pr-42/firemud-grpc-tls Certificate/pr-42/pr-42-grpc-game-design-service Secret/pr-42/firemud-grpc-game-design-service' \
  'delete these retained Certificates and Secrets before rerunning: Secret/pr-42/firemud-grpc-tls Certificate/pr-42/pr-42-grpc-game-design-service Secret/pr-42/firemud-grpc-game-design-service' \
  "$expiry_fixture_dir/expired-leaf.crt"
expect_expired_certificate \
  'cert-manager publication certificate in Secret pr-42/firemud-grpc-game-design-service' \
  'Certificate/pr-42/pr-42-grpc-game-design-service Secret/pr-42/firemud-grpc-game-design-service' \
  'delete these retained Certificates and Secrets before rerunning: Certificate/pr-42/pr-42-grpc-game-design-service Secret/pr-42/firemud-grpc-game-design-service' \
  "$expiry_fixture_dir/expired-leaf.crt"
python3 - "$standalone_grpc_tls" <<'PY'
import sys
from pathlib import Path

source = Path(sys.argv[1]).read_text(encoding="utf-8")
ca_expiry = source.index('assert_certificate_unexpired "$workload_ca"')
leaf_expiry = source.index('assert_certificate_unexpired "$workload_cert"')
leaf_verification = source.index(
    'openssl verify -CAfile "$workload_ca" "$workload_cert"'
)
shared_branch_start = source.index('if ((shared_snapshot_status == 0)); then')
shared_branch_end = source.index('\nelse\n', shared_branch_start)
shared_branch = source[shared_branch_start:shared_branch_end]
shared_cert_parse = shared_branch.index('openssl x509 -in "$shared_cert" -noout')
shared_cert_expiry = shared_branch.index('assert_certificate_unexpired "$shared_cert"')
shared_key_match = shared_branch.index('assert_key_matches_certificate "$shared_cert" "$shared_key"')
assert ca_expiry < leaf_verification
assert leaf_expiry < leaf_verification
assert shared_cert_parse < shared_cert_expiry < shared_key_match
assert 'shared gRPC TLS client certificate in Secret ' in shared_branch
assert 'shared_rotation_resources' in shared_branch
assert 'read_secret_file "$ca_secret" ca.key' not in source
assert '--from-file=ca.key=' not in source
assert 'openssl genrsa -out "$source_key"' not in source
assert 'kubectl -n "$namespace" delete secret firemud-grpc-ca --ignore-not-found' in source
assert source.index('delete secret firemud-grpc-ca') > leaf_verification
PY

if ! (
  # shellcheck disable=SC2030 # The extracted validator reads this subshell-local namespace.
  export namespace=pr-42
  # shellcheck disable=SC1090 # The test extracts the exact target function body.
  source "$validator_source"
  validate_workload_certificate \
    "$certificate_fixture_dir/valid.crt" \
    "$certificate_fixture_dir/valid.key" \
    game-design-service
); then
  echo "canonical standalone workload certificate was rejected" >&2
  exit 1
fi
echo "dev-demo certificate fixture: canonical workload certificate accepted" >&2

expect_invalid_workload_profile() {
  local name="$1"
  local expected_message="$2"
  local certificate="${3:-$certificate_fixture_dir/${name}.crt}"
  local key="${4:-$certificate_fixture_dir/${name}.key}"
  local output
  if output="$(
    {
      # shellcheck disable=SC2031 # The extracted validator reads this command-substitution namespace.
      export namespace=pr-42
      # shellcheck disable=SC1090 # The test extracts the exact target function body.
      source "$validator_source"
      validate_workload_certificate \
        "$certificate" \
        "$key" \
        game-design-service
    } 2>&1
  )"; then
    echo "accepted invalid standalone certificate profile: ${name}" >&2
    exit 1
  fi
  [[ "$output" == *"$expected_message"* ]] || {
    echo "invalid ${name} profile lacked diagnostic: ${expected_message}" >&2
    printf '%s\n' "$output" >&2
    exit 1
  }
}

expect_invalid_workload_profile ca-leaf 'workload certificate must be a non-CA leaf'
expect_invalid_workload_profile missing-key-usage 'key usage must be exactly digitalSignature/keyEncipherment'
expect_invalid_workload_profile missing-eku 'EKU must be exactly serverAuth/clientAuth'
expect_invalid_workload_profile unparseable 'workload certificate could not be parsed' \
  "$certificate_fixture_dir/unparseable.crt" "$certificate_fixture_dir/valid.key"
expect_invalid_workload_profile mismatched-key 'certificate and private key do not match' \
  "$certificate_fixture_dir/valid.crt" "$certificate_fixture_dir/ca.key"
echo "dev-demo certificate fixture: malformed profiles rejected" >&2

expect_mode() {
  local expected="$1"
  local fixture="$2"
  local path="$fixture_dir/values.yaml"
  local actual
  printf '%s' "$fixture" >"$path"
  actual="$(python3 "$mode_resolver" "$path")"
  [[ "$actual" == "$expected" ]] || {
    echo "expected mode ${expected}, got ${actual}" >&2
    exit 1
  }
}

expect_invalid_mode() {
  local fixture="$1"
  local path="$fixture_dir/values.yaml"
  printf '%s' "$fixture" >"$path"
  if python3 "$mode_resolver" "$path" >/dev/null 2>&1; then
    echo "mode resolver accepted an invalid values document" >&2
    exit 1
  fi
}

expect_mode standalone ''
expect_mode standalone $'previewStack:\n'
expect_mode standalone $'previewStack: null\n'
expect_mode standalone $'previewStack:\n  enabled: true\n'
expect_mode standalone $'previewStack:\n  certificateIdentity:\n'
expect_mode standalone $'previewStack:\n  certificateIdentity: null\n'
expect_mode standalone $'previewStack:\n  certificateIdentity:\n    mode: standalone\n'
expect_mode hosted-controller $'previewStack:\n  certificateIdentity:\n    mode: hosted-controller\n'
expect_mode standalone $'defaults: &defaults\n  certificateIdentity:\n    mode: hosted-controller\npreviewStack:\n  <<: *defaults\n  certificateIdentity:\n'
expect_mode hosted-controller $'defaults: &defaults\n  certificateIdentity:\n    mode: hosted-controller\npreviewStack:\n  <<: *defaults\n'
expect_invalid_mode $'identity: &identity\n  mode: standalone\npreviewStack:\n  certificateIdentity:\n    <<: *identity\n    mode: hosted-controller\n'
expect_invalid_mode $'identity: &identity\n  mode: hosted-controller\npreviewStack:\n  certificateIdentity:\n    <<: *identity\n    mode: standalone\n'
expect_invalid_mode $'previewStack: [\n'
expect_invalid_mode $'previewStack: []\n'
expect_invalid_mode $'previewStack: true\n'
expect_invalid_mode $'previewStack:\n  certificateIdentity: []\n'
expect_invalid_mode $'previewStack:\n  certificateIdentity: true\n'
expect_invalid_mode $'previewStack:\n  certificateIdentity:\n    mode: standalone\n    mode: hosted-controller\n'
expect_invalid_mode $'previewStack:\n  certificateIdentity:\n    mode: true\n'
expect_invalid_mode $'previewStack:\n  certificateIdentity:\n    mode: controller\n'

valid_head="abcdef1234567890abcdef1234567890abcdef12"
bash "$target_validator" dev "$valid_head" "$valid_head" 32016

expect_invalid_target() {
  local expected_diagnostic="$1"
  shift
  local validation_output
  if validation_output="$(bash "$target_validator" "$@" 2>&1)"; then
    echo "dev-demo target validator accepted an invalid target: $*" >&2
    exit 1
  fi
  if [[ "$validation_output" != *"$expected_diagnostic"* ]]; then
    echo "dev-demo target validator lacked diagnostic: $expected_diagnostic" >&2
    exit 1
  fi
}

expect_invalid_target "Invalid dev-demo runtime namespace" pr-42 "$valid_head" "$valid_head" 32016
expect_invalid_target "Invalid dev-demo head SHA" dev "${valid_head^^}" "$valid_head" 32016
expect_invalid_target "Invalid dev-demo image tag" dev "$valid_head" "" 32016
expect_invalid_target "Invalid dev-demo image tag" dev "$valid_head" 'invalid/tag' 32016
expect_invalid_target "Invalid dev-demo Telnet port" dev "$valid_head" "$valid_head" 32017

python3 - "$workflow" "$reconciler" "$requester" "$waiter" "$annotator" "$target_validator" "$reconcile_step" "$mode_action" "$ROOT_DIR/.github/workflows/hosted-identity-request.yml" "$ROOT_DIR/dev-tools/validation/check_dev_demo_summary.py" <<'PY'
from __future__ import annotations

import importlib.util
import json
import os
import subprocess
import sys
import tempfile
from pathlib import Path

import yaml

workflow_path, reconciler_path, requester_path, waiter_path, annotator_path, target_validator_path, reconcile_script_path, mode_action_path, hosted_identity_workflow_path, validator_script_path = map(
    Path, sys.argv[1:]
)
repository_root = workflow_path.parents[2]
validator_spec = importlib.util.spec_from_file_location(
    "dev_demo_summary_validator_contract", validator_script_path
)
if validator_spec is None or validator_spec.loader is None:
    raise SystemExit(f"could not load dev-demo summary validator: {validator_script_path}")
validator = importlib.util.module_from_spec(validator_spec)
sys.modules[validator_spec.name] = validator
validator_spec.loader.exec_module(validator)
workflow = yaml.safe_load(workflow_path.read_text(encoding="utf-8"))
reconciler = yaml.safe_load(reconciler_path.read_text(encoding="utf-8"))
hosted_identity_workflow = yaml.safe_load(
    hosted_identity_workflow_path.read_text(encoding="utf-8")
)
requester = requester_path.read_text(encoding="utf-8")
waiter = waiter_path.read_text(encoding="utf-8")
annotator = annotator_path.read_text(encoding="utf-8")
target_validator = target_validator_path.read_text(encoding="utf-8")
reconcile_script = reconcile_script_path.read_text(encoding="utf-8")
mode_action = yaml.safe_load(mode_action_path.read_text(encoding="utf-8"))

repository_dispatch = workflow[True]["repository_dispatch"]
if repository_dispatch != {"types": ["dev-demo"]}:
    raise SystemExit("dev-demo must use the typed repository_dispatch handoff")

expected_mode_step = {
    "name": "Resolve certificate identity mode",
    "id": "certificate-identity",
    "uses": "./.github/actions/resolve-certificate-identity-mode",
    "with": {
        "values-file": "k8s/helm/firemud/values-hosted-shared.example.yaml",
    },
}
if mode_action["outputs"]["mode"]["value"] != "${{ steps.resolve.outputs.mode }}":
    raise SystemExit("certificate identity action does not expose its validated mode")

if workflow["concurrency"] != {
    "group": "dev-demo-${{ github.workflow }}",
    "cancel-in-progress": False,
}:
    raise SystemExit("dev-demo lifecycle must remain non-cancelling")
if workflow["jobs"]["dev-demo-deploy"]["timeout-minutes"] != 150:
    raise SystemExit("dev-demo deploy timeout must remain 150 minutes")
if workflow["jobs"]["dev-demo-destroy"]["timeout-minutes"] != 60:
    raise SystemExit("dev-demo destroy timeout must remain 60 minutes")
if reconciler["concurrency"]["cancel-in-progress"] is not False:
    raise SystemExit("dev-demo reconciler must remain non-cancelling")
if reconciler["jobs"]["reconcile-dev-demo"]["timeout-minutes"] != 9:
    raise SystemExit("dev-demo reconciler timeout must remain shorter than its schedule cadence")

plan_steps = workflow["jobs"]["dev-demo-plan"]["steps"]
expected_run_name = (
    "Develop Dev Demo Environment ${{ github.event.client_payload.action || 'deploy' }} "
    "head-${{ github.event.client_payload.head_sha || github.sha }}"
)
if workflow.get("run-name") != expected_run_name:
    raise SystemExit("dev-demo lifecycle lacks the immutable action/target run name")
derive_run = next(step["run"] for step in plan_steps if step.get("id") == "derive")
for required in (
    'RUNTIME_NAMESPACE="dev"',
    'RELEASE_NAME="dev"',
    'Invalid dev-demo action',
    'Invalid dev-demo head SHA',
    'Invalid dev-demo image tag',
    'Invalid dev-demo hostname',
    'Invalid dev-demo Telnet port',
):
    if required not in derive_run:
        raise SystemExit(f"dev-demo plan lacks pre-mutation validation: {required}")
normalization = 'HEAD_SHA="${HEAD_SHA,,}"'
deploy_event_sha = 'EVENT_SHA="${{ github.sha }}"'
deploy_head_match = 'if [[ "$HEAD_SHA" != "$EVENT_SHA" ]]'
image_tag_default = 'IMAGE_TAG="${HEAD_SHA}"'
head_validation = '[[ ! "$HEAD_SHA" =~ ^[0-9A-Fa-f]{40}$ ]]'
head_output = 'echo "head_sha=${HEAD_SHA}"'
for required in (
    normalization,
    deploy_event_sha,
    deploy_head_match,
    image_tag_default,
    head_validation,
    head_output,
):
    if required not in derive_run:
        raise SystemExit(f"dev-demo plan lacks normalized head handling: {required}")
if not (
    derive_run.index(head_validation)
    < derive_run.index(normalization)
    < derive_run.index(deploy_event_sha)
    < derive_run.index(deploy_head_match)
    < derive_run.index(image_tag_default)
    < derive_run.index(head_output)
):
    raise SystemExit("dev-demo must validate the original head before normalization, tag derivation, and output")

with tempfile.NamedTemporaryFile() as output:
    derive_fixture = derive_run.replace(
        "${{ github.event_name }}", "repository_dispatch"
    ).replace("${{ github.sha }}", "f" * 40)
    fixture_env = os.environ.copy()
    fixture_env.update(
        {
            "INPUT_ACTION": "deploy",
            "INPUT_HEAD_SHA": "F" * 40,
            "INPUT_HOSTNAME": "dev.preview.firedevops.net",
            "INPUT_TELNET_PORT": "32016",
            "INPUT_IMAGE_TAG": "",
            "GITHUB_SHA": "f" * 40,
            "GITHUB_OUTPUT": output.name,
        }
    )
    subprocess.run(["bash", "-c", derive_fixture], check=True, env=fixture_env)
    output.seek(0)
    derived_outputs = dict(
        line.decode("utf-8").rstrip("\n").split("=", 1) for line in output
    )
normalized_fixture_head = "f" * 40
if derived_outputs.get("head_sha") != normalized_fixture_head:
    raise SystemExit("dev-demo plan did not normalize an uppercase dispatch head")
if derived_outputs.get("image_tag") != normalized_fixture_head:
    raise SystemExit("dev-demo default image tag did not use the normalized dispatch head")
if derived_outputs.get("release_name") != "dev":
    raise SystemExit("dev-demo plan did not derive the canonical dev release identity")

with tempfile.NamedTemporaryFile() as mismatched_output:
    mismatched_env = fixture_env.copy()
    mismatched_env.update(
        {
            "INPUT_HEAD_SHA": "b" * 40,
            "GITHUB_OUTPUT": mismatched_output.name,
        }
    )
    mismatched = subprocess.run(
        ["bash", "-c", derive_fixture],
        check=False,
        env=mismatched_env,
        capture_output=True,
        text=True,
    )
    if mismatched.returncode == 0:
        raise SystemExit("dev-demo deploy accepted a dispatch head that mismatched github.sha")
    if "Deploy head SHA must match the GitHub event SHA" not in mismatched.stderr:
        raise SystemExit("dev-demo deploy mismatch lacked the fail-closed SHA diagnostic")

with tempfile.NamedTemporaryFile() as destroy_output:
    destroy_env = fixture_env.copy()
    destroy_env.update(
        {
            "INPUT_ACTION": "destroy",
            "INPUT_HEAD_SHA": "b" * 40,
            "GITHUB_OUTPUT": destroy_output.name,
        }
    )
    subprocess.run(["bash", "-c", derive_fixture], check=True, env=destroy_env)
    destroy_output.seek(0)
    destroy_outputs = dict(
        line.decode("utf-8").rstrip("\n").split("=", 1) for line in destroy_output
    )
    if (
        destroy_outputs.get("action") != "destroy"
        or destroy_outputs.get("head_sha") != "b" * 40
    ):
        raise SystemExit("dev-demo destroy must accept its older recorded head")

deploy_steps = workflow["jobs"]["dev-demo-deploy"]["steps"]
deploy_by_name = {step.get("name"): step for step in deploy_steps if isinstance(step, dict)}
deploy_names = [step.get("name") for step in deploy_steps if isinstance(step, dict)]
workflow_deploy_run = deploy_by_name["Deploy dev-demo release"].get("run", "")
staged_rollout_script = repository_root / "dev-tools/hosted/dev-demo/deploy-staged-dev-demo.sh"
deploy_run = staged_rollout_script.read_text(encoding="utf-8")
quiesced_upgrade = '--set "previewStack.services[${game_design_service_index}].replicaCount=0"'
if workflow_deploy_run.count("\\\n") != 3:
    raise SystemExit("dev-demo staged rollout arguments must retain Bash line continuations after YAML parsing")
if (
    "deploy-staged-dev-demo.sh" not in workflow_deploy_run
    or "${{ needs.dev-demo-plan.outputs.namespace }}" not in workflow_deploy_run
    or "${{ needs.dev-demo-plan.outputs.release_name }}" not in workflow_deploy_run
    or "/tmp/dev-demo-values.yaml" not in workflow_deploy_run
):
    raise SystemExit("dev-demo must invoke the staged rollout script with namespace, release, and values path")
if deploy_by_name["Deploy dev-demo release"]["env"].get("RETAINED_ACTIVATION") != (
    "${{ steps.v2-migration-mode.outputs.activation }}"
):
    raise SystemExit("the final writer readback must be bound to retained activation")
with tempfile.TemporaryDirectory() as directory:
    rollout_calls = Path(directory) / "rollout-calls"
    rollout_command = workflow_deploy_run.replace(
        "${{ needs.dev-demo-plan.outputs.namespace }}", "dev",
    ).replace("${{ needs.dev-demo-plan.outputs.release_name }}", "dev")
    fake_bash = """
bash() {
  if [[ "$#" == 3 && "$1" == ./dev-tools/deploy/quiesce-v2-schema-migrations.sh &&
    "$2" == --verify-only && "$3" == dev ]]; then
    echo verify >>"$ROLLOUT_CALLS"
    [[ "$WRITER_STATE" == quiescent ]]
  elif [[ "$#" == 4 && "$1" == ./dev-tools/hosted/dev-demo/deploy-staged-dev-demo.sh &&
    "$2" == dev && "$3" == dev && "$4" == /tmp/dev-demo-values.yaml ]]; then
    echo helm >>"$ROLLOUT_CALLS"
  else
    return 2
  fi
}
"""
    for retained, writer_state, expected_status, expected_calls in (
        ("true", "quiescent", 0, ["verify", "helm"]),
        ("true", "rescaled", 1, ["verify"]),
        ("false", "rescaled", 0, ["helm"]),
    ):
        rollout_calls.write_text("", encoding="utf-8")
        result = subprocess.run(
            ["bash", "-c", fake_bash + rollout_command],
            env={
                **os.environ, "RETAINED_ACTIVATION": retained, "RUNTIME_NAMESPACE": "dev",
                "WRITER_STATE": writer_state, "ROLLOUT_CALLS": str(rollout_calls),
            },
            capture_output=True,
            check=False,
        )
        if (
            result.returncode != expected_status
            or rollout_calls.read_text(encoding="utf-8").splitlines() != expected_calls
        ):
            raise SystemExit("retained activation must stop before Helm if a writer restarts")
if deploy_run.count("helm upgrade --install") != 2:
    raise SystemExit("dev-demo must use separate participant-first and publication restore chart upgrades")
if deploy_run.count("game_design_service_index=") != 1 or "previewStack.services[3].replicaCount=0" in deploy_run:
    raise SystemExit("dev-demo must derive the Game Design chart index from rendered values")
resolver_start = 'game_design_service_index="$(python3 - "$values_file" <<\'PY\'\n'
resolver_end = "\nPY\n)\""
resolver_start_index = deploy_run.find(resolver_start)
resolver_end_index = deploy_run.find(resolver_end, resolver_start_index)
if resolver_start_index < 0 or resolver_end_index < 0:
    raise SystemExit("dev-demo must use a bounded inline resolver for rendered Game Design values")
resolver_python = deploy_run[
    resolver_start_index + len(resolver_start) : resolver_end_index
]
with tempfile.TemporaryDirectory() as resolver_dir:
    resolver_dir_path = Path(resolver_dir)
    resolver_script = resolver_dir_path / "resolve-game-design-index.py"
    resolver_script.write_text(resolver_python, encoding="utf-8")

    def resolve_index(service_names):
        values_path = resolver_dir_path / "values.yaml"
        values_path.write_text(
            yaml.safe_dump({"previewStack": {"services": [{"name": name} for name in service_names]}}),
            encoding="utf-8",
        )
        return subprocess.run(
            [sys.executable, str(resolver_script), str(values_path)],
            capture_output=True,
            text=True,
            check=False,
        )

    reordered_index = resolve_index(
        ["world-management-service", "game-design-service", "game-logic-service"]
    )
    if reordered_index.returncode != 0 or reordered_index.stdout.strip() != "1":
        raise SystemExit("dev-demo Game Design index resolver must select the exact name after reordering")
    for invalid_names, expected_count in (
        (["world-management-service"], 0),
        (["game-design-service", "game-design-service"], 2),
    ):
        invalid_index = resolve_index(invalid_names)
        if invalid_index.returncode == 0 or f"found {expected_count}" not in invalid_index.stderr:
            raise SystemExit("dev-demo Game Design index resolver must refuse missing or duplicate names")
if not (
    deploy_run.index(quiesced_upgrade) < deploy_run.rindex("helm upgrade --install")
    and deploy_run.index("--wait", deploy_run.index(quiesced_upgrade))
    < deploy_run.rindex("helm upgrade --install")
):
    raise SystemExit("dev-demo must wait for participants with Game Design at zero replicas before restoring it")
first_helm = deploy_run.index("helm upgrade --install")
second_helm = deploy_run.index("helm upgrade --install", first_helm + 1)
if not first_helm < second_helm:
    raise SystemExit("dev-demo must keep the participant-first and publication-restore Helm upgrades ordered")
for required in (
    'closed_selector="firemud-game-design-migration-quiesced"',
    "trap leave_game_design_closed_on_failure EXIT",
    "assert_no_reserved_selector_pods()",
    "count_old_game_design_pods()",
    "close_game_design_admission()",
    'get service "$game_design_service"',
    'if [[ -z "$service_json" ]]; then',
    'get deployment "$game_design_service"',
    '--ignore-not-found -o json',
    'Game Design Service is absent but a Deployment remains',
    'Game Design Service is absent but old Pods remain',
    '(.spec.selector == {app: $service} or .spec.selector == {app: $selector})',
    "admission_mutation_started=true",
    'patch service "$game_design_service"',
    '.spec.selector == {app: $selector}',
    "get endpointslices.discovery.k8s.io",
    'deployment/$game_design_service" --replicas=0',
    '(.status.phase // "Unknown") != "Succeeded"',
    '(.status.phase // "Unknown") != "Failed"',
    'old_pod_count="$(count_old_game_design_pods "$pods_json")"',
):
    if required not in deploy_run or deploy_run.index(required) >= first_helm:
        raise SystemExit(f"dev-demo must prove Game Design admission closure and drain before participants: {required}")
if deploy_run.index("generation has passed Helm's readiness gate") >= second_helm:
    raise SystemExit("dev-demo must restore Game Design only after the participant readiness gate")
reclose_marker = "The participant chart reapplies the canonical Service selector"
if not (
    reclose_marker in deploy_run
    and first_helm < deploy_run.index(reclose_marker) < second_helm
):
    raise SystemExit("dev-demo must re-close Game Design admission after the participant chart and before restore")
if deploy_run.index("deploy_complete=true") <= second_helm:
    raise SystemExit("dev-demo must keep Game Design admission fail-closed until the restore Service selector is verified")
restore_readback = 'restored_service_json="$(kubectl -n "$runtime_namespace" get service "$game_design_service" -o json)"'
if not (
    second_helm < deploy_run.index(restore_readback) < deploy_run.index("deploy_complete=true")
    and '.spec.selector == {app: $service}' in deploy_run[deploy_run.index(restore_readback):]
):
    raise SystemExit("dev-demo must verify the canonical Game Design selector after publication restore")
if deploy_run.rindex("trap - EXIT") <= second_helm:
    raise SystemExit("dev-demo must remove its Game Design failure trap only after publication restore verification")
if "set -euo pipefail" not in deploy_run:
    raise SystemExit("dev-demo staged rollout must stop before restoring Game Design after a failed participant rollout")
hosted_values = yaml.safe_load(
    (repository_root / "k8s/helm/firemud/values-hosted-shared.example.yaml").read_text(encoding="utf-8")
)
configured_services = hosted_values["previewStack"]["services"]
game_design_indices = [
    index
    for index, service in enumerate(configured_services)
    if isinstance(service, dict) and service.get("name") == "game-design-service"
]
if len(game_design_indices) != 1:
    raise SystemExit("dev-demo fixture values must define exactly one Game Design chart entry")
with tempfile.TemporaryDirectory() as temp_dir:
    rendered_values_path = Path(temp_dir) / "dev-demo-values.yaml"
    subprocess.run(
        [
            sys.executable,
            str(repository_root / "dev-tools/hosted/dev-demo/render-dev-demo-values.py"),
            str(repository_root / "k8s/helm/firemud/values-hosted-shared.example.yaml"),
            str(rendered_values_path),
            "dev",
            "dev",
            "dev.preview.firedevops.net",
            "contract-test",
            "32016",
        ],
        check=True,
    )
    quiesced_render = subprocess.run(
        [
            "helm",
            "template",
            "dev",
            str(repository_root / "k8s/helm/firemud"),
            "-f",
            str(rendered_values_path),
            "--set",
            f"previewStack.services[{game_design_indices[0]}].replicaCount=0",
        ],
        check=True,
        capture_output=True,
        text=True,
    )
quiesced_deployments = [
    document
    for document in yaml.safe_load_all(quiesced_render.stdout)
    if isinstance(document, dict)
    and document.get("kind") == "Deployment"
    and document.get("metadata", {}).get("name") == "game-design-service"
]
if len(quiesced_deployments) != 1 or quiesced_deployments[0].get("spec", {}).get("replicas") != 0:
    raise SystemExit("Game Design chart render must preserve explicit zero replicas during participant rollout")
deploy_checkouts = [
    step
    for step in deploy_steps
    if str(step.get("uses", "")).startswith("actions/checkout@")
]
if len(deploy_checkouts) != 1:
    raise SystemExit("dev-demo deploy must define exactly one checkout")
if deploy_checkouts[0].get("with", {}).get("ref") != "${{ needs.dev-demo-plan.outputs.head_sha }}":
    raise SystemExit("dev-demo deploy checkout must pin the planned head SHA")
if deploy_checkouts[0].get("with", {}).get("fetch-depth") != 0:
    raise SystemExit("dev-demo deploy must fetch full history for exact migration-range proof")
if deploy_checkouts[0].get("with", {}).get("persist-credentials") is not False:
    raise SystemExit("dev-demo deploy checkout must not persist credentials")
if workflow["jobs"]["dev-demo-deploy"].get("environment") != "trusted-hosted-cluster":
    raise SystemExit("dev-demo deploy must retain the protected hosted-cluster environment")
if deploy_by_name["Resolve certificate identity mode"] != expected_mode_step:
    raise SystemExit("dev-demo deploy must use the shared certificate identity action exactly")
ordered = (
    "Write trusted namespace-manager kubeconfig",
    "Verify dev-demo namespace-manager kubeconfig",
    "Check Hosted identity requester credentials",
    "Require Hosted identity requester credentials",
    "Hold automatic dev-demo namespace reset",
    "Ensure dev-demo namespace exists",
    "Record exact dev-demo runtime target",
    "Bind scoped runtime and certificate roles",
    "Write dev-demo runtime credentials",
    "Write hosted identity requester kubeconfig",
    "Discover HostedEnvironmentIdentity API",
    "Require HostedEnvironmentIdentity API",
    "Apply fixed dev-demo Active request",
    "Wait for all controller identity projections",
    "Quiesce Account, Game Session, and Automation migration writers",
    "Deploy dev-demo release",
    "Record exact deployed dev-demo head",
    "Wait for dev-demo runtime rollouts",
    "Wait for exact dev-demo controller readiness",
    "Validate controller-projected dev-demo identity",
    "Smoke dev-demo over TCP",
    "Summarize dev-demo access",
    "Remove dev-demo kubeconfigs",
)
positions = [deploy_names.index(name) for name in ordered]
if positions != sorted(positions):
    raise SystemExit(f"dev-demo hosted-controller lifecycle order is invalid: {ordered}")

standalone_grpc_setup = (
    "Prepare dev-demo shared gRPC TLS secret",
    "Ensure dev-demo standalone gRPC certificates",
    "Ensure dev-demo gRPC TLS secret exists",
)
standalone_grpc_positions = [deploy_names.index(name) for name in standalone_grpc_setup]
render_position = deploy_names.index("Validate dev-demo chart render")
deploy_position = deploy_names.index("Deploy dev-demo release")
if standalone_grpc_positions != sorted(standalone_grpc_positions) or any(
    position >= render_position or position >= deploy_position
    for position in standalone_grpc_positions
):
    raise SystemExit(
        "dev-demo standalone gRPC leaf and trust Secrets must be prepared before rendering and Helm apply"
    )
for step_name, helper in (
    (
        "Prepare dev-demo shared gRPC TLS secret",
        "ensure-grpc-tls-secret.sh --shared-only",
    ),
    (
        "Ensure dev-demo standalone gRPC certificates",
        "ensure-standalone-grpc-certificates.sh",
    ),
    (
        "Ensure dev-demo gRPC TLS secret exists",
        "ensure-grpc-tls-secret.sh",
    ),
):
    if helper not in deploy_by_name[step_name].get("run", ""):
        raise SystemExit(f"dev-demo {step_name} must invoke {helper}")

identity_steps = (
    "Apply fixed dev-demo Active request",
    "Wait for all controller identity projections",
    "Wait for exact dev-demo controller readiness",
    "Validate controller-projected dev-demo identity",
)
for name in identity_steps:
    condition = deploy_by_name[name].get("if", "")
    for required in (
        "steps.certificate-identity.outputs.mode == 'hosted-controller'",
        "steps.requester-credentials.outputs.available == 'true'",
        "steps.identity-api.outputs.served == 'true'",
    ):
        if required not in condition:
            raise SystemExit(f"{name} is not fail-closed behind {required}")

static_bridge_run = deploy_by_name["Validate dev-demo chart render"]["run"]
operator_bridge_run = deploy_by_name["Validate controller-projected dev-demo identity"]["run"]
for bridge_run, label in (
    (static_bridge_run, "static"),
    (operator_bridge_run, "operator"),
):
    if bridge_run.count("python3 ./dev-tools/deploy/preflight.py hosted-bridge") != 1:
        raise SystemExit(f"dev-demo {label} hosted-bridge proof must invoke preflight exactly once")
    if bridge_run.count("--expected-hosted-telnet-node-port") != 1:
        raise SystemExit(
            f"dev-demo {label} hosted-bridge proof must require the public Telnet NodePort"
        )
    if bridge_run.count("needs.dev-demo-plan.outputs.telnet_port") != 1:
        raise SystemExit(
            f"dev-demo {label} hosted-bridge proof must consume the derived public Telnet port"
        )
    if bridge_run.index("--expected-hosted-telnet-node-port") > bridge_run.index(
        "needs.dev-demo-plan.outputs.telnet_port"
    ):
        raise SystemExit(
            f"dev-demo {label} hosted-bridge proof must pass the expected port flag before its value"
        )

if 'if [[ "$CERTIFICATE_IDENTITY_MODE" == "hosted-controller" ]]; then' not in static_bridge_run:
    raise SystemExit("dev-demo static hosted-bridge proof must remain gated on hosted-controller mode")

runtime_rollout_condition = deploy_by_name["Wait for dev-demo runtime rollouts"].get("if", "")
if "steps.certificate-identity.outputs.mode == 'hosted-controller'" not in runtime_rollout_condition:
    raise SystemExit("dev-demo runtime rollout wait is not fail-closed behind hosted-controller mode")
if "steps.requester-credentials.outputs.available" in runtime_rollout_condition or "steps.identity-api.outputs.served" in runtime_rollout_condition:
    raise SystemExit("dev-demo runtime rollout wait must remain independent of optional identity operations")
requester_check = deploy_by_name["Check Hosted identity requester credentials"]
if requester_check.get("id") != "requester-credentials":
    raise SystemExit("dev-demo deploy requester credential check must publish a stable step output")
if requester_check.get("env") != {
    "REQUESTER_KUBECONFIG": "${{ secrets.TRUSTED_HOSTED_IDENTITY_REQUESTER_KUBECONFIG }}"
}:
    raise SystemExit("dev-demo deploy requester credential check reads the wrong secret")
for required in (
    'if [[ -z "$REQUESTER_KUBECONFIG" ]]',
    "available=false",
    "available=true",
    "skipping identity activation",
):
    if required not in requester_check["run"]:
        raise SystemExit(f"dev-demo deploy requester credential guard lacks {required}")
credential_requirement = deploy_by_name["Require Hosted identity requester credentials"]
if "steps.requester-credentials.outputs.available != 'true'" not in credential_requirement.get("if", ""):
    raise SystemExit("dev-demo deploy must fail when requester credentials are unavailable")
if "Missing Hosted identity requester credentials" not in credential_requirement.get("run", ""):
    raise SystemExit("dev-demo deploy requester credential failure lacks a specific diagnostic")
if deploy_names.index("Require Hosted identity requester credentials") != deploy_names.index(
    "Check Hosted identity requester credentials"
) + 1:
    raise SystemExit("dev-demo deploy must fail on missing requester credentials before runtime mutation")
expected_deploy_identity_guard = (
    "${{ steps.cluster-access.outputs.available == 'true' && "
    "steps.certificate-identity.outputs.mode == 'hosted-controller' && "
    "steps.requester-credentials.outputs.available == 'true' }}"
)
if deploy_by_name["Write hosted identity requester kubeconfig"].get("if") != expected_deploy_identity_guard:
    raise SystemExit("dev-demo deploy requester writer is not gated on credential availability")
identity_api = deploy_by_name["Discover HostedEnvironmentIdentity API"]
if identity_api.get("id") != "identity-api" or identity_api.get("if") != expected_deploy_identity_guard:
    raise SystemExit("dev-demo deploy API discovery is not gated on requester availability")
if identity_api.get("env") != {
    "KUBECONFIG": "${{ runner.temp }}/hosted-identity-requester.kubeconfig"
}:
    raise SystemExit("dev-demo deploy API discovery does not use the requester kubeconfig")
for required in (
    "--discover-api",
    "kubectl api-resources",
    "--api-group=platform.firemud.dev",
    "--namespaced=true",
    "--cached=false",
    "-o name",
    "hostedenvironmentidentities.platform.firemud.dev",
    "malformed resource output",
    "expected_resource_count <= 1",
    "served=false",
    "served=true",
):
    if required not in requester:
        raise SystemExit(f"shared HostedEnvironmentIdentity helper lacks {required}")
if identity_api["run"] != (
    'set -euo pipefail\n'
    'bash ./dev-tools/hosted/shared/request-hosted-identity.sh --discover-api \\\n'
    '  >> "$GITHUB_OUTPUT"\n'
):
    raise SystemExit("dev-demo deploy must use the shared API discovery helper")
api_requirement = deploy_by_name["Require HostedEnvironmentIdentity API"]
if "steps.identity-api.outputs.served != 'true'" not in api_requirement.get("if", ""):
    raise SystemExit("dev-demo deploy must fail when the HostedEnvironmentIdentity API is absent")
if "HostedEnvironmentIdentity API unavailable" not in api_requirement.get("run", ""):
    raise SystemExit("dev-demo deploy API failure lacks a specific diagnostic")
if deploy_names.index("Require HostedEnvironmentIdentity API") != deploy_names.index(
    "Discover HostedEnvironmentIdentity API"
) + 1:
    raise SystemExit("dev-demo deploy must fail on absent API before requesting identity activation")
readiness_run = deploy_by_name["Wait for exact dev-demo controller readiness"]["run"]
if (
    'dev-demo "${{ needs.dev-demo-plan.outputs.head_sha }}" \\\n'
    '  "${{ needs.dev-demo-plan.outputs.namespace }}" 900'
) not in readiness_run:
    raise SystemExit("dev-demo readiness wait does not use the derived runtime namespace")
manager_kubeconfig = deploy_by_name["Write trusted namespace-manager kubeconfig"]
if manager_kubeconfig.get("uses") != "./.github/actions/write-kubeconfig":
    raise SystemExit("dev-demo namespace manager must use the canonical kubeconfig action")
if manager_kubeconfig.get("with") != {
    "content": "${{ secrets.TRUSTED_HOSTED_PREVIEW_NAMESPACE_MANAGER_KUBECONFIG }}",
    "path": "${{ runner.temp }}/dev-demo-namespace-manager.kubeconfig",
    "export-to-github-env": "false",
}:
    raise SystemExit("dev-demo namespace manager action does not use the scoped manager secret")
runtime_kubeconfig = deploy_by_name["Write dev-demo runtime credentials"]
if runtime_kubeconfig.get("uses") != "./.github/actions/write-kubeconfig":
    raise SystemExit("dev-demo runtime deployer must use the canonical kubeconfig action")
if runtime_kubeconfig.get("with") != {
    "content": "${{ secrets.TRUSTED_HOSTED_PREVIEW_RUNTIME_KUBECONFIG }}",
    "path": "${{ runner.temp }}/dev-demo-runtime.kubeconfig",
    "export-to-github-env": "false",
}:
    raise SystemExit("dev-demo runtime deployer action does not use the scoped runtime secret")
standalone_certificate_writer = deploy_by_name["Write standalone certificate-writer credentials"]
if standalone_certificate_writer.get("with") != {
    "content": "${{ secrets.TRUSTED_HOSTED_STANDALONE_CERTIFICATE_KUBECONFIG }}",
    "path": "${{ runner.temp }}/dev-demo-standalone-certificate-writer.kubeconfig",
    "export-to-github-env": "false",
}:
    raise SystemExit("dev-demo standalone certificate writer does not use the scoped certificate secret")
requester_writer = deploy_by_name["Write hosted identity requester kubeconfig"]
if requester_writer.get("uses") != "./.github/actions/write-kubeconfig":
    raise SystemExit("dev-demo Active requester must use the canonical kubeconfig action")
if requester_writer.get("with") != {
    "content": "${{ secrets.TRUSTED_HOSTED_IDENTITY_REQUESTER_KUBECONFIG }}",
    "path": "${{ runner.temp }}/hosted-identity-requester.kubeconfig",
    "export-to-github-env": "false",
}:
    raise SystemExit("dev-demo Active requester action does not scope the protected content and path")
active_request = deploy_by_name["Apply fixed dev-demo Active request"]
if active_request.get("env") != {
    "KUBECONFIG": "${{ runner.temp }}/hosted-identity-requester.kubeconfig"
}:
    raise SystemExit("dev-demo Active request does not scope KUBECONFIG to its requester file")
if "Restore dev-demo runtime kubeconfig after Active request" in deploy_by_name:
    raise SystemExit("dev-demo Active requester must not require runtime credential restore")
if "Remove hosted identity requester kubeconfig" in deploy_by_name:
    raise SystemExit("dev-demo requester credential must not be removed before controller readiness")

expected_deploy_kubeconfigs = {
    "Verify cluster access": "${{ runner.temp }}/dev-demo-namespace-manager.kubeconfig",
    "Classify trusted V2 migration activation": "${{ runner.temp }}/dev-demo-namespace-manager.kubeconfig",
    "Ensure dev-demo namespace exists": "${{ runner.temp }}/dev-demo-namespace-manager.kubeconfig",
    "Record exact dev-demo runtime target": "${{ runner.temp }}/dev-demo-namespace-manager.kubeconfig",
    "Bind scoped runtime and certificate roles": "${{ runner.temp }}/dev-demo-namespace-manager.kubeconfig",
    "Discover HostedEnvironmentIdentity API": "${{ runner.temp }}/hosted-identity-requester.kubeconfig",
    "Apply fixed dev-demo Active request": "${{ runner.temp }}/hosted-identity-requester.kubeconfig",
    "Wait for all controller identity projections": "${{ runner.temp }}/dev-demo-runtime.kubeconfig",
    "Ensure GHCR pull secret exists": "${{ runner.temp }}/dev-demo-runtime.kubeconfig",
    "Prepare dev-demo shared gRPC TLS secret": "${{ runner.temp }}/dev-demo-runtime.kubeconfig",
    "Ensure dev-demo standalone gRPC certificates": "${{ runner.temp }}/dev-demo-standalone-certificate-writer.kubeconfig",
    "Ensure dev-demo gRPC TLS secret exists": "${{ runner.temp }}/dev-demo-runtime.kubeconfig",
    "Validate dev-demo chart render": "${{ runner.temp }}/dev-demo-runtime.kubeconfig",
    "Quiesce Account, Game Session, and Automation migration writers": "${{ runner.temp }}/dev-demo-runtime.kubeconfig",
    "Deploy dev-demo release": "${{ runner.temp }}/dev-demo-runtime.kubeconfig",
    "Record exact deployed dev-demo head": "${{ runner.temp }}/dev-demo-namespace-manager.kubeconfig",
    "Show deployed dev-demo services": "${{ runner.temp }}/dev-demo-runtime.kubeconfig",
    "Show dev-demo rollout diagnostics": "${{ runner.temp }}/dev-demo-runtime.kubeconfig",
    "Wait for dev-demo runtime rollouts": "${{ runner.temp }}/dev-demo-runtime.kubeconfig",
    "Wait for exact dev-demo controller readiness": "${{ runner.temp }}/hosted-identity-requester.kubeconfig",
    "Validate controller-projected dev-demo identity": "${{ runner.temp }}/dev-demo-runtime.kubeconfig",
    "Create dev-demo smoke account": "${{ runner.temp }}/dev-demo-runtime.kubeconfig",
}
quiesce = deploy_by_name["Quiesce Account, Game Session, and Automation migration writers"]
if quiesce.get("run") != 'bash ./dev-tools/deploy/quiesce-v2-schema-migrations.sh "$RUNTIME_NAMESPACE"':
    raise SystemExit("dev-demo must run the trusted V2 writer quiesce before Helm activation")
classified_deployment = (
    "${{ steps.cluster-access.outputs.available == 'true' && "
    "steps.v2-migration-mode.outcome == 'success'"
)
classifier_name = "Classify trusted V2 migration activation"
classifier = deploy_by_name[classifier_name]
if classifier.get("run", "").count("detect-hosted-v2-migration-activation.sh") != 1:
    raise SystemExit("dev-demo must derive migration activation from the trusted event range")
expected_classified_paths = {
    "Hold automatic dev-demo namespace reset":
        " && steps.v2-migration-mode.outputs.activation == 'false'",
    "Ensure dev-demo namespace exists": "",
    "Record exact dev-demo runtime target": "",
    "Bind scoped runtime and certificate roles": "",
    "Verify migration writer inventory access": " && steps.v2-migration-mode.outputs.activation == 'true'",
    "Retain dev-demo deployment intent":
        " && steps.prepare-namespace.outcome == 'success' && "
        "(steps.v2-migration-mode.outputs.activation == 'false' || "
        "steps.migration-writer-access.outcome == 'success')",
    quiesce["name"]: " && steps.v2-migration-mode.outputs.activation == 'true' && "
        "steps.retain-deployment-intent.outcome == 'success'",
    "Deploy dev-demo release":
        " && steps.retain-deployment-intent.outcome == 'success' && "
        "(steps.v2-migration-mode.outputs.activation == 'false' || "
        "steps.quiesce-writers.outcome == 'success')",
}
for step_name, condition in expected_classified_paths.items():
    if deploy_names.index(classifier_name) >= deploy_names.index(step_name):
        raise SystemExit(f"migration classification must precede {step_name}")
    if deploy_by_name[step_name].get("if") != classified_deployment + condition + " }}":
        raise SystemExit(f"{step_name} must require successful migration classification and its activation guard")
if not (
    deploy_names.index("Verify migration writer inventory access")
    < deploy_names.index("Retain dev-demo deployment intent") < deploy_names.index(quiesce["name"])
    < deploy_names.index("Deploy dev-demo release")
):
    raise SystemExit("dev-demo must retain its deployment intent and quiesce writers before Helm activation")
inventory_access = deploy_by_name["Verify migration writer inventory access"]
if (
    inventory_access.get("id") != "migration-writer-access"
    or inventory_access["env"].get("RUNTIME_NAMESPACE") != "${{ needs.dev-demo-plan.outputs.namespace }}"
    or inventory_access["env"].get("KUBECONFIG") != "${{ runner.temp }}/dev-demo-runtime.kubeconfig"
    or "auth can-i list replicasets.apps" not in inventory_access["run"]
):
    raise SystemExit("dev-demo must verify the actual writer inventory credentials before retaining intent")
retain_deployment = deploy_by_name["Retain dev-demo deployment intent"]
prepare_namespace = deploy_by_name["Ensure dev-demo namespace exists"]
if retain_deployment["env"]["KUBECONFIG"] != (
    "${{ runner.temp }}/dev-demo-namespace-manager.kubeconfig"
):
    raise SystemExit("retained deployment intent must use the scoped namespace manager")
if not (
    deploy_names.index("Hold automatic dev-demo namespace reset")
    < deploy_names.index(prepare_namespace["name"])
    < deploy_names.index("Bind scoped runtime and certificate roles")
    < deploy_names.index(retain_deployment["name"])
    and prepare_namespace.get("id") == "prepare-namespace"
    and retain_deployment["env"].get("NAMESPACE_UID") == "${{ steps.prepare-namespace.outputs.namespace_uid }}"
):
    raise SystemExit("dev-demo must fence the prepared namespace after authorization and before Helm")
for permission, expected_status in (("yes", 0), ("no", 1)):
    inventory_check = subprocess.run(
        ["bash", "-e", "-c", """
kubectl() {
  [[ "$*" == '--request-timeout=10s -n dev auth can-i list replicasets.apps' ]] || return 2
  echo "$INVENTORY_PERMISSION"
  [[ "$INVENTORY_PERMISSION" == yes ]]
}
""" + inventory_access["run"]],
        env={**os.environ, "RUNTIME_NAMESPACE": "dev", "INVENTORY_PERMISSION": permission},
        capture_output=True,
    )
    if inventory_check.returncode != expected_status:
        raise SystemExit("writer inventory access must preserve the authorization result")
for step_name, expected_kubeconfig in expected_deploy_kubeconfigs.items():
    actual_env = deploy_by_name[step_name].get("env", {})
    if actual_env.get("KUBECONFIG") != expected_kubeconfig:
        raise SystemExit(
            f"dev-demo {step_name} must use {expected_kubeconfig} explicitly"
        )

dev_demo_cleanup = deploy_by_name["Remove dev-demo kubeconfigs"]
expected_dev_demo_cleanup = (
    'rm -f -- \\\n'
    '  "$RUNNER_TEMP/dev-demo-namespace-manager.kubeconfig" \\\n'
    '  "$RUNNER_TEMP/dev-demo-runtime.kubeconfig" \\\n'
    '  "$RUNNER_TEMP/dev-demo-standalone-certificate-writer.kubeconfig" \\\n'
    '  "$RUNNER_TEMP/hosted-identity-requester.kubeconfig"\n'
)
if dev_demo_cleanup.get("run") != expected_dev_demo_cleanup:
    raise SystemExit(
        "dev-demo runtime kubeconfig cleanup must preserve literal shell newlines"
    )
if dev_demo_cleanup.get("if") != "${{ always() }}":
    raise SystemExit("dev-demo kubeconfig cleanup must always run")

hosted_deploy_steps = hosted_identity_workflow["jobs"]["deploy-runtime"]["steps"]
hosted_deploy_cleanup = next(
    step
    for step in hosted_deploy_steps
    if step.get("name") == "Remove runtime kubeconfig"
)
expected_hosted_deploy_cleanup = (
    'rm -f -- \\\n'
    '  "$RUNNER_TEMP/preview-namespace-manager.kubeconfig" \\\n'
    '  "$RUNNER_TEMP/preview-runtime.kubeconfig" \\\n'
    '  "$RUNNER_TEMP/standalone-certificate-writer.kubeconfig"\n'
)
if hosted_deploy_cleanup.get("run") != expected_hosted_deploy_cleanup:
    raise SystemExit(
        "hosted preview runtime kubeconfig cleanup must preserve literal shell newlines"
    )
hosted_deploy_requester_cleanup = next(
    step
    for step in hosted_deploy_steps
    if step.get("name") == "Remove requester kubeconfig"
)
if hosted_deploy_requester_cleanup.get("if") != "${{ always() }}":
    raise SystemExit("hosted preview requester kubeconfig cleanup must always run")
if hosted_deploy_requester_cleanup.get("run") != (
    'rm -f -- "$RUNNER_TEMP/hosted-identity-requester.kubeconfig"'
):
    raise SystemExit("hosted preview requester cleanup targets the wrong file")
standalone_condition = deploy_by_name["Ensure dev-demo gRPC TLS secret exists"].get("if", "")
if "steps.certificate-identity.outputs.mode == 'standalone'" not in standalone_condition:
    raise SystemExit("standalone gRPC setup is not isolated from controller identity")
if "request-hosted-identity.sh dev-demo Active" not in deploy_by_name[
    "Apply fixed dev-demo Active request"
]["run"]:
    raise SystemExit("dev-demo activation is not the fixed-shape shared request")
runtime_rollout_call = (
    'bash ./dev-tools/hosted/shared/wait-for-hosted-runtime-rollouts.sh'
)
runtime_rollout_run = deploy_by_name["Wait for dev-demo runtime rollouts"]["run"]
if runtime_rollout_run.count(runtime_rollout_call) != 1:
    raise SystemExit("dev-demo rollout wait must use the shared runtime inventory helper")
if '"$RUNTIME_NAMESPACE" 120' not in runtime_rollout_run:
    raise SystemExit("dev-demo rollout wait must preserve its namespace and timeout")
if "for deployment in" in runtime_rollout_run or "rollout status" in runtime_rollout_run:
    raise SystemExit("dev-demo rollout wait must not duplicate the shared inventory")
if "firemud.dev/requested-dev-demo-head-sha=${head_sha}" not in annotator:
    raise SystemExit("pre-Helm namespace preparation lacks requested-head evidence")
if "firemud.dev/last-dev-demo-head-sha=${head_sha}" in annotator:
    raise SystemExit("pre-Helm namespace preparation falsely records deployed-head evidence")
clean_reset = deploy_by_name["Hold automatic dev-demo namespace reset"]
if any(key in clean_reset for key in ("continue-on-error", "env", "uses")):
    raise SystemExit("automatic dev-demo reset hold must fail and needs no mutation credentials")
with tempfile.TemporaryDirectory() as directory:
    environment_file = Path(directory) / "environment"
    held = subprocess.run(
        ["bash", "-e", "-c", clean_reset["run"]],
        env={**os.environ, "GITHUB_ENV": str(environment_file), "PATH": ""},
        capture_output=True, text=True, executable="/bin/bash",
    )
    if (
        held.returncode != 1
        or environment_file.read_text(encoding="utf-8") != "DEV_DEMO_STAGE=reset-safety\n"
        or "durable external-action receipt custody and writer fencing" not in held.stderr
        or "command not found" in held.stderr
    ):
        raise SystemExit("automatic dev-demo reset must stop without mutating the namespace")
deployed_head_step = deploy_by_name["Record exact deployed dev-demo head"]
deployed_head_env = deployed_head_step.get("env", {})
for variable, output in {
    "RETAINED_ACTIVATION": "activation",
    "DEPLOYED_BASE_SHA": "deployed_base_sha",
}.items():
    if deployed_head_env.get(variable) != "${{ steps.v2-migration-mode.outputs." + output + " }}":
        raise SystemExit(f"deployed-head recording must receive the classifier's {output} output as {variable}")
if deployed_head_env.get("NAMESPACE_UID") != "${{ steps.prepare-namespace.outputs.namespace_uid }}":
    raise SystemExit("deployed-head recording must use the same prepared namespace UID as the hold")
if "steps.deploy-release.outcome == 'success'" not in deployed_head_step.get("if", ""):
    raise SystemExit("deployed-head evidence is not gated on successful Helm completion")
if "firemud.dev/last-dev-demo-head-sha=${HEAD_SHA}" not in deployed_head_step["run"]:
    raise SystemExit("successful Helm completion does not record exact deployed-head evidence")
with tempfile.TemporaryDirectory() as directory:
    fixture = Path(directory)
    calls = fixture / "annotation-calls"
    snapshot = fixture / "namespace.json"
    base_sha = "b" * 40
    target_sha = "a" * 40
    pending_key = "firemud.dev/pending-dev-demo-deployment"
    pending_value = f"123:2:{base_sha}:{target_sha}"
    metadata = {
        "name": "dev", "uid": "namespace-uid", "resourceVersion": "7",
        "labels": {"firemud.dev/dev-demo": "true", "firemud.dev/environment-class": "dev-demo-cluster"},
        "annotations": {
            "firemud.dev/last-dev-demo-head-sha": base_sha,
            "firemud.dev/requested-dev-demo-head-sha": target_sha,
        },
    }
    fake_kubectl = """
kubectl() {
  case "$*" in
    '--request-timeout=10s get namespace dev -o json') cat "$NAMESPACE_SNAPSHOT" ;;
    '--request-timeout=10s create -f - -o json')
      cat > "$NAMESPACE_CREATE"
      [[ "$CREATE_ALLOWED" == true ]] || return 1
      cat "$NAMESPACE_CREATED_SNAPSHOT"
      ;;
    *'annotate namespace dev'*)
      printf '%s\\n' "$#" "$@" >> "$ANNOTATION_CALLS"
      [[ "${5:-}" == --resource-version=* && "$ANNOTATION_ALLOWED" == true ]]
      ;;
    *) return 2 ;;
  esac
}
"""

    def run_namespace_step(
        step, annotations, allowed=True, namespace_uid="namespace-uid", retained=True,
        prepared_uid="namespace-uid", creating=True, created_uid=None,
    ):
        calls.write_text("", encoding="utf-8")
        creation = fixture / "create"
        output = fixture / "out"
        creation.write_text("", encoding="utf-8")
        output.write_text("", encoding="utf-8")
        snapshot.write_text(json.dumps({
            "kind": "Namespace",
            "metadata": {
                **metadata, "uid": namespace_uid, "annotations": {**metadata["annotations"], **annotations},
            }
        }), encoding="utf-8")
        created_snapshot = fixture / "created-snapshot.json"
        created_snapshot.write_text(json.dumps({
            "kind": "Namespace",
            "metadata": {**metadata, "uid": created_uid if created_uid is not None else namespace_uid},
        }), encoding="utf-8")
        result = subprocess.run(
            ["bash", "-e", "-c", fake_kubectl + step["run"]],
            env={
                **os.environ, "GITHUB_ENV": str(fixture / "env"), "GITHUB_OUTPUT": str(output),
                "GITHUB_RUN_ID": "123",
                "GITHUB_RUN_ATTEMPT": "2", "RUNTIME_NAMESPACE": "dev", "NAMESPACE_UID": prepared_uid,
                "PREVIOUS_NAMESPACE_UID": "namespace-uid", "NAMESPACE_CREATE": str(creation),
                "CREATE_ALLOWED": str(creating).lower(),
                "NAMESPACE_CREATED_SNAPSHOT": str(created_snapshot),
                "RETAINED_ACTIVATION": str(retained).lower(), "DEPLOYED_BASE_SHA": base_sha, "HEAD_SHA": target_sha,
                "ANNOTATION_CALLS": str(calls), "NAMESPACE_SNAPSHOT": str(snapshot),
                "ANNOTATION_ALLOWED": str(allowed).lower(),
            },
            capture_output=True,
        )
        arguments = iter(calls.read_text(encoding="utf-8").splitlines())
        mutations = [[next(arguments) for _ in range(int(count))] for count in arguments]
        return result.returncode, mutations

    fresh_uid = "fresh-namespace-uid"
    if run_namespace_step(
        prepare_namespace, {}, retained=False, namespace_uid="later-get-uid", created_uid=fresh_uid,
    ) != (0, []):
        raise SystemExit("a clean deploy must bind the UID returned by Namespace creation")
    if (fixture / "out").read_text(encoding="utf-8") != f"namespace_uid={fresh_uid}\n":
        raise SystemExit("the clean-deploy UID must come from the Namespace creation response")
    created = json.loads((fixture / "create").read_text(encoding="utf-8"))
    if created != {
        "apiVersion": "v1", "kind": "Namespace",
        "metadata": {"name": "dev", "labels": metadata["labels"]},
    }:
        raise SystemExit("the clean path must create the exact owned dev namespace")
    for scenario in (
        {"retained": False, "namespace_uid": fresh_uid, "creating": False},
        {"retained": False, "namespace_uid": "namespace-uid"},
        {"retained": True, "namespace_uid": fresh_uid},
    ):
        status, mutations = run_namespace_step(prepare_namespace, {}, **scenario)
        if status == 0 or mutations or (fixture / "out").read_text(encoding="utf-8"):
            raise SystemExit("unconfirmed creation or a replacement retained namespace cannot authorize deploy")

    annotation_prefix = ["--request-timeout=10s", "annotate", "namespace", "dev", "--resource-version=7"]
    retained_call = [*annotation_prefix, f"{pending_key}={pending_value}"]
    if run_namespace_step(retain_deployment, {}) != (0, [retained_call]):
        raise SystemExit("migration deployment intent must bind the exact namespace version and attempt before Helm")
    for annotations, uid in (
        ({pending_key: pending_value}, "namespace-uid"),
        ({"firemud.dev/pending-dev-demo-bootstrap": "123:1"}, "namespace-uid"),
        ({}, "different-uid"),
    ):
        status, mutations = run_namespace_step(retain_deployment, annotations, namespace_uid=uid)
        if status == 0 or mutations:
            raise SystemExit("migration deployment intent must preserve an existing hold and refuse namespace replacement")

    bootstrap_annotation = f"firemud.dev/pending-dev-demo-bootstrap={pending_value}:dev-demo-smoke-bootstrap-123-2"
    record_call = [
        *annotation_prefix, f"firemud.dev/last-dev-demo-head-sha={target_sha}", bootstrap_annotation,
        f"{pending_key}-", "--overwrite",
    ]
    def require_record_outputs(uid):
        expected = f"bootstrap_hold={bootstrap_annotation.split('=', 1)[1]}\nnamespace_uid={uid}\n"
        if (fixture / "out").read_text(encoding="utf-8") != expected:
            raise SystemExit("recording the target must publish its exact hold and Namespace UID")

    if run_namespace_step(deployed_head_step, {pending_key: pending_value}) != (0, [record_call]):
        raise SystemExit("recording the retained target must settle the exact hold in the same version-fenced request")
    require_record_outputs("namespace-uid")
    status, mutations = run_namespace_step(deployed_head_step, {pending_key: pending_value}, allowed=False)
    if status == 0 or mutations != [record_call]:
        raise SystemExit("ambiguous retained-head recording must fail without an unfenced follow-up write")
    for annotations in ({}, {pending_key: "other-attempt"}, {
        pending_key: pending_value, "firemud.dev/pending-dev-demo-bootstrap": "competing-attempt",
    }):
        status, mutations = run_namespace_step(deployed_head_step, annotations)
        if status == 0 or mutations:
            raise SystemExit("retained-head recording must require this attempt's exact deployment intent")
    clean_snapshot = {"firemud.dev/last-dev-demo-head-sha": None}
    clean = {"retained": False, "namespace_uid": fresh_uid, "prepared_uid": fresh_uid}
    if run_namespace_step(retain_deployment, clean_snapshot, **clean) != (0, [retained_call]):
        raise SystemExit("a clean deployment must retain its own intent before Helm")
    clean_held = {**clean_snapshot, pending_key: pending_value}
    if run_namespace_step(deployed_head_step, clean_held, **clean) != (0, [record_call]):
        raise SystemExit("recording the clean target must transfer the exact hold in the same update")
    require_record_outputs(fresh_uid)
    for step, annotations, observed_uid in (
        (retain_deployment, clean_snapshot, "replacement"),
        (retain_deployment, clean_held, fresh_uid),
        (deployed_head_step, clean_held, "replacement"),
        (deployed_head_step, clean_snapshot, fresh_uid),
        (deployed_head_step, {**clean_held, pending_key: "other-attempt"}, fresh_uid),
    ):
        status, mutations = run_namespace_step(
            step, annotations, retained=False, namespace_uid=observed_uid, prepared_uid=fresh_uid,
        )
        if status == 0 or mutations:
            raise SystemExit("clean-deploy hold transitions must refuse replacement or competing custody")
bootstrap_step = deploy_by_name["Create dev-demo smoke account"]
intent_step = deploy_by_name["Capture dev-demo bootstrap intent"]
retain_intent = deploy_by_name["Retain dev-demo bootstrap intent before sending"]
retain_result = deploy_by_name["Retain successful dev-demo bootstrap result"]
preserve_result = deploy_by_name["Preserve validated dev-demo receipt in its namespace hold on upload failure"]
cleanup_pod = deploy_by_name["Clean completed dev-demo bootstrap Pod after retained result"]
clear_bootstrap_hold = deploy_by_name["Clear dev-demo bootstrap hold after retained result"]
cleanup_evidence = deploy_by_name["Clean local dev-demo bootstrap evidence"]
if not (
    deploy_steps.index(deployed_head_step) < deploy_steps.index(intent_step)
    < deploy_steps.index(retain_intent) < deploy_steps.index(bootstrap_step)
    < deploy_steps.index(retain_result) < deploy_steps.index(preserve_result)
    < deploy_steps.index(cleanup_pod) < deploy_steps.index(clear_bootstrap_hold)
    < deploy_steps.index(cleanup_evidence)
):
    raise SystemExit("dev-demo bootstrap custody ordering is incorrect")
if intent_step["if"] != "${{ success() && steps.record-deployed-head.outcome == 'success' }}":
    raise SystemExit("dev-demo bootstrap intent must follow successful deployment recording")
if intent_step["env"].get("NAMESPACE_KUBECONFIG") != "${{ runner.temp }}/dev-demo-namespace-manager.kubeconfig":
    raise SystemExit("dev-demo bootstrap intent must use the namespace-manager kubeconfig")
if (intent_step["env"].get("BOOTSTRAP_HOLD") != "${{ steps.record-deployed-head.outputs.bootstrap_hold }}"
        or intent_step["env"].get("EXPECTED_NAMESPACE_UID") != "${{ steps.record-deployed-head.outputs.namespace_uid }}"
        or '["firemud.dev/pending-dev-demo-bootstrap"] == $hold' not in intent_step["run"]
        or 'kubectl annotate' in intent_step["run"]):
    raise SystemExit("dev-demo bootstrap intent must verify the same hold and namespace recorded with the target")
if bootstrap_step["if"] != "${{ success() && steps.retain-bootstrap-intent.outcome == 'success' }}":
    raise SystemExit("dev-demo bootstrap must wait for durable intent retention")
if bootstrap_step["env"]["BOOTSTRAP_REQUEST_ID"] != "${{ steps.bootstrap-intent.outputs.request_id }}":
    raise SystemExit("dev-demo bootstrap request must consume the captured attempt identity")
if bootstrap_step["env"].get("BOOTSTRAP_HOLD") != "${{ steps.bootstrap-intent.outputs.bootstrap_hold }}":
    raise SystemExit("dev-demo bootstrap must consume the exact durable namespace hold")
if bootstrap_step["env"].get("NAMESPACE_KUBECONFIG") != "${{ runner.temp }}/dev-demo-namespace-manager.kubeconfig":
    raise SystemExit("dev-demo bootstrap must use the namespace manager for hold custody")
if clear_bootstrap_hold["if"] != "${{ success() && steps.retain-bootstrap-result.outcome == 'success' }}":
    raise SystemExit("dev-demo bootstrap hold must clear only after durable result retention")
if clear_bootstrap_hold["env"].get("NAMESPACE_KUBECONFIG") != "${{ runner.temp }}/dev-demo-namespace-manager.kubeconfig":
    raise SystemExit("dev-demo bootstrap hold clear must use the namespace manager")
if clear_bootstrap_hold["env"].get("BOOTSTRAP_HOLD") != "${{ steps.bootstrap-intent.outputs.bootstrap_hold }}":
    raise SystemExit("dev-demo bootstrap hold clear must use the exact durable hold")
if "firemud.dev/pending-dev-demo-bootstrap-" not in clear_bootstrap_hold["run"]:
    raise SystemExit("dev-demo bootstrap hold must clear in the post-retention step")
if "firemud.dev/pending-dev-demo-bootstrap-" in bootstrap_step["run"]:
    raise SystemExit("dev-demo bootstrap must not clear its hold before result retention")
if retain_result["if"] != "${{ always() && steps.bootstrap-smoke.outputs.result_ready == 'true' }}":
    raise SystemExit("validated bootstrap evidence must upload even when cleanup fails")
if preserve_result["if"] != "${{ always() && steps.bootstrap-smoke.outputs.result_ready == 'true' && steps.retain-bootstrap-result.outcome != 'success' }}":
    raise SystemExit("a failed result upload must attempt namespace-held receipt preservation")
if preserve_result["env"]["KUBECONFIG"] != "${{ runner.temp }}/dev-demo-namespace-manager.kubeconfig":
    raise SystemExit("the exact namespace manager must own receipt preservation")
if not all(fragment in preserve_result["run"] for fragment in (
    "pending-dev-demo-bootstrap-result",
    "pending-dev-demo-bootstrap",
    "last-dev-demo-head-sha",
    "--resource-version=",
    '"$BOOTSTRAP_EVIDENCE_DIR/result.json"',
    '"${#receipt}" -le 8192',
)):
    raise SystemExit("namespace-held receipt must be bounded and fenced to the exact held deployment")
if cleanup_evidence["if"] != (
    "${{ always() && steps.bootstrap-intent.outcome == 'success' && "
    "(steps.retain-bootstrap-result.outcome == 'success' || "
    "steps.preserve-bootstrap-result.outcome == 'success') }}"
):
    raise SystemExit("local verified receipt cleanup must follow one successful retention path")
if not (
    bootstrap_step["run"].index("write-bootstrap-result.py")
    < bootstrap_step["run"].index('echo "result_ready=true"')
    and "trap cleanup_bootstrap_resources EXIT" in bootstrap_step["run"]
    and "if ! cleanup_bootstrap_script; then\n    status=1" in bootstrap_step["run"]
    and "cleanup_bootstrap_secret" in bootstrap_step["run"]
    and "delete pod" not in bootstrap_step["run"]
    and "--ignore-not-found --wait=true --timeout=15s" in bootstrap_step["run"]
    and 'echo "bootstrap_pod_uid=$pod_uid"' in bootstrap_step["run"]
):
    raise SystemExit("dev-demo must capture the verified result and fail closed on resource cleanup")
if cleanup_pod["if"] != (
    "${{ always() && steps.bootstrap-smoke.outputs.result_ready == 'true' && "
    "(steps.retain-bootstrap-result.outcome == 'success' || steps.preserve-bootstrap-result.outcome == 'success') }}"
):
    raise SystemExit("the exact completed bootstrap Pod must be retained until its result is durable")

if "dev-demo-smoke-bootstrap-${GITHUB_RUN_ID}-${GITHUB_RUN_ATTEMPT}" not in intent_step["run"]:
    raise SystemExit("dev-demo bootstrap intent must use a stable native run/attempt identity")
for key in ("workflowSha", "headSha", "deployedBaseSha", "namespaceUid", "helmRevision",
            "renderedManifestSha256", "renderedValuesSha256", "controlPlaneRequestId"):
    if key not in intent_step["run"]:
        raise SystemExit(f"dev-demo bootstrap intent omitted {key}")
for prefix, filename, step in (("intent", "intent.json", retain_intent), ("result", "result.json", retain_result)):
    artifact = step["with"]
    if artifact != {
        "name": "dev-demo-bootstrap-" + prefix + "-${{ github.run_id }}-${{ github.run_attempt }}",
        "path": "${{ steps.bootstrap-intent.outputs.evidence_dir }}/" + filename,
        "if-no-files-found": "error",
    }:
        raise SystemExit("dev-demo must retain only the immutable attempt-qualified evidence file")
if any(keyword in intent_step["run"] for keyword in ("DEMO_SMOKE_PASSWORD", "DEMO_SMOKE_EMAIL", "DEMO_SMOKE_USERNAME")):
    raise SystemExit("dev-demo bootstrap intent must not consume smoke credentials")
if (
    '--from-literal=request-id="${BOOTSTRAP_REQUEST_ID}"' not in bootstrap_step["run"]
    or '"controlPlaneRequestId": control_plane_request_id' not in bootstrap_step["run"]
    or "write-bootstrap-result.py" not in bootstrap_step["run"]
):
    raise SystemExit("dev-demo bootstrap must carry the recorded identity into the request and receipt")
bootstrap_python = bootstrap_step["run"].split("<<'PY'\n", 1)[1].split("\nPY\n", 1)[0]
compile(bootstrap_python, "dev-demo-bootstrap.py", "exec")
if 'account_file.write(str(account_id))' not in bootstrap_python:
    raise SystemExit("dev-demo Account UUID file must contain the canonical UUID without a line ending")
session_sources = repository_root / (
    "services/game-session-service/src/main/java/net/firedevops/firemud/gamesession"
)
session_dto = (session_sources / "dto/StartSessionRequest.java").read_text(encoding="utf-8")
session_controller = (session_sources / "controller/GameInstanceController.java").read_text(encoding="utf-8")
if (
    '@RequestMapping("/sessions")' not in session_controller
    or "@Valid @RequestBody StartSessionRequest request" not in session_controller
    or "@NotNull @Positive Long ownerAccountId" not in session_dto
):
    raise SystemExit("the Game Session owner ID contract changed; qualify the exact workflow request again")
session_function = "def bootstrap_session(" + bootstrap_python.split(
    "def bootstrap_session(", 1
)[1].split("\ndef ensure_demo_account(", 1)[0]
for response_status in (200, 400, 503):
    sends = []

    def post_session(url, payload):
        sends.append((url, payload))
        return response_status, "response"

    context = {
        "post_json": post_session,
        "tenant_id": 1,
        "game_template_id": 2,
        "control_plane_request_id": "original-attempt",
    }
    exec(session_function, context)
    try:
        result = context["bootstrap_session"](3)
    except SystemExit as failure:
        if response_status == 200 or not str(failure).endswith(f"status {response_status}"):
            raise SystemExit("dev-demo bootstrap must report the unsuccessful session status")
    else:
        if response_status != 200 or result != (200, "response"):
            raise SystemExit("dev-demo bootstrap must return only a successful session response")
    if sends != [("http://game-session-service:8080/sessions", {
        "tenantId": 1,
        "gameTemplateId": 2,
        "controlPlaneRequestId": "original-attempt",
        "ownerAccountId": 3,
    })]:
        raise SystemExit("dev-demo bootstrap must send the original session request exactly once")
for unproved_owner in ("12345678-1234-1234-1234-123456789abc", 0, True, 1 << 63):
    sends.clear()
    try:
        context["bootstrap_session"](unproved_owner)
    except SystemExit as failure:
        if "Account-owned numeric Game Session owner ID" not in str(failure) or sends:
            raise SystemExit("unproved owner identity must be refused before sending") from failure
    else:
        raise SystemExit("dev-demo must not treat an Account UUID as a numeric Game Session owner")
with tempfile.TemporaryDirectory() as directory:
    evidence = Path(directory)
    account_uuid = "12345678-1234-1234-1234-123456789abc"
    request_id = "dev-demo-smoke-bootstrap-123-2"
    intent = {
        "schema": "dev-demo-bootstrap-intent/v1",
        "repository": "benhook1013/FireMUD",
        "runId": "123", "attempt": "2", "workflowSha": "b" * 40,
        "headSha": "a" * 40, "deployedBaseSha": "c" * 40,
        "namespace": "dev", "namespaceUid": "namespace-uid", "release": "dev",
        "helmRevision": "7", "certificateProfile": "standalone", "imageTag": "image",
        "renderedManifestSha256": "d" * 64, "renderedValuesSha256": "e" * 64,
        "controlPlaneRequestId": request_id,
        "tenantId": 1,
        "gameTemplateId": 1,
    }
    session = {"id": 9007199254740993, "ownerAccountId": 5, "tenantId": 1, "gameTemplateId": 1}
    result = {"accountUuid": account_uuid, "controlPlaneRequestId": request_id, "gameSession": session}
    (evidence / "intent.json").write_text(json.dumps(intent), encoding="utf-8")
    account_file = evidence / "account-id"
    account_file.write_text(account_uuid, encoding="utf-8")
    log = evidence / "bootstrap.log"
    receipt = evidence / "result.json"
    marker = "DEV_DEMO_BOOTSTRAP_RESULT="
    command = ["python3", str(repository_root / "dev-tools/hosted/dev-demo/write-bootstrap-result.py"),
               str(evidence), str(account_file), str(log)]
    for contents in (
        "session response missing",
        marker + json.dumps({**result, "controlPlaneRequestId": "different-attempt"}),
        marker + json.dumps({**result, "accountUuid": "different-account"}),
        marker + json.dumps({**result, "gameSession": {**session, "gameTemplateId": 2}}),
        "\n".join([marker + json.dumps(result)] * 2),
        marker + json.dumps(result).replace('"ownerAccountId": 5', '"ownerAccountId": 4, "ownerAccountId": 5'),
    ):
        log.write_text(contents, encoding="utf-8")
        if subprocess.run(command, capture_output=True).returncode == 0 or receipt.exists():
            raise SystemExit("dev-demo retained a missing, foreign, or ambiguous success result")
    log.write_text("synthetic-password\n" + marker + json.dumps({
        **result, "token": "synthetic-token", "gameSession": {**session, "token": "nested-token"}
    }), encoding="utf-8")
    subprocess.run(command, check=True, capture_output=True)
    expected = {
        "schema": "dev-demo-bootstrap-result/v1", "intent": intent,
        "accountUuid": account_uuid, "gameSession": session,
    }
    if json.loads(receipt.read_text(encoding="utf-8")) != expected:
        raise SystemExit("dev-demo result lost exact IDs or copied unapproved response material")
    verify_command = [
        "python3", str(repository_root / "dev-tools/hosted/dev-demo/write-bootstrap-result.py"),
        "verify", str(evidence / "intent.json"), str(receipt),
        "--run-id", "123", "--attempt", "2", "--target-sha", "a" * 40,
        "--namespace-uid", "namespace-uid", "--helm-revision", "7",
        "--account-uuid", account_uuid, "--game-session-id", str(session["id"]),
    ]
    verified = subprocess.run(verify_command, capture_output=True, text=True)
    if verified.returncode != 0 or verified.stdout != "bootstrap receipt verified\n":
        raise SystemExit("dev-demo offline receipt verification must accept the exact synthetic receipt")
    for path in (evidence / "intent.json", receipt):
        original = path.read_text(encoding="utf-8")
        duplicate_revision = original.replace('"helmRevision": "7"', '"helmRevision": "6", "helmRevision": "7"')
        if duplicate_revision == original:
            raise SystemExit("dev-demo duplicate field fixture did not inject its duplicate")
        path.write_text(duplicate_revision, encoding="utf-8")
        if subprocess.run(verify_command, capture_output=True).returncode == 0:
            raise SystemExit("dev-demo receipt verification accepted duplicate revision fields")
        path.write_text(original, encoding="utf-8")
    hold = f"123:2:{intent['deployedBaseSha']}:{intent['headSha']}:{request_id}"
    snapshot = evidence / "namespace.json"
    snapshot.write_text(json.dumps({
        "kind": "Namespace",
        "metadata": {
            "name": "dev", "uid": intent["namespaceUid"], "resourceVersion": "17",
            "annotations": {
                "firemud.dev/last-dev-demo-head-sha": intent["headSha"],
                "firemud.dev/pending-dev-demo-bootstrap": hold,
            },
        },
    }), encoding="utf-8")
    pod_snapshot = {
        "kind": "Pod", "metadata": {
            "name": "dev-demo-bootstrap", "namespace": "dev", "uid": "pod-uid", "resourceVersion": "11",
            "annotations": {"firemud.dev/bootstrap-request-id": request_id},
        }, "status": {"phase": "Succeeded"},
    }
    pod_file = evidence / "pod.json"
    pod_file.write_text(json.dumps(pod_snapshot), encoding="utf-8")
    fixture_bootstrap = r"""
kubectl() {
  case "$*" in
    '-n dev --request-timeout=10s get pod dev-demo-bootstrap --ignore-not-found -o name')
      if [[ "$SCENARIO" == retained-pod ]]; then printf '%s\n' 'pod/dev-demo-bootstrap'; fi ;;
    '-n dev port-forward --address 127.0.0.1 service/spring-cloud-gateway :80')
      printf '%s\n' 'Forwarding from 127.0.0.1:31234 -> 80'
      exec sleep 10 ;;
    '--request-timeout=10s get namespace dev -o json') cat "$NAMESPACE_SNAPSHOT" ;;
    '-n dev create configmap dev-demo-bootstrap-script '*)
      printf '%s\n' 'kind: ConfigMap' ;;
    'apply -f -') cat >/dev/null ;;
    '-n dev --request-timeout=10s delete secret dev-demo-bootstrap-env --ignore-not-found')
      printf '%s\n' 'secret-delete' >>"$CALLS" ;;
    '-n dev --request-timeout=10s get secret dev-demo-bootstrap-env --ignore-not-found -o name')
      printf '%s\n' 'secret-absent' >>"$CALLS" ;;
    '-n dev create secret generic dev-demo-bootstrap-env '*)
      printf '%s\n' 'secret-create' >>"$CALLS" ;;
    '-n dev --request-timeout=20s create -f - -o json')
      input="$(cat)"
      [[ "$input" == *"firemud.dev/bootstrap-request-id: \"$BOOTSTRAP_REQUEST_ID\""* ]] || return 2
      printf '%s\n' 'pod-create' >>"$CALLS"
      cat "$POD_SNAPSHOT" ;;
    '-n dev wait --for=jsonpath={.status.phase}=Succeeded pod/dev-demo-bootstrap --timeout=120s')
      printf '%s\n' 'pod-succeeded' >>"$CALLS" ;;
    '-n dev --request-timeout=10s get pod dev-demo-bootstrap -o json')
      cat "$POD_SNAPSHOT" ;;
    '-n dev --request-timeout=10s logs dev-demo-bootstrap')
      printf '%s\n' 'log-read' >>"$CALLS"
      [[ "$SCENARIO" == retry-log && "$(grep -c '^log-read$' "$CALLS")" == 2 ]] || return 1
      cat "$LOG_PAYLOAD" ;;
    '-n dev --request-timeout=20s delete configmap/dev-demo-bootstrap-script --ignore-not-found --wait=true --timeout=15s')
      printf '%s\n' 'configmap-delete' >>"$CALLS" ;;
    *' delete '*)
      printf '%s\n' 'unexpected-delete' >>"$CALLS"
      return 2 ;;
    *) printf 'Unexpected fixture kubectl call: %s\n' "$*" >&2; return 2 ;;
  esac
}
python3() {
  if [[ "${BOOTSTRAP_MODE:-}" == account ]]; then
    printf '%s' "$SYNTHETIC_ACCOUNT_ID" > "$BOOTSTRAP_ACCOUNT_ID_FILE"
    printf '%s\n' 'account-bootstrap' >>"$CALLS"
  else
    command python3 "$@"
  fi
}
"""
    for scenario, retries in (("retry-log", 2), ("lost-logs", 3), ("retained-pod", 0)):
        fixture = evidence / scenario
        fixture.mkdir()
        (fixture / "intent.json").write_text(json.dumps(intent), encoding="utf-8")
        calls, output = fixture / "calls", fixture / "output"
        calls.touch()
        output.touch()
        run = bootstrap_step["run"].replace("/tmp/dev-demo-", str(fixture / "dev-demo-"))
        executed = subprocess.run(["bash", "-c", fixture_bootstrap + run], cwd=repository_root, env={
            **os.environ, "SCENARIO": scenario, "CALLS": str(calls), "GITHUB_OUTPUT": str(output),
            "GITHUB_ENV": str(fixture / "env"), "GITHUB_RUN_ID": intent["runId"],
            "GITHUB_RUN_ATTEMPT": intent["attempt"], "PREVIEW_NAMESPACE": "dev",
            "BOOTSTRAP_HEAD": intent["headSha"], "BOOTSTRAP_HOLD": hold,
            "BOOTSTRAP_NAMESPACE_UID": intent["namespaceUid"], "BOOTSTRAP_REQUEST_ID": request_id,
            "BOOTSTRAP_EVIDENCE_DIR": str(fixture), "NAMESPACE_KUBECONFIG": "synthetic-namespace-access",
            "KUBECONFIG": "synthetic-runtime-access", "TMPDIR": str(fixture),
            "NAMESPACE_SNAPSHOT": str(snapshot), "POD_SNAPSHOT": str(pod_file),
            "SYNTHETIC_ACCOUNT_ID": account_uuid, "LOG_PAYLOAD": str(log),
            "DEMO_SMOKE_EMAIL": "synthetic@example.test", "DEMO_SMOKE_USERNAME": "synthetic",
            "DEMO_SMOKE_PASSWORD": "synthetic",
        }, capture_output=True, timeout=15)
        observed = calls.read_text(encoding="utf-8").splitlines()
        published = output.read_text(encoding="utf-8")
        local_result = fixture / "result.json"
        if scenario == "retry-log":
            if (executed.returncode != 0 or not local_result.exists()
                    or json.loads(local_result.read_text(encoding="utf-8")) != expected
                    or published != "bootstrap_pod_uid=pod-uid\nresult_ready=true\n"):
                raise SystemExit(f"transient log failure did not recover the original result: {observed}: {executed.stderr}")
        elif executed.returncode == 0 or published or local_result.exists():
            raise SystemExit(f"unproved bootstrap produced a result: {scenario}: {observed}")
        if scenario == "retained-pod":
            if observed:
                raise SystemExit(f"pre-existing Pod allowed a replacement bootstrap: {observed}")
        elif (
            observed.count("account-bootstrap") != 1
            or observed.count("pod-create") != 1
            or observed.count("log-read") != retries
            or "unexpected-delete" in observed
            or observed[-3:] != ["configmap-delete", "secret-delete", "secret-absent"]
            or any(path.is_dir() for path in fixture.iterdir())
            or (fixture / "dev-demo-account-id").exists()
        ):
            raise SystemExit(f"bootstrap retry or separated cleanup failed: {scenario}: {observed}: {executed.stderr}")
    delete_request = evidence / "pod-delete-options.json"
    cleanup_environment = {
        **os.environ, "NAMESPACE_SNAPSHOT": str(snapshot), "POD_SNAPSHOT": str(pod_file),
        "BOOTSTRAP_NAMESPACE_UID": intent["namespaceUid"], "BOOTSTRAP_POD_UID": "pod-uid",
        "BOOTSTRAP_REQUEST_ID": request_id, "NAMESPACE_KUBECONFIG": "synthetic-namespace-access",
        "KUBECONFIG": "synthetic-runtime-access", "DELETE_REQUEST": str(delete_request),
    }
    cleanup_command = ["bash", "-c", r"""
kubectl() {
  case "$*" in
    '--request-timeout=10s get namespace dev -o json') cat "$NAMESPACE_SNAPSHOT" ;;
    '-n dev --request-timeout=10s get pod dev-demo-bootstrap --ignore-not-found -o json')
      cat "$POD_SNAPSHOT" ;;
    '--request-timeout=10s delete --raw /api/v1/namespaces/dev/pods/dev-demo-bootstrap -f -')
      cat >"$DELETE_REQUEST" ;;
    *) return 2 ;;
  esac
}
""" + cleanup_pod["run"]]
    subprocess.run(cleanup_command, cwd=repository_root, env=cleanup_environment, check=True, capture_output=True)
    if json.loads(delete_request.read_text(encoding="utf-8")) != {
        "apiVersion": "v1", "kind": "DeleteOptions", "preconditions": {"uid": "pod-uid", "resourceVersion": "11"},
    }:
        raise SystemExit("cleanup must delete only the exact completed Pod and verified resource version")
    delete_request.unlink()
    for mismatch in (
        {"metadata": {**pod_snapshot["metadata"], "uid": "replacement"}},
        {"status": {"phase": "Running"}},
    ):
        pod_file.write_text(json.dumps({**pod_snapshot, **mismatch}), encoding="utf-8")
        refused = subprocess.run(cleanup_command, cwd=repository_root, env=cleanup_environment, capture_output=True)
        if refused.returncode == 0 or delete_request.exists():
            raise SystemExit("receipt-gated cleanup must refuse an unproved original Pod")
    stored = evidence / "namespace-result.json"
    preserve_command = ["bash", "-e", "-c", """
kubectl() {
  case "$*" in
    '--request-timeout=10s get namespace dev -o json') cat "$NAMESPACE_SNAPSHOT" ;;
    '--request-timeout=10s annotate namespace dev --resource-version=17 firemud.dev/pending-dev-demo-bootstrap-result='*)
      [[ "$#" == 7 && "$7" == --overwrite ]]
      printf '%s' "${6#firemud.dev/pending-dev-demo-bootstrap-result=}" > "$NAMESPACE_RESULT"
      ;;
    *) return 2 ;;
  esac
}
""" + preserve_result["run"]]
    preserve_env = {
        **os.environ, "NAMESPACE_SNAPSHOT": str(snapshot), "NAMESPACE_RESULT": str(stored),
        "BOOTSTRAP_EVIDENCE_DIR": str(evidence), "BOOTSTRAP_HOLD": hold,
        "BOOTSTRAP_NAMESPACE_UID": intent["namespaceUid"], "HEAD_SHA": intent["headSha"],
        "GITHUB_RUN_ID": intent["runId"], "GITHUB_RUN_ATTEMPT": intent["attempt"], "LC_ALL": "C",
    }
    subprocess.run(preserve_command, cwd=repository_root, env=preserve_env, check=True, capture_output=True)
    raw_stored = stored.read_bytes()
    if b"\n" in raw_stored or len(raw_stored) > 8192 or json.loads(raw_stored) != expected:
        raise SystemExit("namespace retention must preserve exact integers in a compact verified receipt")
    stored_verify = [str(stored) if arg == str(receipt) else arg for arg in verify_command]
    subprocess.run(stored_verify, check=True, capture_output=True)
    stored.unlink()
    for override in ({"GITHUB_RUN_ATTEMPT": "3"}, {"BOOTSTRAP_HOLD": "foreign-hold"}):
        refused = subprocess.run(
            preserve_command, cwd=repository_root, env={**preserve_env, **override}, capture_output=True,
        )
        if refused.returncode == 0 or stored.exists():
            raise SystemExit("namespace retention must refuse a foreign deployment attempt or hold")

    original_receipt = receipt.read_bytes()
    terminating = json.loads(snapshot.read_text(encoding="utf-8"))
    terminating["metadata"]["deletionTimestamp"] = "2026-09-01T00:00:00Z"
    snapshot.write_text(json.dumps(terminating), encoding="utf-8")
    refused = subprocess.run(preserve_command, cwd=repository_root, env=preserve_env, capture_output=True)
    if refused.returncode == 0 or stored.exists() or receipt.read_bytes() != original_receipt:
        raise SystemExit("a terminating Namespace must not accept the only copy of the bootstrap result")
    if subprocess.run(command, capture_output=True).returncode == 0:
        raise SystemExit("dev-demo result was allowed to overwrite its immutable receipt")
    if receipt.read_bytes() != original_receipt:
        raise SystemExit("dev-demo result changed the immutable receipt during a refused rewrite")
    incomplete_write_intent = dict(intent)
    incomplete_write_intent.pop("workflowSha")
    (evidence / "intent.json").write_text(json.dumps(incomplete_write_intent), encoding="utf-8")
    receipt.unlink()
    if subprocess.run(command, capture_output=True).returncode == 0 or receipt.exists():
        raise SystemExit("dev-demo result writer accepted an intent missing a required v1 field")
    verify_intent = intent
    verify_result = expected
    intent_path = evidence / "downloaded-intent.json"
    result_path = evidence / "downloaded-result.json"
    verify_command[3:5] = [str(intent_path), str(result_path)]
    incomplete_intent = dict(verify_intent)
    incomplete_intent.pop("workflowSha")
    intent_path.write_text(json.dumps(incomplete_intent), encoding="utf-8")
    incomplete_result = dict(verify_result)
    incomplete_result["intent"] = incomplete_intent
    result_path.write_text(json.dumps(incomplete_result), encoding="utf-8")
    incomplete = subprocess.run(verify_command, capture_output=True, text=True)
    if incomplete.returncode == 0 or incomplete.stdout != "bootstrap receipt refused\n":
        raise SystemExit("dev-demo offline receipt verification must reject a field omitted from both artifacts")
    intent_path.write_text(json.dumps(verify_intent), encoding="utf-8")
    for key in ("tenantId", "gameTemplateId"):
        invalid_embedded_intent = {**verify_intent, key: True}
        result_path.write_text(
            json.dumps({**verify_result, "intent": invalid_embedded_intent}), encoding="utf-8"
        )
        invalid = subprocess.run(verify_command, capture_output=True, text=True)
        if invalid.returncode == 0 or invalid.stdout != "bootstrap receipt refused\n":
            raise SystemExit("embedded intent must independently satisfy the v1 schema")
    result_path.write_text(json.dumps(verify_result), encoding="utf-8")
    for option, mismatch in (("--run-id", "124"), ("--attempt", "3"),
                             ("--target-sha", "b" * 40), ("--namespace-uid", "other-uid"),
                             ("--helm-revision", "8"), ("--account-uuid", "12345678-1234-1234-1234-123456789abd"),
                             ("--game-session-id", str(session["id"] + 1))):
        mismatch_command = verify_command.copy()
        index = mismatch_command.index(option)
        mismatch_command[index + 1] = mismatch
        refused = subprocess.run(mismatch_command, capture_output=True, text=True)
        if refused.returncode == 0 or refused.stdout != "bootstrap receipt refused\n":
            raise SystemExit("dev-demo offline receipt verification must refuse mismatched identities")
    result_path.unlink()
    missing = subprocess.run(verify_command, capture_output=True, text=True)
    if missing.returncode == 0 or missing.stdout != "bootstrap receipt refused\n":
        raise SystemExit("dev-demo offline receipt verification must refuse an absent result")
failure_summary = deploy_by_name["Summarize dev-demo failure"]
if failure_summary["env"] != {
    "DEPLOY_OUTCOME": "${{ steps." + deploy_by_name["Deploy dev-demo release"]["id"] + ".outcome }}",
    "RECORD_OUTCOME": "${{ steps." + deployed_head_step["id"] + ".outcome }}",
    "BOOTSTRAP_OUTCOME": "${{ steps." + bootstrap_step["id"] + ".outcome }}",
    "BOOTSTRAP_POD_CLEANUP_OUTCOME": "${{ steps." + cleanup_pod["id"] + ".outcome }}",
    "BOOTSTRAP_RESULT_READY": "${{ steps." + bootstrap_step["id"] + ".outputs.result_ready }}",
    "BOOTSTRAP_RETENTION_OUTCOME": "${{ steps." + deploy_by_name["Retain successful dev-demo bootstrap result"]["id"] + ".outcome }}",
    "BOOTSTRAP_NAMESPACE_RETENTION_OUTCOME": "${{ steps." + preserve_result["id"] + ".outcome }}",
    "BOOTSTRAP_HOLD_CLEAR_OUTCOME": "${{ steps." + clear_bootstrap_hold["id"] + ".outcome }}",
}:
    raise SystemExit("recorded-target verification advice must use this attempt's native outcomes")
failure_summary_run = failure_summary["run"]
for name, value in {
    "head_sha": "a" * 40,
    "image_tag": "contract-image",
    "hostname": "dev.example.invalid",
    "telnet_port": "32016",
}.items():
    failure_summary_run = failure_summary_run.replace(
        "${{ needs.dev-demo-plan.outputs." + name + " }}", value
    )
with tempfile.TemporaryDirectory() as directory:
    summary = Path(directory) / "summary.md"
    for deployed, recorded, bootstrap, ready, retention, hold_clear, stage, expected in (
        ("failure", "skipped", "skipped", "", "skipped", "skipped", "deploy", None),
        ("skipped", "skipped", "skipped", "", "skipped", "skipped", "unknown", None),
        ("success", "failure", "skipped", "", "skipped", "skipped", "deploy", None),
        ("success", "skipped", "skipped", "", "skipped", "skipped", "deploy", None),
        ("success", "success", "failure", "", "skipped", "skipped", "bootstrap-smoke", "refer bootstrap recovery to the affected owners"),
        ("success", "success", "skipped", "", "skipped", "skipped", "runtime-readiness", "refer bootstrap recovery to the affected owners"),
        ("success", "success", "cancelled", "", "skipped", "skipped", "bootstrap-smoke", "refer bootstrap recovery to the affected owners"),
        ("success", "success", "success", "true", "failure", "skipped", "bootstrap", "obtain owner readback of the original bootstrap"),
        ("success", "success", "success", "true", "namespace", "skipped", "bootstrap", "exact verified receipt was retained on the held dev Namespace"),
        ("success", "success", "success", "true", "success", "pod-cleanup-failure", "bootstrap", "before clearing the hold"),
        ("success", "success", "success", "true", "success", "success", "smoke", "before repeating readiness or smoke"),
        ("success", "success", "success", "true", "success", "failure", "bootstrap", "Verify the exact dev namespace UID and retained result"),
        ("success", "success", "failure", "true", "success", "skipped", "bootstrap", "original smoke bootstrap result was retained"),
        ("success", "success", "failure", "true", "failure", "skipped", "bootstrap", "obtain owner readback of the original bootstrap"),
    ):
        summary.write_text("", encoding="utf-8")
        subprocess.run(
            ["bash", "-e", "-c", failure_summary_run],
            cwd=repository_root,
            env={
                **os.environ,
                "GITHUB_STEP_SUMMARY": str(summary),
                "GITHUB_SERVER_URL": "https://github.example.invalid",
                "GITHUB_REPOSITORY": "example/FireMUD",
                "GITHUB_WORKFLOW_SHA": "b" * 40,
                "DEV_DEMO_STAGE": stage,
                "DEPLOY_OUTCOME": deployed,
                "RECORD_OUTCOME": recorded,
                "BOOTSTRAP_OUTCOME": bootstrap,
                "BOOTSTRAP_RESULT_READY": ready,
                "BOOTSTRAP_POD_CLEANUP_OUTCOME": "failure" if hold_clear == "pod-cleanup-failure" else "skipped",
                "BOOTSTRAP_RETENTION_OUTCOME": "failure" if retention == "namespace" else retention,
                "BOOTSTRAP_NAMESPACE_RETENTION_OUTCOME": "success" if retention == "namespace" else "skipped",
                "BOOTSTRAP_HOLD_CLEAR_OUTCOME": "skipped" if hold_clear == "pod-cleanup-failure" else hold_clear,
            },
            check=True,
        )
        evidence = summary.read_text(encoding="utf-8")
        guide = "/blob/" + "b" * 40 + "/design/architecture/"
        unconfirmed_recording = deployed == "success" and recorded != "success"
        expected_stage = "record-deployed-head" if unconfirmed_recording else stage
        if hold_clear == "pod-cleanup-failure" or (ready == "true" and bootstrap == "failure"):
            expected_stage = "bootstrap-cleanup"
            if "Bootstrap cleanup failed after producing the result" not in evidence:
                raise SystemExit("dev-demo summary omitted the independent cleanup failure")
        elif ready == "true" and retention != "success":
            expected_stage = "retain-bootstrap-result"
        elif hold_clear == "failure":
            expected_stage = "clear-bootstrap-hold"
        if f"Failed stage: `{expected_stage}`" not in evidence:
            raise SystemExit("dev-demo failure summary misidentified the failed stage")
        if unconfirmed_recording:
            for detail in (
                "Helm deployment succeeded, but recording the deployed head on the namespace failed or could not be confirmed",
                "Do not retry the deployment, reset the namespace, or replay bootstrap",
                "original Helm release and revision",
                "owned dev namespace UID",
                "retained Flyway version",
            ):
                if detail not in evidence:
                    raise SystemExit(f"dev-demo unconfirmed recording summary lacks: {detail}")
        elif "Helm deployment succeeded, but recording" in evidence:
            raise SystemExit("dev-demo summary wrongly reported a successful Helm deploy with unconfirmed recording")
        if expected is None:
            if guide in evidence:
                raise SystemExit("unrecorded target received recorded-target advice")
        elif expected not in evidence or guide not in evidence or "Do not replay Helm or bootstrap" not in evidence:
            raise SystemExit("recorded target lacks the correct verification boundary")
        if deployed == "success" and recorded == "success":
            if retention == "namespace" and (
                "firemud.dev/pending-dev-demo-bootstrap-result" not in evidence
                or "Keep the hold in place" not in evidence
                or "result was not retained" in evidence
            ):
                raise SystemExit("dev-demo must distinguish the retained namespace receipt from missing evidence")
            if (ready != "true" or retention != "success") and "before repeating readiness or smoke" in evidence:
                raise SystemExit("incomplete original bootstrap must not receive smoke verification advice")
            if ready == "true" and "refer bootstrap recovery to the affected owners" in evidence:
                raise SystemExit("completed original bootstrap must not receive bootstrap replay advice")
runtime_target_run = deploy_by_name["Record exact dev-demo runtime target"]["run"]
target_validator_call = (
    "bash ./dev-tools/hosted/dev-demo/validate-dev-demo-target.sh \\\n"
    '  "$RUNTIME_NAMESPACE" "$HEAD_SHA" "$IMAGE_TAG" "$TELNET_PORT"'
)
if runtime_target_run.count(target_validator_call) != 1:
    raise SystemExit("dev-demo runtime target must invoke the shared target validator exactly once")
if runtime_target_run.index(target_validator_call) > runtime_target_run.index(
    "bash ./dev-tools/hosted/dev-demo/annotate-dev-demo-namespace.sh"
):
    raise SystemExit("dev-demo runtime target mutates namespace metadata before shared validation")
for diagnostic in (
    "::error title=Invalid dev-demo runtime namespace::Expected the canonical dev namespace.",
    "::error title=Invalid dev-demo head SHA::Expected exactly 40 lowercase hexadecimal characters.",
    "::error title=Invalid dev-demo image tag::Expected a non-empty tag of at most 128 safe characters.",
    "::error title=Invalid dev-demo Telnet port::Expected the canonical 32016 port.",
):
    if diagnostic not in target_validator:
        raise SystemExit(f"shared dev-demo target validation lacks {diagnostic}")
    if diagnostic in runtime_target_run:
        raise SystemExit(f"dev-demo runtime target duplicates shared validation: {diagnostic}")
for diagnostic in (
    "::error title=Invalid dev-demo runtime namespace::Expected the canonical dev namespace.",
    "::error title=Invalid dev-demo head SHA::Expected exactly 40 lowercase hexadecimal characters.",
):
    if diagnostic not in deployed_head_step["run"]:
        raise SystemExit(f"dev-demo deployed-head validation lacks {diagnostic}")
for bare_assertion in (
    '[[ "$RUNTIME_NAMESPACE" == dev ]]',
    '[[ "$HEAD_SHA" =~ ^[0-9a-f]{40}$ ]]',
    '[[ -n "$IMAGE_TAG" ]]',
    '[[ "$TELNET_PORT" == 32016 ]]',
):
    if bare_assertion in runtime_target_run or bare_assertion in deployed_head_step["run"]:
        raise SystemExit(f"dev-demo validation retained opaque assertion {bare_assertion}")
validator._validate_smoke_condition(
    deploy_by_name["Smoke dev-demo over TCP"].get("if")
)
success_condition = deploy_by_name["Summarize dev-demo access"].get("if", "")
expected_success_condition = (
    "${{ success() && steps.cluster-access.outputs.available == 'true' && "
    "steps.deploy-release.outcome == 'success' }}"
)
if success_condition != expected_success_condition:
    raise SystemExit("dev-demo success publication condition is not minimal and fail-closed")

game_design_warning = deploy_by_name[
    "Warn about Game Design recovery after staged deploy failure"
]
expected_game_design_warning_condition = (
    "${{ always() && steps.cluster-access.outputs.available == 'true' && "
    "steps.deploy-release.outcome == 'failure' }}"
)
if game_design_warning.get("if") != expected_game_design_warning_condition:
    raise SystemExit(
        "Game Design recovery warning must run after every failed staged deployment"
    )
if not (
    deploy_names.index("Show dev-demo rollout diagnostics")
    < deploy_names.index("Warn about Game Design recovery after staged deploy failure")
    < deploy_names.index("Fail if dev-demo rollout did not complete")
):
    raise SystemExit(
        "Game Design recovery warning must follow diagnostics and precede rollout failure"
    )
game_design_warning_run = game_design_warning.get("run", "")
for required_warning in (
    "firemud.dev/pending-dev-demo-deployment",
    "the original Helm release and revision",
    "the exact dev Namespace UID",
    "retained Flyway history",
    "current writer state",
    "may have left Game Design unavailable",
    "scaled to zero",
    "publication endpoints drained",
    "Game Design Deployment, Pods, Service, and EndpointSlices",
):
    if required_warning not in game_design_warning_run:
        raise SystemExit(
            f"Game Design recovery warning must include: {required_warning}"
        )

quiesce_writers = deploy_by_name[
    "Quiesce Account, Game Session, and Automation migration writers"
]
if quiesce_writers.get("id") != "quiesce-writers":
    raise SystemExit("dev-demo migration writer quiesce must expose its outcome")
quiesced_writer_warning = deploy_by_name[
    "Warn about migration writer recovery after quiesce or deploy failure"
]
expected_quiesced_writer_warning_condition = (
    "${{ always() && steps.v2-migration-mode.outputs.activation == 'true' && "
    "(steps.quiesce-writers.outcome == 'failure' || "
    "steps.deploy-release.outcome == 'failure') }}"
)
if quiesced_writer_warning.get("if") != expected_quiesced_writer_warning_condition:
    raise SystemExit(
        "migration writer recovery warning must require activation and failed quiesce or Helm deploy"
    )
quiesced_writer_warning_run = quiesced_writer_warning.get("run", "")
for required_warning in (
    "Account, Game Session, and Automation writer Deployments may be partially quiesced",
    "as part of deployment-owner reconciliation",
    "keep the unresolved deployment intent in place",
    "writer quiescence fails",
    "Helm deploy fails partway through",
    "a partial deployment may have re-enabled some writers",
):
    if required_warning not in quiesced_writer_warning_run:
        raise SystemExit(
            f"quiesced-writer warning must include: {required_warning}"
        )
if "all writer Deployments are quiesced" in quiesced_writer_warning_run:
    raise SystemExit("quiesced-writer warning must allow partial deployment state")

destroy_steps = workflow["jobs"]["dev-demo-destroy"]["steps"]
destroy_by_name = {step.get("name"): step for step in destroy_steps if isinstance(step, dict)}
destroy_names = [step.get("name") for step in destroy_steps if isinstance(step, dict)]
destroy_checkouts = [
    step
    for step in destroy_steps
    if str(step.get("uses", "")).startswith("actions/checkout@")
]
if len(destroy_checkouts) != 1:
    raise SystemExit("dev-demo destroy must define exactly one checkout")
if destroy_checkouts[0].get("with", {}).get("ref") != "${{ github.event.repository.default_branch }}":
    raise SystemExit("dev-demo destroy checkout must remain pinned to trusted default-branch code")
if destroy_checkouts[0].get("with", {}).get("persist-credentials") is not False:
    raise SystemExit("dev-demo destroy checkout must not persist credentials")
if workflow["jobs"]["dev-demo-destroy"].get("environment") != "trusted-hosted-cluster":
    raise SystemExit("dev-demo destroy must retain the protected hosted-cluster environment")
if destroy_by_name["Resolve certificate identity mode"] != expected_mode_step:
    raise SystemExit("dev-demo destroy must use the shared certificate identity action exactly")
destroy_order = (
    "Write trusted namespace-manager kubeconfig",
    "Delete dev-demo namespace and release",
    "Confirm exact dev-demo runtime NotFound",
    "Check Hosted identity requester credentials",
    "Require Hosted identity requester credentials for retirement",
    "Write hosted identity requester kubeconfig",
    "Discover HostedEnvironmentIdentity API",
    "Require HostedEnvironmentIdentity API for retirement",
    "Check HostedEnvironmentIdentity existence before retirement",
    "Apply fixed dev-demo Retired request",
    "Observe terminal dev-demo retirement and delete request",
    "Remove hosted identity requester kubeconfig",
    "Summarize dev-demo destroy",
)
destroy_positions = [destroy_names.index(name) for name in destroy_order]
if destroy_positions != sorted(destroy_positions):
    raise SystemExit(f"dev-demo retirement order is invalid: {destroy_order}")
if "--ignore-not-found" not in destroy_by_name["Confirm exact dev-demo runtime NotFound"]["run"]:
    raise SystemExit("dev-demo retirement lacks an exact runtime NotFound observation")
runtime_delete = destroy_by_name["Delete dev-demo namespace and release"]
if "if" in runtime_delete:
    raise SystemExit("dev-demo runtime cleanup must remain available when hosted identity operations are skipped")
expected_hosted_controller_condition = (
    "${{ steps.certificate-identity.outputs.mode == 'hosted-controller' }}"
)
runtime_not_found = destroy_by_name["Confirm exact dev-demo runtime NotFound"]
if runtime_not_found.get("if") != expected_hosted_controller_condition:
    raise SystemExit("dev-demo runtime absence proof must remain independent of requester/API availability")
if runtime_not_found.get("env") != {
    "RUNTIME_NAMESPACE": "${{ needs.dev-demo-plan.outputs.namespace }}",
    "KUBECONFIG": "${{ runner.temp }}/dev-demo-namespace-manager.kubeconfig",
}:
    raise SystemExit("dev-demo runtime absence proof must use the namespace-manager kubeconfig")
identity_existence = destroy_by_name[
    "Check HostedEnvironmentIdentity existence before retirement"
]
expected_destroy_identity_guard = (
    "${{ steps.certificate-identity.outputs.mode == 'hosted-controller' && "
    "steps.requester-credentials.outputs.available == 'true' && "
    "steps.identity-api.outputs.served == 'true' }}"
)
if identity_existence.get("if") != expected_destroy_identity_guard:
    raise SystemExit("dev-demo identity existence check is not gated on requester/API availability")
if identity_existence.get("id") != "identity-existence":
    raise SystemExit("dev-demo identity existence check must publish a stable step output")
requester_kubeconfig_env = {
    "KUBECONFIG": "${{ runner.temp }}/hosted-identity-requester.kubeconfig"
}
if identity_existence.get("env") != {
    "IDENTITY_NAME": "dev-demo",
    **requester_kubeconfig_env,
}:
    raise SystemExit("dev-demo identity existence check does not scope requester KUBECONFIG")
for required in (
    'IDENTITY_NAME: dev-demo',
    'kubectl -n firemud-system get hostedenvironmentidentity "$IDENTITY_NAME"',
    "--ignore-not-found -o json",
    'if [[ -z "$identity_json" ]]',
    'echo "exists=false" >> "$GITHUB_OUTPUT"',
    '(.apiVersion == "platform.firemud.dev/v1alpha1")',
    '(.kind == "HostedEnvironmentIdentity")',
    '(.metadata.namespace == "firemud-system")',
    '(.metadata.name == $identity_name)',
    'echo "exists=true" >> "$GITHUB_OUTPUT"',
):
    if required == "IDENTITY_NAME: dev-demo":
        if identity_existence.get("env", {}).get("IDENTITY_NAME") != "dev-demo":
            raise SystemExit("dev-demo identity existence check targets the wrong identity")
    elif required not in identity_existence["run"]:
        raise SystemExit(f"dev-demo identity existence check lacks {required}")
expected_existing_identity_condition = (
    "${{ steps.certificate-identity.outputs.mode == 'hosted-controller' && "
    "steps.requester-credentials.outputs.available == 'true' && "
    "steps.identity-api.outputs.served == 'true' && "
    "steps.identity-existence.outputs.exists == 'true' }}"
)
destroy_requester_check = destroy_by_name["Check Hosted identity requester credentials"]
if destroy_requester_check.get("id") != "requester-credentials":
    raise SystemExit("dev-demo destroy requester credential check must publish a stable step output")
if destroy_requester_check.get("env") != {
    "REQUESTER_KUBECONFIG": "${{ secrets.TRUSTED_HOSTED_IDENTITY_REQUESTER_KUBECONFIG }}"
}:
    raise SystemExit("dev-demo destroy requester credential check reads the wrong secret")
for required in (
    'if [[ -z "$REQUESTER_KUBECONFIG" ]]',
    "available=false",
    "available=true",
    "retirement cannot proceed",
):
    if required not in destroy_requester_check["run"]:
        raise SystemExit(f"dev-demo destroy requester credential guard lacks {required}")
retirement_credentials_requirement = destroy_by_name[
    "Require Hosted identity requester credentials for retirement"
]
if retirement_credentials_requirement.get("if") != (
    "${{ steps.certificate-identity.outputs.mode == 'hosted-controller' && "
    "steps.requester-credentials.outputs.available != 'true' }}"
):
    raise SystemExit(
        "dev-demo destroy must fail closed when retirement requester credentials are unavailable"
    )
if "HostedEnvironmentIdentity/dev-demo was retained" not in retirement_credentials_requirement.get(
    "run", ""
):
    raise SystemExit(
        "dev-demo destroy requester credential failure must state that retained identity is safe"
    )
destroy_identity_api = destroy_by_name["Discover HostedEnvironmentIdentity API"]
if destroy_identity_api.get("id") != "identity-api":
    raise SystemExit("dev-demo destroy API discovery must publish a stable step output")
if destroy_identity_api.get("if") != (
    "${{ steps.certificate-identity.outputs.mode == 'hosted-controller' && "
    "steps.requester-credentials.outputs.available == 'true' }}"
):
    raise SystemExit("dev-demo destroy API discovery is not gated on requester availability")
if destroy_identity_api.get("env") != {
    "KUBECONFIG": "${{ runner.temp }}/hosted-identity-requester.kubeconfig"
}:
    raise SystemExit("dev-demo destroy API discovery does not use the requester kubeconfig")
for required in (
    "--discover-api",
    "kubectl api-resources",
    "--api-group=platform.firemud.dev",
    "--namespaced=true",
    "--cached=false",
    "-o name",
    "hostedenvironmentidentities.platform.firemud.dev",
    "malformed resource output",
    "expected_resource_count <= 1",
    "served=false",
    "served=true",
):
    if required not in requester:
        raise SystemExit(f"shared HostedEnvironmentIdentity helper lacks {required}")
if destroy_identity_api["run"] != (
    'set -euo pipefail\n'
    'bash ./dev-tools/hosted/shared/request-hosted-identity.sh --discover-api \\\n'
    '  >> "$GITHUB_OUTPUT"\n'
):
    raise SystemExit("dev-demo destroy must use the shared API discovery helper")
retirement_api_requirement = destroy_by_name[
    "Require HostedEnvironmentIdentity API for retirement"
]
if retirement_api_requirement.get("if") != (
    "${{ steps.certificate-identity.outputs.mode == 'hosted-controller' && "
    "steps.requester-credentials.outputs.available == 'true' && "
    "steps.identity-api.outputs.served != 'true' }}"
):
    raise SystemExit(
        "dev-demo destroy must fail closed when the HostedEnvironmentIdentity API is unavailable"
    )
if "HostedEnvironmentIdentity/dev-demo was retained" not in retirement_api_requirement.get(
    "run", ""
):
    raise SystemExit(
        "dev-demo destroy API failure must state that retained identity is safe"
    )
destroy_requester_writer = destroy_by_name["Write hosted identity requester kubeconfig"]
expected_destroy_requester_guard = (
    "${{ steps.certificate-identity.outputs.mode == 'hosted-controller' && "
    "steps.requester-credentials.outputs.available == 'true' }}"
)
if destroy_requester_writer.get("if") != expected_destroy_requester_guard:
    raise SystemExit("dev-demo destroy requester writer is not gated on credential availability")
retired_request = destroy_by_name["Apply fixed dev-demo Retired request"]
retirement_observer = destroy_by_name[
    "Observe terminal dev-demo retirement and delete request"
]
if "request-hosted-identity.sh dev-demo Retired" not in retired_request["run"]:
    raise SystemExit("dev-demo retirement is not the fixed-shape shared request")
for step_name, step in (
    ("Retired request", retired_request),
    ("retirement observation and deletion", retirement_observer),
):
    if step.get("if") != expected_existing_identity_condition:
        raise SystemExit(
            f"dev-demo {step_name} must require hosted-controller mode and an existing identity"
        )
    if step.get("env") != requester_kubeconfig_env:
        raise SystemExit(f"dev-demo {step_name} does not scope requester KUBECONFIG")
destroy_runtime_kubeconfig = destroy_by_name["Write trusted namespace-manager kubeconfig"]
if destroy_runtime_kubeconfig.get("uses") != "./.github/actions/write-kubeconfig":
    raise SystemExit("dev-demo destroy must use the canonical namespace-manager kubeconfig action")
if destroy_runtime_kubeconfig.get("with") != {
    "content": "${{ secrets.TRUSTED_HOSTED_PREVIEW_NAMESPACE_MANAGER_KUBECONFIG }}",
    "path": "${{ runner.temp }}/dev-demo-namespace-manager.kubeconfig",
    "export-to-github-env": "false",
}:
    raise SystemExit("dev-demo destroy must use the scoped namespace-manager secret")
destroy_requester_writer = destroy_by_name["Write hosted identity requester kubeconfig"]
if destroy_requester_writer.get("with") != {
    "content": "${{ secrets.TRUSTED_HOSTED_IDENTITY_REQUESTER_KUBECONFIG }}",
    "path": "${{ runner.temp }}/hosted-identity-requester.kubeconfig",
    "export-to-github-env": "false",
}:
    raise SystemExit("dev-demo Retired requester action does not opt out of global KUBECONFIG export")
if "Restore dev-demo runtime kubeconfig after retirement" in destroy_by_name:
    raise SystemExit("dev-demo Retired requester must not require runtime credential restore")
retirement_index = destroy_names.index(
    "Observe terminal dev-demo retirement and delete request"
)
requester_cleanup = destroy_by_name["Remove hosted identity requester kubeconfig"]
if requester_cleanup.get("if") != "${{ always() }}":
    raise SystemExit("dev-demo requester credential cleanup must run after failures")
if requester_cleanup.get("run") != (
    'rm -f -- "$RUNNER_TEMP/hosted-identity-requester.kubeconfig"'
):
    raise SystemExit("dev-demo requester credential cleanup targets the wrong file")
cleanup_index = destroy_names.index("Remove hosted identity requester kubeconfig")
if cleanup_index != retirement_index + 1:
    raise SystemExit("dev-demo destroy must remove requester credentials immediately after retirement")

for required in (
    '[[ "$desired_state" != Active && "$desired_state" != Retired ]]',
    "apiVersion: platform.firemud.dev/v1alpha1",
    "kind: HostedEnvironmentIdentity",
    "namespace: firemud-system",
    "desiredState: ${desired_state}",
):
    if required not in requester:
        raise SystemExit(f"shared identity requester lacks {required}")

for required in (
    '"${projection_prefix}-tls|ingress|tls.crt,tls.key"',
    '"${projection_prefix}-telnet-tls|telnet|tls.crt,tls.key"',
    '"${projection_prefix}-gateway-internal-ws|gateway-internal-ws|tls.crt,tls.key,ca.crt"',
    '"${projection_prefix}-tcp-proxy-bridge|tcp-proxy-bridge|tls.crt,tls.key,ca.crt"',
    '"firemud-grpc-tls|grpc|tls.crt,tls.key,ca.crt,client.crt,client.key"',
    'publication_workloads=(',
    'firemud-grpc-${workload}|grpc-publication-${workload}|tls.crt,tls.key,ca.crt',
    'firemud-grpc-account-service|grpc-account-service|tls.crt,tls.key,ca.crt',
    'firemud-grpc-game-session-service|grpc-game-session-service|tls.crt,tls.key,ca.crt',
    'firemud-grpc-social-groups-service|grpc-social-groups-service|tls.crt,tls.key,ca.crt',
    'firemud-grpc-spring-cloud-gateway|grpc-spring-cloud-gateway|tls.crt,tls.key,ca.crt',
    '    game-design-service',
    '    world-management-service',
    '    entity-management-service',
    '    game-logic-service',
    '    automation-scripting-service',
    '.metadata.labels["firemud.dev/managed-by"] == "hosted-identity-controller"',
    '.metadata.labels["firemud.dev/identity-name"] == $identity',
    '.metadata.labels["firemud.dev/role"] == $role',
    '.status.profile.requestedHeadSha // empty',
    '.status.profile.deployedHeadSha // empty',
    '.metadata.annotations["firemud.dev/requested-preview-head-sha"] // empty',
    '.metadata.annotations["firemud.dev/last-preview-head-sha"] // empty',
    '"$normalized_profile_requested_head" != "$expected_head_sha"',
    '"$normalized_profile_deployed_head" != "$expected_head_sha"',
):
    if required not in waiter:
        raise SystemExit(f"projection waiter lacks {required}")
retired_mode_marker = 'if [[ "${1:-}" == "--retired" ]]'
if waiter.count(retired_mode_marker) != 1:
    raise SystemExit(
        "projection waiter must contain exactly one --retired mode boundary marker"
    )
projection_waiter = waiter.split(retired_mode_marker, maxsplit=1)[0]
for required in (
    "projection_ready=false",
    "projection_ready=true",
    'if [[ "$projection_ready" != true ]]',
):
    if required not in projection_waiter:
        raise SystemExit(f"projection waiter lacks per-projection completion proof: {required}")
if projection_waiter.count("deadline=$((SECONDS + timeout_seconds))") != 1:
    raise SystemExit("projection waiter must preserve one shared deadline")

reconcile_steps = reconciler["jobs"]["reconcile-dev-demo"]["steps"]
reconcile_checkouts = [
    step
    for step in reconcile_steps
    if str(step.get("uses", "")).startswith("actions/checkout@")
]
if len(reconcile_checkouts) != 1:
    raise SystemExit("dev-demo reconciler must define exactly one checkout")
if reconcile_checkouts[0].get("with", {}).get("persist-credentials") is not False:
    raise SystemExit("dev-demo reconciler checkout must not persist credentials")
reconcile_manager_write = next(
    step
    for step in reconcile_steps
    if step.get("name") == "Write trusted namespace-manager kubeconfig"
)
if reconcile_manager_write.get("uses") != "./.github/actions/write-kubeconfig":
    raise SystemExit("dev-demo reconciler must use the canonical namespace-manager kubeconfig action")
if reconcile_manager_write.get("with") != {
    "content": "${{ secrets.TRUSTED_HOSTED_PREVIEW_NAMESPACE_MANAGER_KUBECONFIG }}",
    "path": "${{ runner.temp }}/dev-demo-namespace-manager.kubeconfig",
    "export-to-github-env": "false",
}:
    raise SystemExit("dev-demo reconciler must disable GitHub environment kubeconfig export")
reconcile_step_run = next(
    step["run"]
    for step in reconcile_steps
    if step.get("name") == "Dispatch dev-demo deploy when stale or missing"
)
if "bash ./dev-tools/hosted/dev-demo/reconcile-dev-demo.sh" not in reconcile_step_run:
    raise SystemExit("workflow must invoke the extracted reconciler script")
reconcile_run = reconcile_script
if "command -v jq >/dev/null 2>&1" not in reconcile_run:
    raise SystemExit("dev-demo reconciler must explicitly require jq")
if "jq is required for dev-demo reconciliation." not in reconcile_run:
    raise SystemExit("dev-demo reconciler jq prerequisite lacks a clear diagnostic")
if reconcile_run.index("command -v jq") >= reconcile_run.index("jq -"):
    raise SystemExit("dev-demo reconciler uses jq before checking the prerequisite")
if "command -v gh >/dev/null 2>&1" not in reconcile_run:
    raise SystemExit("dev-demo reconciler must explicitly require gh")
if "gh is required for dev-demo reconciliation." not in reconcile_run:
    raise SystemExit("dev-demo reconciler gh prerequisite lacks a clear diagnostic")
if reconcile_run.index("command -v gh") >= reconcile_run.index("gh api"):
    raise SystemExit("dev-demo reconciler uses gh before checking the prerequisite")
if '[[ -n "${GITHUB_REPOSITORY:-}" ]]' not in reconcile_run:
    raise SystemExit("dev-demo reconciler must require GITHUB_REPOSITORY")
if "GITHUB_REPOSITORY must be non-empty for dev-demo reconciliation." not in reconcile_run:
    raise SystemExit("dev-demo reconciler repository prerequisite lacks a clear diagnostic")
if reconcile_run.index('[[ -n "${GITHUB_REPOSITORY:-}" ]]') >= reconcile_run.index(
    'gh api "repos/${GITHUB_REPOSITORY}/branches/develop"'
):
    raise SystemExit("dev-demo reconciler uses GITHUB_REPOSITORY before checking it")
for required in (
    "set -euo pipefail",
    "export LC_ALL=C",
    '[[ -n "${KUBECONFIG:-}" ]]',
    "Develop head lookup failed",
    "Unable to resolve the develop head from the GitHub API",
    "repair_requested_head_annotation",
    "Develop push run lookup failed",
    "Unable to find the develop push run anchor",
    "--ignore-not-found",
    '[[ -n "${candidate_status}" && "${candidate_status}" != completed ]]',
    '"${candidate_conclusion}" == success',
    '"${candidate_conclusion}" != success',
    "Redispatching failed dev-demo candidate",
    "max_failed_attempts=3",
    "max_unaligned_completed_attempts=3",
    "max_history_pages=10",
    "page_size_limit=100",
    'failed_attempts >= max_failed_attempts',
    "Dev-demo retry budget exhausted",
    "automatic redispatch is stopped",
    'expected_deploy_title="Develop Dev Demo Environment deploy head-${desired_head_sha}"',
    'workflow_runs_api="repos/${GITHUB_REPOSITORY}/actions/workflows/dev-demo.yml/runs"',
    "history_not_before",
    "Dev-demo history bootstrap exhausted",
    "bootstrap_complete=false",
    'bootstrap_complete=true',
    '[[ "$bootstrap_complete" != true ]]',
    "Dev-demo history bootstrap invalid",
    "bootstrap_failed_attempts",
    "bootstrap_exact_run_count",
    'if (( bootstrap_page_size < page_size_limit )); then',
    'if (( bootstrap_exact_run_count == 0 )); then',
    'history_not_before="1970-01-01T00:00:00Z"',
    "retained history is complete and dispatch may proceed",
    'if [[ "${current_head_sha}" == "${desired_head_sha}" ]]; then',
    "no retry or redispatch required",
    ".head_sha == $head and .display_title == $title",
    "No decisive exact deploy history",
    "refusing a history-blind dispatch",
    "-f event=push",
    "-F branch=develop",
    '-F "per_page=${page_size_limit}"',
    '.status != "completed"',
    ".head_sha == $head",
    ".display_title == $title",
    ".created_at >= $not_before",
    "oldest_page_created_at",
    "page_failed_attempts",
    "unaligned_completed_attempts",
    "Dev-demo alignment retry budget exhausted",
    "runtime namespace remains unaligned",
    "while (( page <= max_history_pages )); do",
    "Dev-demo nonterminal history exhausted",
    "Dev-demo completed history exhausted",
    'if (( page > max_history_pages )); then',
):
    if required not in reconcile_run:
        raise SystemExit(f"dev-demo reconciler lacks {required}")
if "repair_requested_head_if_aligned" in reconcile_run:
    raise SystemExit("dev-demo requested-head repair retained its misleading old name")
if reconcile_run.count("page_size < page_size_limit") != 3:
    raise SystemExit("dev-demo reconciler does not use one page-size limit for every short-page check")
aligned_guard = 'if [[ "${current_head_sha}" == "${desired_head_sha}" ]]; then'
if reconcile_run.index(aligned_guard) > reconcile_run.index("develop_push_run="):
    raise SystemExit("dev-demo alignment must short-circuit before retry history is consumed")
if reconcile_run.count(aligned_guard) != 2:
    raise SystemExit("dev-demo reconciler must recheck alignment before its final retry decision")
final_alignment_guard = reconcile_run.rindex(aligned_guard)
if final_alignment_guard > reconcile_run.index(
    'if [[ "${current_head_sha}" != "${desired_head_sha}"',
    final_alignment_guard,
):
    raise SystemExit("dev-demo final alignment recheck must precede retry-budget decisions")
for annotation in (
    "last-dev-demo-head-sha",
    "requested-dev-demo-head-sha",
):
    if reconcile_run.count(f"annotations.firemud\\.dev/{annotation}") != 2:
        raise SystemExit(f"dev-demo reconciler must read {annotation} initially and before dispatch")
completed_count_start = reconcile_run.index(
    'page_completed_attempts="$(', reconcile_run.index("failed_attempts=0")
)
completed_count_end = reconcile_run.index(
    "if (( failed_attempts >= max_failed_attempts )); then", completed_count_start
)
completed_count_block = reconcile_run[completed_count_start:completed_count_end]
if 'current_head_sha}' in completed_count_block:
    raise SystemExit("dev-demo completed-attempt counting retained a redundant alignment guard")
if "unaligned_completed_attempts >= max_unaligned_completed_attempts" not in completed_count_block:
    raise SystemExit("dev-demo alignment counting lost its bounded retry budget")
if "unaligned_completed_attempts >= max_failed_attempts" in reconcile_run:
    raise SystemExit("dev-demo alignment counting still reuses the failed-attempt budget")
if reconcile_run.index("export LC_ALL=C") > reconcile_run.index("created_at >= $not_before"):
    raise SystemExit("dev-demo reconciler must set the bytewise locale before timestamp comparisons")
if "gh run list" in reconcile_run or "--limit" in reconcile_run:
    raise SystemExit("dev-demo retry evidence must not use an evictable global run limit")
if "for nonterminal_status in" in reconcile_run:
    raise SystemExit("dev-demo active-run lookup must use one all-status traversal")
if reconcile_run.count('list_run_page "$page"') != 2:
    raise SystemExit("dev-demo active and completed history must use bounded all-status pages")
if "run_page_result" not in reconcile_run:
    raise SystemExit("dev-demo history page cache must return its result without a subshell")
if reconcile_run.count('-f "head_sha=${desired_head_sha}"') != 1:
    raise SystemExit("only the one-result develop push anchor may use head_sha search")
if reconcile_run.count("-f branch=develop") != 1:
    raise SystemExit("only the develop push anchor may use branch search")
if reconcile_run.count("-F branch=develop") != 1:
    raise SystemExit("all paginated history must remain scoped to develop")
if "-F event=workflow_dispatch" in reconcile_run:
    raise SystemExit("all paginated history must include push-triggered dev-demo runs")
if "while true" in reconcile_run.split("bootstrap_complete=false", 1)[1].split(
    'if [[ "$bootstrap_complete" != true ]]', 1
)[0]:
    raise SystemExit("dev-demo missing-anchor bootstrap must remain bounded")
if reconcile_run.count("while (( page <= max_history_pages )); do") != 2:
    raise SystemExit("both runtime history scans must enforce max_history_pages")
if reconcile_run.count('if (( page > max_history_pages )); then') != 2:
    raise SystemExit("both runtime history scans must fail closed after max_history_pages")
if sum(line.strip() == "failed_attempts=0" for line in reconcile_run.splitlines()) != 1:
    raise SystemExit("completed-history scan must initialize its own retry count")
if 'failed_attempts="${bootstrap_failed_attempts:-0}"' in reconcile_run:
    raise SystemExit("completed-history scan must not double-count bootstrap retry usage")

nonterminal_guard = '[[ -n "${candidate_status}" && "${candidate_status}" != completed ]]'
for candidate_status in ("requested", "waiting", "pending"):
    subprocess.run(
        [
            "bash",
            "-c",
            f'candidate_status="$1"; if {nonterminal_guard}; then exit 0; fi; exit 1',
            "dev-demo-status-contract",
            candidate_status,
        ],
        check=True,
    )
subprocess.run(
    [
        "bash",
        "-c",
        f'candidate_status="$1"; if {nonterminal_guard}; then exit 1; fi; exit 0',
        "dev-demo-status-contract",
        "completed",
    ],
    check=True,
)

head = "a" * 40
other_target = "b" * 40
expected_title = f"Develop Dev Demo Environment deploy head-{head}"


def select_retry_state(
    history_pages: list[list[dict[str, object]]],
    nonterminal_pages: list[list[dict[str, object]]],
    not_before: str,
) -> tuple[dict[str, object] | None, int]:
    for page in nonterminal_pages:
        active = next(
            (
                run
                for run in page
                if run["head_sha"] == head
                and run["display_title"] == expected_title
            ),
            None,
        )
        if active is not None:
            return active, 0

    candidate = None
    failures = 0
    for page in history_pages:
        exact_runs = [
            run
            for run in page
            if run["head_sha"] == head
            and run["display_title"] == expected_title
            and run["created_at"] >= not_before
        ]
        if candidate is None and exact_runs:
            candidate = exact_runs[0]
        if candidate is not None and candidate["conclusion"] == "success":
            break
        failures += sum(
            run["status"] == "completed" and run["conclusion"] != "success"
            for run in exact_runs
        )
        if failures >= 3:
            break
        if page and page[-1]["created_at"] < not_before:
            break
    return candidate, failures


anchor_time = "2026-09-09T05:00:00Z"
selected_run, failure_count = select_retry_state([[]], [], anchor_time)
if selected_run is not None or failure_count != 0:
    raise SystemExit(
        "dev-demo empty history must remain dispatchable: "
        f"candidate={selected_run!r}, failures={failure_count}"
    )

irrelevant_history = [
    {
        "id": run_id,
        "head_sha": head,
        "status": "completed",
        "conclusion": "failure",
        "created_at": "2026-09-09T05:10:00Z",
        "display_title": (
            f"Develop Dev Demo Environment destroy head-{head}"
            if run_id % 2
            else f"Develop Dev Demo Environment deploy head-{other_target}"
        ),
    }
    for run_id in range(200)
]
failed_exact_history = [
    {
        "id": 301,
        "head_sha": head,
        "status": "completed",
        "conclusion": "cancelled",
        "created_at": anchor_time,
        "display_title": expected_title,
    },
    {
        "id": 300,
        "head_sha": head,
        "status": "completed",
        "conclusion": "failure",
        "created_at": anchor_time,
        "display_title": expected_title,
    },
    {
        "id": 299,
        "head_sha": head,
        "status": "completed",
        "conclusion": "timed_out",
        "created_at": anchor_time,
        "display_title": expected_title,
    },
]
history_pages = [
    irrelevant_history[:100],
    irrelevant_history[100:],
    failed_exact_history,
]
selected_run, failure_count = select_retry_state(history_pages, [], anchor_time)
if selected_run != failed_exact_history[0] or failure_count != 3:
    raise SystemExit(
        "dev-demo pagination allowed 200 later destroy/other-target runs to reset "
        f"the exact-head budget: candidate={selected_run!r}, failures={failure_count}"
    )

newer_completed_failure = {
    "id": 401,
    "head_sha": head,
    "status": "completed",
    "conclusion": "failure",
    "created_at": "2026-09-09T05:10:00Z",
    "display_title": expected_title,
}
older_active_rerun = {
    "id": 301,
    "head_sha": head,
    "status": "in_progress",
    "conclusion": None,
    "created_at": anchor_time,
    "display_title": expected_title,
}
selected_run, failure_count = select_retry_state(
    [[newer_completed_failure]], [[older_active_rerun]], anchor_time
)
if selected_run != older_active_rerun or failure_count != 0:
    raise SystemExit(
        "dev-demo selection did not prefer an older-record active re-run over newer "
        f"completed history: candidate={selected_run!r}, failures={failure_count}"
    )

bounded_no_history = [
    [
        {
            "id": 500 + run_id,
            "head_sha": head,
            "status": "completed",
            "conclusion": "failure",
            "created_at": "2026-09-09T05:10:00Z",
            "display_title": f"Develop Dev Demo Environment destroy head-{head}",
        }
        for run_id in range(100)
    ],
    [
        {
            "id": 499,
            "head_sha": other_target,
            "status": "completed",
            "conclusion": "failure",
            "created_at": "2026-09-09T04:59:59Z",
            "display_title": expected_title,
        }
    ],
]
selected_run, failure_count = select_retry_state(
    bounded_no_history, [], anchor_time
)
if selected_run is not None or failure_count != 0:
    raise SystemExit(
        "dev-demo no-history traversal did not stop safely at the develop push anchor: "
        f"candidate={selected_run!r}, failures={failure_count}"
    )


def bootstrap_history(
    pages: list[list[dict[str, object]]], max_pages: int = 10
):
    oldest = None
    candidate = None
    failures = 0
    for page in pages[:max_pages]:
        exact_runs = [
            run
            for run in page
            if run.get("head_sha") == head
            and run.get("display_title") == expected_title
        ]
        if candidate is None and exact_runs:
            candidate = exact_runs[0]
        failures += sum(
            run.get("status") == "completed"
            and run.get("conclusion") != "success"
            for run in exact_runs
        )
        if exact_runs:
            oldest = exact_runs[-1]["created_at"]
        if candidate is not None and (
            candidate.get("status") != "completed"
            or candidate.get("conclusion") == "success"
            or failures >= 3
        ):
            return oldest
        if len(page) < 100:
            return oldest
    raise RuntimeError(
        f"no decisive exact deploy history within {max_pages} pages"
    )


bootstrap_exact_success = {
    "id": 601,
    "head_sha": head,
    "status": "completed",
    "conclusion": "success",
    "created_at": "2026-09-09T05:20:00Z",
    "display_title": expected_title,
}
bootstrap_anchor = bootstrap_history([[bootstrap_exact_success]])
if bootstrap_anchor != "2026-09-09T05:20:00Z":
    raise SystemExit(
        f"bounded exact bootstrap selected the wrong timestamp: {bootstrap_anchor}"
    )

if bootstrap_history([[]]) is not None:
    raise SystemExit("empty retained history did not prove zero exact-target attempts")

full_irrelevant_page = irrelevant_history[:100]
short_final_pages = [full_irrelevant_page, irrelevant_history[100:101]]
if bootstrap_history(short_final_pages) is not None:
    raise SystemExit(
        "short final retained-history page did not prove zero exact-target attempts"
    )

full_pages = [
    [
        {
            "id": page_number * 100 + run_number,
            "head_sha": other_target,
            "status": "completed",
            "conclusion": "failure",
            "created_at": "2026-09-09T05:10:00Z",
            "display_title": expected_title,
        }
        for run_number in range(100)
    ]
    for page_number in range(10)
]
try:
    bootstrap_history(full_pages)
except RuntimeError:
    pass
else:
    raise SystemExit("bounded bootstrap accepted unrelated history at its page cap")

bootstrap_failures = failed_exact_history + irrelevant_history[:97]
bootstrap_anchor = bootstrap_history([bootstrap_failures])
if bootstrap_anchor != anchor_time:
    raise SystemExit(
        f"bounded bootstrap did not accept a complete retry budget: {bootstrap_anchor}"
    )
PY

# Execute the exact Helm and deployed-head workflow run blocks with strict
# command stubs. The static `if`/ordering assertions above establish which
# block GitHub selects; these fixtures prove the selected blocks preserve the
# required command order and mutation boundary.
record_deployed_head_step="$fixture_dir/record-deployed-head-step.sh"
deploy_release_step="$ROOT_DIR/dev-tools/hosted/dev-demo/deploy-staged-dev-demo.sh"
python3 - "$workflow" >"$record_deployed_head_step" <<'PY'
import sys
from pathlib import Path

import yaml

workflow = yaml.safe_load(Path(sys.argv[1]).read_text(encoding="utf-8"))
steps = workflow["jobs"]["dev-demo-deploy"]["steps"]
print(
    next(
        step["run"]
        for step in steps
        if step.get("name") == "Record exact deployed dev-demo head"
    )
)
PY

deployment_stub_dir="$fixture_dir/deployment-evidence-stubs"
mkdir -p "$deployment_stub_dir"
deployment_values_path="$fixture_dir/deployment-values.yaml"
printf 'previewStack:\n  services:\n    - name: world-management-service\n    - name: game-design-service\n    - name: game-logic-service\n' >"$deployment_values_path"
cat >"$deployment_stub_dir/helm" <<'SH'
#!/usr/bin/env bash
set -euo pipefail

actual=("$@")
invocation="$(grep -c '^helm-start$' "${TEST_DEPLOYMENT_LOG:?}" || true)"
if [[ "$invocation" == 0 ]]; then
  expected=(
    upgrade --install dev k8s/helm/firemud
    -f "${TEST_RENDERED_VALUES_PATH:?}"
    --set "previewStack.services[${TEST_GAME_DESIGN_INDEX:?}].replicaCount=0"
    --namespace dev
    --wait
    --timeout 15m
  )
elif [[ "$invocation" == 1 ]]; then
  expected=(
    upgrade --install dev k8s/helm/firemud
    -f "${TEST_RENDERED_VALUES_PATH:?}"
    --namespace dev
    --wait
    --timeout 15m
  )
else
  exit 1
fi
[[ $# -eq ${#expected[@]} ]]
for index in "${!expected[@]}"; do
  [[ "${actual[$index]}" == "${expected[$index]}" ]]
done
printf 'helm-start\n' >>"${TEST_DEPLOYMENT_LOG:?}"
if [[ ( "${TEST_HELM_RESULT:?}" == failure || "$TEST_HELM_RESULT" == first-install-failure ) && "$invocation" == 0 ]]; then
  rm -f "${TEST_DEPLOYMENT_STATE:?}/service-closed"
  if [[ "$TEST_HELM_RESULT" == first-install-failure ]]; then
    : >"${TEST_DEPLOYMENT_STATE:?}/service-created"
  fi
  printf 'helm-failure\n' >>"$TEST_DEPLOYMENT_LOG"
  exit 42
fi
[[ "$TEST_HELM_RESULT" == success || "$TEST_HELM_RESULT" == quiescence-failure ||
  "$TEST_HELM_RESULT" == first-install || "$TEST_HELM_RESULT" == terminal-pods ||
  "$TEST_HELM_RESULT" == preclosed-service || "$TEST_HELM_RESULT" == restore-selector-quiesced ]]
if [[ "$invocation" == 0 ]]; then
  rm -f "${TEST_DEPLOYMENT_STATE:?}/service-closed"
  if [[ "${TEST_DEPLOYMENT_SCENARIO:?}" == first-install ||
    "${TEST_DEPLOYMENT_SCENARIO:?}" == first-install-failure ]]; then
    : >"${TEST_DEPLOYMENT_STATE:?}/service-created"
  fi
elif [[ "$TEST_HELM_RESULT" != restore-selector-quiesced ]]; then
  rm -f "${TEST_DEPLOYMENT_STATE:?}/service-closed"
fi
printf 'helm-success\n' >>"$TEST_DEPLOYMENT_LOG"
SH
cat >"$deployment_stub_dir/kubectl" <<'SH'
#!/usr/bin/env bash
set -euo pipefail

if [[ "${TEST_DEPLOYMENT_SCENARIO:-}" == writer-returned ]]; then
  if [[ "$#" == 7 && "$1" == --request-timeout=10s && "$2" == -n && "$3" == dev &&
    "$4" == get && "$5" == hpa && "$6" == -o && "$7" == json ]]; then
    [[ -e "${TEST_DEPLOYMENT_STATE:?}/scaled" ]]
    printf 'late-writer-hpa-readback\n' >>"${TEST_DEPLOYMENT_LOG:?}"
    printf '{"kind":"HorizontalPodAutoscalerList","items":[]}\n'
    exit 0
  elif [[ "$#" == 9 && "$1" == --request-timeout=10s && "$2" == -n && "$3" == dev &&
    "$4" == get && "$5" == deployment && "$6" == account-service &&
    "$7" == --ignore-not-found && "$8" == -o && "$9" == json ]]; then
    printf 'late-account-writer-returned\n' >>"${TEST_DEPLOYMENT_LOG:?}"
    printf '{"kind":"Deployment","metadata":{"name":"account-service","generation":2},"spec":{"replicas":1},"status":{"observedGeneration":2}}\n'
    exit 0
  fi
fi
if [[ "$1" == -n && "$3" == get && "$4" == service ]]; then
  if [[ "${TEST_DEPLOYMENT_SCENARIO:?}" == first-install ||
    "${TEST_DEPLOYMENT_SCENARIO:?}" == leftover-deployment ||
    "${TEST_DEPLOYMENT_SCENARIO:?}" == leftover-pod ||
    "${TEST_DEPLOYMENT_SCENARIO:?}" == first-install-failure ]] &&
    [[ ! -e "${TEST_DEPLOYMENT_STATE:?}/service-created" ]]; then
    printf 'service-absent\n' >>"${TEST_DEPLOYMENT_LOG:?}"
    exit 0
  fi
  if [[ "${TEST_DEPLOYMENT_SCENARIO:?}" == partial-service ]]; then
    if [[ -e "${TEST_DEPLOYMENT_STATE:?}/service-closed" ]]; then
      printf 'service-closed-readback\n' >>"${TEST_DEPLOYMENT_LOG:?}"
      printf '{"kind":"Service","metadata":{"name":"game-design-service"},"spec":{"selector":{"app":"firemud-game-design-migration-quiesced"}}}\n'
      exit 0
    fi
    printf 'service-partial-readback\n' >>"${TEST_DEPLOYMENT_LOG:?}"
    printf '{"kind":"Service","metadata":{"name":"game-design-service"},"spec":{"selector":{"app":"unexpected"}}}\n'
    exit 0
  fi
  if [[ -e "${TEST_DEPLOYMENT_STATE:?}/service-closed" ]]; then
    printf 'service-closed-readback\n' >>"${TEST_DEPLOYMENT_LOG:?}"
    printf '{"kind":"Service","metadata":{"name":"game-design-service"},"spec":{"selector":{"app":"firemud-game-design-migration-quiesced"}}}\n'
  else
    printf 'service-canonical-readback\n' >>"${TEST_DEPLOYMENT_LOG:?}"
    printf '{"kind":"Service","metadata":{"name":"game-design-service"},"spec":{"selector":{"app":"game-design-service"}}}\n'
  fi
  exit 0
fi
if [[ "$1" == -n && "$3" == get && "$4" == hpa ]]; then
  printf 'hpa-empty\n' >>"${TEST_DEPLOYMENT_LOG:?}"
  printf '{"kind":"HorizontalPodAutoscalerList","items":[]}\n'
  exit 0
fi
if [[ "$1" == -n && "$3" == get && "$4" == pods ]]; then
  if [[ "${TEST_DEPLOYMENT_SCENARIO:?}" == first-install ]]; then
    printf 'pods-empty\n' >>"${TEST_DEPLOYMENT_LOG:?}"
    printf '{"kind":"PodList","items":[]}\n'
  elif [[ "${TEST_DEPLOYMENT_SCENARIO:?}" == leftover-pod ]]; then
    printf 'pods-leftover-game-design\n' >>"${TEST_DEPLOYMENT_LOG:?}"
    printf '{"kind":"PodList","items":[{"metadata":{"labels":{"app":"other"}},"spec":{"containers":[{"name":"other","image":"registry/game-design-service:old"}]}}]}\n'
  elif [[ "${TEST_DEPLOYMENT_SCENARIO:?}" == terminal-pods ]]; then
    printf 'pods-terminal-game-design\n' >>"${TEST_DEPLOYMENT_LOG:?}"
    printf '{"kind":"PodList","items":[{"metadata":{"labels":{"app":"other"}},"spec":{"containers":[{"name":"other","image":"registry/game-design-service:old"}]},"status":{"phase":"Succeeded"}},{"metadata":{"labels":{"app":"game-design-service"}},"spec":{"containers":[{"name":"game-design-service","image":"game-design-service:old"}]},"status":{"phase":"Failed"}}]}\n'
  elif [[ "${TEST_DEPLOYMENT_SCENARIO:?}" == first-install ||
    "${TEST_DEPLOYMENT_SCENARIO:?}" == first-install-failure ||
    "${TEST_DEPLOYMENT_SCENARIO:?}" == leftover-deployment ]]; then
    printf 'pods-empty\n' >>"${TEST_DEPLOYMENT_LOG:?}"
    printf '{"kind":"PodList","items":[]}\n'
  elif [[ -e "${TEST_DEPLOYMENT_STATE:?}/scaled" ]]; then
    printf 'pods-empty\n' >>"${TEST_DEPLOYMENT_LOG:?}"
    printf '{"kind":"PodList","items":[]}\n'
  else
    printf 'pods-old-game-design\n' >>"${TEST_DEPLOYMENT_LOG:?}"
    printf '{"kind":"PodList","items":[{"metadata":{"labels":{"app":"game-design-service"}},"spec":{"containers":[{"name":"game-design-service","image":"game-design-service:old"}]}}]}\n'
  fi
  exit 0
fi
if [[ "$1" == -n && "$3" == get && "$4" == deployment ]]; then
  if [[ "${TEST_DEPLOYMENT_SCENARIO:?}" == first-install ||
    "${TEST_DEPLOYMENT_SCENARIO:?}" == first-install-failure ||
    "${TEST_DEPLOYMENT_SCENARIO:?}" == leftover-pod ]]; then
    printf 'deployment-absent\n' >>"${TEST_DEPLOYMENT_LOG:?}"
    exit 0
  fi
  if [[ "${TEST_DEPLOYMENT_SCENARIO:?}" == leftover-deployment ]]; then
    printf 'deployment-leftover\n' >>"${TEST_DEPLOYMENT_LOG:?}"
    printf '{"kind":"Deployment","metadata":{"name":"game-design-service"},"spec":{"replicas":1}}\n'
    exit 0
  fi
  printf 'deployment-zero-readback\n' >>"${TEST_DEPLOYMENT_LOG:?}"
  printf '{"kind":"Deployment","metadata":{"name":"game-design-service"},"spec":{"replicas":0}}\n'
  exit 0
fi
if [[ "$1" == -n && "$3" == patch && "$4" == service ]]; then
  [[ "$5" == game-design-service ]]
  if [[ -e "${TEST_DEPLOYMENT_STATE:?}/service-closed" ]]; then
    printf 'service-reclosed\n' >>"${TEST_DEPLOYMENT_LOG:?}"
  else
    printf 'service-closed\n' >>"${TEST_DEPLOYMENT_LOG:?}"
  fi
  : >"${TEST_DEPLOYMENT_STATE:?}/service-closed"
  exit 0
fi
if [[ "$1" == -n && "$3" == scale && "$4" == deployment/game-design-service ]]; then
  [[ "$5" == --replicas=0 ]]
  printf 'deployment-scaled-zero\n' >>"${TEST_DEPLOYMENT_LOG:?}"
  : >"${TEST_DEPLOYMENT_STATE:?}/scaled"
  exit 0
fi
if [[ "$1" == -n && "$3" == get && "$4" == endpointslices.discovery.k8s.io ]]; then
  if [[ "${TEST_DEPLOYMENT_SCENARIO:?}" == first-install ]]; then
    printf 'endpoints-empty\n' >>"${TEST_DEPLOYMENT_LOG:?}"
    printf '{"kind":"EndpointSliceList","items":[]}\n'
  elif [[ "${TEST_HELM_RESULT:?}" == quiescence-failure ]]; then
    printf 'endpoints-invalid\n' >>"${TEST_DEPLOYMENT_LOG:?}"
    printf '{"kind":"InvalidEndpointSliceList","items":[]}\n'
  else
    printf 'endpoints-empty\n' >>"${TEST_DEPLOYMENT_LOG:?}"
    printf '{"kind":"EndpointSliceList","items":[]}\n'
  fi
  exit 0
fi
if [[ "$*" == '--request-timeout=10s get namespace dev -o json' ]]; then
  jq -n --arg head "${TEST_EXPECTED_HEAD:?}" --arg base "${TEST_BASE_SHA:?}" '
    {kind:"Namespace", metadata:{name:"dev", uid:"fresh-namespace", resourceVersion:"7",
      labels:{"firemud.dev/dev-demo":"true", "firemud.dev/environment-class":"dev-demo-cluster"},
      annotations:{"firemud.dev/requested-dev-demo-head-sha":$head,
        "firemud.dev/pending-dev-demo-deployment":("123:2:" + $base + ":" + $head)}}}'
  exit 0
fi
[[ "$*" == "--request-timeout=10s annotate namespace dev --resource-version=7 firemud.dev/last-dev-demo-head-sha=${TEST_EXPECTED_HEAD:?} firemud.dev/pending-dev-demo-bootstrap=123:2:${TEST_BASE_SHA:?}:${TEST_EXPECTED_HEAD}:dev-demo-smoke-bootstrap-123-2 firemud.dev/pending-dev-demo-deployment- --overwrite" ]]
printf 'kubectl-deployed-head=%s\n' "$6" >>"${TEST_DEPLOYMENT_LOG:?}"
SH
chmod +x "$deployment_stub_dir/helm" "$deployment_stub_dir/kubectl"

run_deployment_evidence_fixture() {
  local scenario="$1"
  local deployment_log="$fixture_dir/deployment-${scenario}.log"
  local github_env="$fixture_dir/deployment-${scenario}.env"
  local head_sha="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
  local base_sha="bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
  local deploy_status
  local deploy_script="$deploy_release_step"

  : >"$deployment_log"
  local deployment_state="$fixture_dir/deployment-${scenario}.state"
  rm -rf "$deployment_state"
  mkdir -p "$deployment_state"
  if [[ "$scenario" == preclosed-service ]]; then
    : >"$deployment_state/service-closed"
  fi
  : >"$github_env"
  local retained=false
  [[ "$scenario" != writer-returned ]] || retained=true

  set +e
  (
    cd "$ROOT_DIR"
    env \
      PATH="$deployment_stub_dir:$PATH" \
      GITHUB_ENV="$github_env" \
      TEST_DEPLOYMENT_LOG="$deployment_log" \
      TEST_DEPLOYMENT_STATE="$deployment_state" \
      TEST_DEPLOYMENT_SCENARIO="$scenario" \
      RETAINED_ACTIVATION="$retained" \
      TEST_RENDERED_VALUES_PATH="$deployment_values_path" \
      TEST_GAME_DESIGN_INDEX=1 \
      TEST_HELM_RESULT="$scenario" \
      bash "$deploy_script" dev dev "$deployment_values_path"
  )
  deploy_status=$?
  set -e

  if [[ "$deploy_status" -eq 0 ]]; then
    (
      cd "$ROOT_DIR"
      env \
        PATH="$deployment_stub_dir:$PATH" \
        RUNTIME_NAMESPACE=dev \
        HEAD_SHA="$head_sha" \
        DEPLOYED_BASE_SHA="$base_sha" \
        NAMESPACE_UID=fresh-namespace \
        RETAINED_ACTIVATION=false \
        GITHUB_RUN_ID=123 \
        GITHUB_RUN_ATTEMPT=2 \
        GITHUB_OUTPUT="$fixture_dir/deployment-${scenario}.output" \
        TEST_DEPLOYMENT_LOG="$deployment_log" \
        TEST_EXPECTED_HEAD="$head_sha" \
        TEST_BASE_SHA="$base_sha" \
        bash "$record_deployed_head_step"
    )
  fi

  if [[ "$scenario" == writer-returned ]]; then
    [[ "$deploy_status" -ne 0 ]]
    grep -Fxq 'late-writer-hpa-readback' "$deployment_log"
    grep -Fxq 'late-account-writer-returned' "$deployment_log"
    if grep -Eq '^helm-start$|^kubectl-deployed-head=' "$deployment_log"; then
      echo "a writer returned after Game Design drain and the retained rollout still started" >&2
      exit 1
    fi
    return
  fi

  if [[ "$scenario" == failure ]]; then
    [[ "$deploy_status" -eq 42 ]]
    mapfile -t actual <"$deployment_log"
    [[ "${actual[*]}" == "service-canonical-readback pods-old-game-design hpa-empty service-closed service-closed-readback endpoints-empty deployment-zero-readback pods-old-game-design deployment-scaled-zero deployment-zero-readback pods-empty helm-start helm-failure service-canonical-readback pods-empty service-closed service-closed-readback" ]] || {
      printf 'failure fixture log: %s\n' "${actual[*]}" >&2
      exit 1
    }
    if grep -q '^kubectl-deployed-head=' "$deployment_log"; then
      echo "failed Helm attempt recorded deployed-head evidence" >&2
      exit 1
    fi
    return
  fi

  if [[ "$scenario" == quiescence-failure ]]; then
    [[ "$deploy_status" -ne 0 ]]
    mapfile -t actual <"$deployment_log"
    [[ "${actual[*]}" == "service-canonical-readback pods-old-game-design hpa-empty service-closed service-closed-readback endpoints-invalid service-closed-readback pods-old-game-design service-closed-readback" ]] || {
      printf 'quiescence fixture log: %s\n' "${actual[*]}" >&2
      exit 1
    }
    if grep -q '^kubectl-deployed-head=' "$deployment_log"; then
      echo "uncertain Game Design quiescence recorded deployed-head evidence" >&2
      exit 1
    fi
    return
  fi

  if [[ "$scenario" == restore-selector-quiesced ]]; then
    [[ "$deploy_status" -ne 0 ]]
    mapfile -t actual <"$deployment_log"
    [[ "${actual[*]}" == "service-canonical-readback pods-old-game-design hpa-empty service-closed service-closed-readback endpoints-empty deployment-zero-readback pods-old-game-design deployment-scaled-zero deployment-zero-readback pods-empty helm-start helm-success service-closed service-closed-readback helm-start helm-success service-closed-readback service-closed-readback pods-empty service-closed-readback" ]] || {
      printf 'restore-selector-quiesced fixture log: %s\n' "${actual[*]}" >&2
      exit 1
    }
    if grep -q '^kubectl-deployed-head=' "$deployment_log"; then
      echo "quiesced Game Design selector after restore recorded deployed-head evidence" >&2
      exit 1
    fi
    return
  fi

  if [[ "$scenario" == first-install-failure ]]; then
    [[ "$deploy_status" -eq 42 ]]
    mapfile -t actual <"$deployment_log"
    [[ "${actual[*]}" == "service-absent pods-empty deployment-absent endpoints-empty hpa-empty deployment-absent pods-empty helm-start helm-failure service-canonical-readback pods-empty service-closed service-closed-readback" ]]
    if grep -q '^kubectl-deployed-head=' "$deployment_log"; then
      echo "failed first-install Helm attempt recorded deployed-head evidence" >&2
      exit 1
    fi
    return
  fi

  if [[ "$scenario" == first-install ]]; then
    [[ "$deploy_status" -eq 0 ]]
    mapfile -t actual <"$deployment_log"
    [[ "${actual[*]}" == "service-absent pods-empty deployment-absent endpoints-empty hpa-empty deployment-absent pods-empty helm-start helm-success service-closed service-closed-readback helm-start helm-success service-canonical-readback kubectl-deployed-head=firemud.dev/last-dev-demo-head-sha=${head_sha}" ]]
    return
  fi

  if [[ "$scenario" == leftover-deployment || "$scenario" == leftover-pod || "$scenario" == partial-service ]]; then
    [[ "$deploy_status" -ne 0 ]]
    mapfile -t actual <"$deployment_log"
    case "$scenario" in
      leftover-deployment)
        [[ "${actual[*]}" == "service-absent pods-empty deployment-leftover endpoints-empty" ]]
        ;;
      leftover-pod)
        [[ "${actual[*]}" == "service-absent pods-leftover-game-design deployment-absent endpoints-empty" ]]
        ;;
      partial-service)
        [[ "${actual[*]}" == "service-partial-readback pods-old-game-design service-partial-readback pods-old-game-design service-closed service-closed-readback" ]]
        ;;
    esac
    if grep -q '^helm-start$' "$deployment_log"; then
      echo "partial Game Design state reached Helm deployment" >&2
      exit 1
    fi
    return
  fi

  [[ ( "$scenario" == success || "$scenario" == terminal-pods || "$scenario" == preclosed-service ) && "$deploy_status" -eq 0 ]]
  mapfile -t actual <"$deployment_log"
  if [[ "$scenario" == terminal-pods ]]; then
    [[ "${actual[*]}" == "service-canonical-readback pods-terminal-game-design hpa-empty service-closed service-closed-readback endpoints-empty deployment-zero-readback pods-terminal-game-design helm-start helm-success service-closed service-closed-readback helm-start helm-success service-canonical-readback kubectl-deployed-head=firemud.dev/last-dev-demo-head-sha=${head_sha}" ]]
  elif [[ "$scenario" == preclosed-service ]]; then
    [[ "${actual[*]}" == "service-closed-readback pods-old-game-design hpa-empty service-closed-readback endpoints-empty deployment-zero-readback pods-old-game-design deployment-scaled-zero deployment-zero-readback pods-empty helm-start helm-success service-closed service-closed-readback helm-start helm-success service-canonical-readback kubectl-deployed-head=firemud.dev/last-dev-demo-head-sha=${head_sha}" ]]
  else
    [[ "${actual[*]}" == "service-canonical-readback pods-old-game-design hpa-empty service-closed service-closed-readback endpoints-empty deployment-zero-readback pods-old-game-design deployment-scaled-zero deployment-zero-readback pods-empty helm-start helm-success service-closed service-closed-readback helm-start helm-success service-canonical-readback kubectl-deployed-head=firemud.dev/last-dev-demo-head-sha=${head_sha}" ]]
  fi
  grep -Fxq 'DEV_DEMO_STAGE=deploy' "$github_env"
}

run_deployment_evidence_fixture failure
run_deployment_evidence_fixture writer-returned
run_deployment_evidence_fixture quiescence-failure
run_deployment_evidence_fixture first-install
run_deployment_evidence_fixture first-install-failure
run_deployment_evidence_fixture leftover-deployment
run_deployment_evidence_fixture leftover-pod
run_deployment_evidence_fixture partial-service
run_deployment_evidence_fixture success
run_deployment_evidence_fixture restore-selector-quiesced
run_deployment_evidence_fixture terminal-pods
run_deployment_evidence_fixture preclosed-service

# Execute the Ready waiter against strict bounded Kubernetes fixtures so each
# requested/deployed head component and the complete projection evidence are
# behaviorally required, rather than merely present as source fragments.
waiter_stub_dir="$fixture_dir/waiter-stubs"
mkdir -p "$waiter_stub_dir"

cat >"$waiter_stub_dir/sleep" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
[[ $# -eq 1 && "$1" == 5 ]]
if [[ "${TEST_EXIT_AFTER_FIRST_REJECTION:-}" == true ]]; then
  exit 1
fi
/bin/sleep 0.05
SH

cat >"$waiter_stub_dir/kubectl" <<'SH'
#!/usr/bin/env bash
set -euo pipefail

if [[ $# -eq 6 && "$1" == get && "$2" == namespace && ( "$3" == dev || "$3" == pr-42 ) && "$4" == --ignore-not-found && "$5" == -o && "$6" == json ]]; then
  if [[ "$3" == dev ]]; then
    requested_annotation="firemud.dev/requested-dev-demo-head-sha"
    deployed_annotation="firemud.dev/last-dev-demo-head-sha"
    telnet_annotation="firemud.dev/last-dev-demo-telnet-port"
  else
    requested_annotation="firemud.dev/requested-preview-head-sha"
    deployed_annotation="firemud.dev/last-preview-head-sha"
    telnet_annotation="firemud.dev/last-preview-telnet-port"
  fi
  "$REAL_JQ" -cn \
    --arg requested "${FAKE_NAMESPACE_REQUESTED_HEAD:?}" \
    --arg deployed "${FAKE_NAMESPACE_DEPLOYED_HEAD:?}" \
    --arg telnet_port "${FAKE_NAMESPACE_TELNET_PORT:?}" \
    --arg requested_annotation "$requested_annotation" \
    --arg deployed_annotation "$deployed_annotation" \
    --arg telnet_annotation "$telnet_annotation" '
      {metadata:{uid:"runtime-uid",labels:{"firemud.dev/preview-exposure-mode":"public"},annotations:{}}}
      | if $requested == "__missing__" then .
        else .metadata.annotations[$requested_annotation] = $requested end
      | if $deployed == "__missing__" then .
        else .metadata.annotations[$deployed_annotation] = $deployed end
      | .metadata.annotations[$telnet_annotation] = $telnet_port
    '
  exit 0
fi

if [[ $# -eq 8 && "$1" == -n && "$2" == firemud-system && "$3" == get && "$4" == hostedenvironmentidentity && ( "$5" == dev-demo || "$5" == pr-42 ) && "$6" == --ignore-not-found && "$7" == -o && "$8" == json ]]; then
  revision="sha256:$(printf 'a%.0s' {1..64})"
  grpc_revision="$revision"
  if [[ "${FAKE_MISSING_ROLE:-}" == grpc ]]; then
    grpc_revision=""
  fi
  "$REAL_JQ" -cn \
    --arg requested "${FAKE_REQUESTED_HEAD:?}" \
    --arg deployed "${FAKE_DEPLOYED_HEAD:?}" \
    --arg profile_uid "${FAKE_PROFILE_UID:?}" \
    --arg ready_generation "${FAKE_READY_GENERATION:-7}" \
    --argjson telnet_port "${FAKE_PROFILE_TELNET_PORT:?}" \
    --arg revision "$revision" \
    --arg grpc_revision "$grpc_revision" '
      ($ready_generation | tonumber? // null) as $parsed_ready_generation
      | {
        metadata:{generation:7},
        status:{
          observedGeneration:7,
          phase:"Ready",
          conditions:[
            ({type:"Ready",status:"True",reason:"Reconciled",message:"served"}
             | if $parsed_ready_generation == null then .
               else .observedGeneration = $parsed_ready_generation
               end)
          ],
          profile:{runtimeNamespaceUid:$profile_uid,exposureMode:"public",telnetPort:$telnet_port},
          ingress:{revision:$revision},
          telnet:{revision:$revision},
          gatewayInternalWs:{revision:$revision},
          tcpProxyBridge:{revision:$revision},
          grpc:{revision:$grpc_revision}
        }
      }
      | if $requested == "__missing__" then .
        else .status.profile.requestedHeadSha = $requested end
      | if $deployed == "__missing__" then .
        else .status.profile.deployedHeadSha = $deployed end
    '
  exit 0
fi

printf 'unexpected kubectl invocation: %q' "$1" >&2
printf ' %q' "${@:2}" >&2
printf '\n' >&2
exit 2
SH
chmod +x "$waiter_stub_dir/kubectl" "$waiter_stub_dir/sleep"

expected_waiter_head="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
mismatched_waiter_head="bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"

assert_waiter_rejects() {
  local name="$1"
  local namespace_requested_head="$2"
  local namespace_deployed_head="$3"
  local requested_head="$4"
  local deployed_head="$5"
  local profile_uid="$6"
  local missing_role="$7"
  local expected_message="$8"
  local namespace_telnet_port="${9:-32016}"
  local profile_telnet_port="${10:-$namespace_telnet_port}"
  local ready_generation="${11:-7}"
  local output="$fixture_dir/waiter-${name}.out"
  local actual_status

  set +e
  PATH="$waiter_stub_dir:$PATH" \
    REAL_JQ="$real_jq" \
    FAKE_NAMESPACE_REQUESTED_HEAD="$namespace_requested_head" \
    FAKE_NAMESPACE_DEPLOYED_HEAD="$namespace_deployed_head" \
    FAKE_NAMESPACE_TELNET_PORT="$namespace_telnet_port" \
    FAKE_REQUESTED_HEAD="$requested_head" \
    FAKE_DEPLOYED_HEAD="$deployed_head" \
    FAKE_PROFILE_UID="$profile_uid" \
    FAKE_PROFILE_TELNET_PORT="$profile_telnet_port" \
    FAKE_READY_GENERATION="$ready_generation" \
    FAKE_MISSING_ROLE="$missing_role" \
    TEST_EXIT_AFTER_FIRST_REJECTION=true \
    bash "$waiter" dev-demo "$expected_waiter_head" dev 30 >"$output" 2>&1
  actual_status=$?
  set -e

  if [[ "$actual_status" -eq 0 ]]; then
    echo "waiter accepted invalid Ready fixture: ${name}" >&2
    cat "$output" >&2
    exit 1
  fi
  grep -Fq -- "$expected_message" "$output" || {
    echo "waiter rejection ${name} lacked expected evidence: ${expected_message}" >&2
    cat "$output" >&2
    exit 1
  }
}

assert_waiter_rejects \
  namespace-requested-missing __missing__ "$expected_waiter_head" \
  "$expected_waiter_head" "$expected_waiter_head" runtime-uid "" \
  "Runtime namespace dev has no canonical requested head; observed missing."
assert_waiter_rejects \
  namespace-requested-mismatch "$mismatched_waiter_head" "$expected_waiter_head" \
  "$expected_waiter_head" "$expected_waiter_head" runtime-uid "" \
  "Runtime namespace dev requested head is stale; expected ${expected_waiter_head}, observed ${mismatched_waiter_head}."
assert_waiter_rejects \
  namespace-deployed-missing "$expected_waiter_head" __missing__ \
  "$expected_waiter_head" "$expected_waiter_head" runtime-uid "" \
  "Runtime namespace dev has no canonical deployed head; observed missing."
assert_waiter_rejects \
  namespace-deployed-mismatch "$expected_waiter_head" "$mismatched_waiter_head" \
  "$expected_waiter_head" "$expected_waiter_head" runtime-uid "" \
  "Runtime namespace dev deployed head is stale; expected ${expected_waiter_head}, observed ${mismatched_waiter_head}."
assert_waiter_rejects \
  requested-missing "$expected_waiter_head" "$expected_waiter_head" \
  __missing__ "$expected_waiter_head" runtime-uid "" \
  "requested head missing, deployed head ${expected_waiter_head}"
assert_waiter_rejects \
  requested-mismatch "$expected_waiter_head" "$expected_waiter_head" \
  "$mismatched_waiter_head" "$expected_waiter_head" runtime-uid "" \
  "requested head ${mismatched_waiter_head}, deployed head ${expected_waiter_head}"
assert_waiter_rejects \
  deployed-missing "$expected_waiter_head" "$expected_waiter_head" \
  "$expected_waiter_head" __missing__ runtime-uid "" \
  "requested head ${expected_waiter_head}, deployed head missing"
assert_waiter_rejects \
  deployed-mismatch "$expected_waiter_head" "$expected_waiter_head" \
  "$expected_waiter_head" "$mismatched_waiter_head" runtime-uid "" \
  "requested head ${expected_waiter_head}, deployed head ${mismatched_waiter_head}"
assert_waiter_rejects \
  namespace-uid-mismatch "$expected_waiter_head" "$expected_waiter_head" \
  "$expected_waiter_head" "$expected_waiter_head" other-runtime-uid "" \
  "namespace UID other-runtime-uid, requested head ${expected_waiter_head}"
assert_waiter_rejects \
  telnet-port-mismatch "$expected_waiter_head" "$expected_waiter_head" \
  "$expected_waiter_head" "$expected_waiter_head" runtime-uid "" \
  "Telnet port 32015; expected 32016" 32016 32015
assert_waiter_rejects \
  oversized-namespace-telnet-port "$expected_waiter_head" "$expected_waiter_head" \
  "$expected_waiter_head" "$expected_waiter_head" runtime-uid "" \
  "has no canonical Telnet port; observed 99999999999999999999" \
  99999999999999999999 32016
assert_waiter_rejects \
  projection-missing "$expected_waiter_head" "$expected_waiter_head" \
  "$expected_waiter_head" "$expected_waiter_head" runtime-uid grpc \
  "Ready identity has incomplete projected revisions"
assert_waiter_rejects \
  ready-condition-generation-missing "$expected_waiter_head" "$expected_waiter_head" \
  "$expected_waiter_head" "$expected_waiter_head" runtime-uid "" \
  "conditionObserved=missing" 32016 32016 __missing__
assert_waiter_rejects \
  ready-condition-generation-stale "$expected_waiter_head" "$expected_waiter_head" \
  "$expected_waiter_head" "$expected_waiter_head" runtime-uid "" \
  "conditionObserved=6" 32016 32016 6

waiter_success_output="$fixture_dir/waiter-success.out"
uppercase_waiter_head="${expected_waiter_head^^}"
PATH="$waiter_stub_dir:$PATH" \
  REAL_JQ="$real_jq" \
  FAKE_NAMESPACE_REQUESTED_HEAD="$uppercase_waiter_head" \
  FAKE_NAMESPACE_DEPLOYED_HEAD="$uppercase_waiter_head" \
  FAKE_NAMESPACE_TELNET_PORT=32016 \
  FAKE_REQUESTED_HEAD="$uppercase_waiter_head" \
  FAKE_DEPLOYED_HEAD="$uppercase_waiter_head" \
  FAKE_PROFILE_UID="runtime-uid" \
  FAKE_PROFILE_TELNET_PORT=32016 \
  FAKE_MISSING_ROLE="" \
  bash "$waiter" dev-demo "$expected_waiter_head" dev 30 >"$waiter_success_output"
for expected_line in \
  'identity=dev-demo' \
  'phase=Ready' \
  'observedGeneration=7' \
  'telnetPort=32016' \
  'ingressRevision=sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa' \
  'telnetRevision=sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa' \
  'gatewayInternalWsRevision=sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa' \
  'tcpProxyBridgeRevision=sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa' \
  'grpcRevision=sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa'; do
  grep -Fxq -- "$expected_line" "$waiter_success_output"
done

assert_preview_waiter_rejects() {
  local name="$1"
  local namespace_requested_head="$2"
  local namespace_deployed_head="$3"
  local expected_message="$4"
  local output="$fixture_dir/preview-waiter-${name}.out"
  local actual_status

  set +e
  PATH="$waiter_stub_dir:$PATH" \
    REAL_JQ="$real_jq" \
    FAKE_NAMESPACE_REQUESTED_HEAD="$namespace_requested_head" \
    FAKE_NAMESPACE_DEPLOYED_HEAD="$namespace_deployed_head" \
    FAKE_NAMESPACE_TELNET_PORT=32000 \
    FAKE_REQUESTED_HEAD="$expected_waiter_head" \
    FAKE_DEPLOYED_HEAD="$expected_waiter_head" \
    FAKE_PROFILE_UID="runtime-uid" \
    FAKE_PROFILE_TELNET_PORT=32000 \
    FAKE_MISSING_ROLE="" \
    TEST_EXIT_AFTER_FIRST_REJECTION=true \
    bash "$waiter" pr-42 "$expected_waiter_head" pr-42 30 >"$output" 2>&1
  actual_status=$?
  set -e

  if [[ "$actual_status" -eq 0 ]]; then
    echo "preview waiter accepted invalid namespace heads: ${name}" >&2
    cat "$output" >&2
    exit 1
  fi
  grep -Fq -- "$expected_message" "$output"
}

assert_preview_waiter_rejects \
  requested-missing __missing__ "$expected_waiter_head" \
  "Runtime namespace pr-42 has no canonical requested head; observed missing."
assert_preview_waiter_rejects \
  deployed-missing "$expected_waiter_head" __missing__ \
  "Runtime namespace pr-42 has no canonical deployed head; observed missing."

preview_waiter_success_output="$fixture_dir/preview-waiter-success.out"
PATH="$waiter_stub_dir:$PATH" \
  REAL_JQ="$real_jq" \
  FAKE_NAMESPACE_REQUESTED_HEAD="$uppercase_waiter_head" \
  FAKE_NAMESPACE_DEPLOYED_HEAD="$uppercase_waiter_head" \
  FAKE_NAMESPACE_TELNET_PORT=32000 \
  FAKE_REQUESTED_HEAD="$uppercase_waiter_head" \
  FAKE_DEPLOYED_HEAD="$uppercase_waiter_head" \
  FAKE_PROFILE_UID="runtime-uid" \
  FAKE_PROFILE_TELNET_PORT=32000 \
  FAKE_MISSING_ROLE="" \
  bash "$waiter" pr-42 "$expected_waiter_head" pr-42 30 >"$preview_waiter_success_output"
grep -Fxq -- "identity=pr-42" "$preview_waiter_success_output"
grep -Fxq -- "telnetPort=32000" "$preview_waiter_success_output"

# Execute the exact reconciler workflow step against deterministic GitHub and
# Kubernetes command fixtures. The reference model above keeps the cases easy
# to read; this harness makes those cases discriminating against shell/JQ drift.
[[ -x "$reconcile_step" ]] || {
  echo "$reconcile_step must be executable" >&2
  exit 1
}

stub_dir="$fixture_dir/reconcile-stubs"
mkdir -p "$stub_dir"

cat >"$stub_dir/kubectl" <<'SH'
#!/usr/bin/env bash
set -euo pipefail

declare -a positional=()
ignore_not_found=false
output_format=""
while (($# > 0)); do
  case "$1" in
    --ignore-not-found)
      [[ "$ignore_not_found" == false ]] || exit 2
      ignore_not_found=true
      shift
      ;;
    -o)
      [[ -z "$output_format" && $# -ge 2 ]] || exit 2
      output_format="$2"
      shift 2
      ;;
    *)
      positional+=("$1")
      shift
      ;;
  esac
done

expected_last_jsonpath='jsonpath={.metadata.annotations.firemud\.dev/last-dev-demo-head-sha}'
expected_requested_jsonpath='jsonpath={.metadata.annotations.firemud\.dev/requested-dev-demo-head-sha}'
if [[ "${positional[*]}" == "annotate namespace dev firemud.dev/requested-dev-demo-head-sha=${TEST_HEAD_SHA:?} --overwrite" \
  && "$ignore_not_found" == false && -z "$output_format" ]]; then
  : >"${TEST_REPAIR_MARKER:?}"
  exit 0
fi
if [[ "${positional[*]}" != "get namespace dev" \
  || "$ignore_not_found" != true \
  || ("$output_format" != "$expected_last_jsonpath" \
    && "$output_format" != "$expected_requested_jsonpath") ]]; then
  echo "unexpected kubectl Namespace annotation lookup" >&2
  exit 2
fi
# The runtime Namespace is absent or has no annotation unless a fixture
# explicitly supplies the corresponding test value.
if [[ "$output_format" == "$expected_last_jsonpath" ]]; then
  if [[ -e "${TEST_LAST_LOOKUP_MARKER:?}" ]]; then
    printf '%s' "${TEST_REFRESHED_CURRENT_HEAD_SHA:-${TEST_CURRENT_HEAD_SHA:-}}"
  else
    : >"$TEST_LAST_LOOKUP_MARKER"
    printf '%s' "${TEST_CURRENT_HEAD_SHA:-}"
  fi
else
  if [[ -e "${TEST_REQUESTED_LOOKUP_MARKER:?}" ]]; then
    printf '%s' "${TEST_REFRESHED_REQUESTED_HEAD_SHA:-${TEST_REQUESTED_HEAD_SHA:-}}"
  else
    : >"$TEST_REQUESTED_LOOKUP_MARKER"
    printf '%s' "${TEST_REQUESTED_HEAD_SHA:-}"
  fi
fi
exit 0
SH

cat >"$stub_dir/gh" <<'SH'
#!/usr/bin/env bash
set -euo pipefail

[[ "${1:-}" == api ]] || {
  echo "expected gh api invocation" >&2
  exit 2
}
shift

method="GET"
method_explicit=false
page="1"
status=""
event=""
endpoint=""
jq_filter=""
declare -a raw_fields=()
declare -a typed_fields=()
while (($# > 0)); do
  case "$1" in
    --method)
      [[ "$method_explicit" == false && $# -ge 2 ]] || exit 2
      method="$2"
      method_explicit=true
      shift 2
      ;;
    --jq)
      [[ -z "$jq_filter" && $# -ge 2 ]] || exit 2
      jq_filter="$2"
      shift 2
      ;;
    -f)
      [[ $# -ge 2 ]] || exit 2
      raw_fields+=("$2")
      case "$2" in
        event=*) event="${2#event=}" ;;
        status=*) status="${2#status=}" ;;
      esac
      shift 2
      ;;
    -F)
      [[ $# -ge 2 ]] || exit 2
      typed_fields+=("$2")
      case "$2" in
        page=*) page="${2#page=}" ;;
        branch=*) branch="${2#branch=}" ;;
        event=*) event="${2#event=}" ;;
      esac
      shift 2
      ;;
    repos/*)
      [[ -z "$endpoint" ]] || exit 2
      endpoint="$1"
      shift
      ;;
    *)
      echo "unexpected gh argument: $1" >&2
      exit 2
      ;;
  esac
done

has_raw_field() {
  local expected="$1"
  local field
  for field in "${raw_fields[@]}"; do
    [[ "$field" == "$expected" ]] && return 0
  done
  return 1
}

has_typed_field() {
  local expected="$1"
  local field
  for field in "${typed_fields[@]}"; do
    [[ "$field" == "$expected" ]] && return 0
  done
  return 1
}

branch_endpoint="repos/${GITHUB_REPOSITORY}/branches/develop"
runs_endpoint="repos/${GITHUB_REPOSITORY}/actions/workflows/dev-demo.yml/runs"
dispatch_endpoint="repos/${GITHUB_REPOSITORY}/dispatches"

if [[ "$endpoint" == "$branch_endpoint" ]]; then
  if [[ "$method" != GET || "$method_explicit" != false \
    || "$jq_filter" != '.commit.sha' \
    || ${#raw_fields[@]} -ne 0 || ${#typed_fields[@]} -ne 0 ]]; then
    echo "unexpected gh develop branch lookup" >&2
    exit 2
  fi
  if [[ "$TEST_SCENARIO" == develop-head-api-failure ]]; then
    echo "simulated develop branch API failure" >&2
    exit 3
  fi
  printf '%s\n' "$TEST_HEAD_SHA"
  exit 0
fi

if [[ "$endpoint" == "$dispatch_endpoint" ]]; then
  if [[ "$method" != POST || "$method_explicit" != true || -n "$jq_filter" \
    || ${#raw_fields[@]} -ne 6 || ${#typed_fields[@]} -ne 0 ]] \
    || ! has_raw_field 'event_type=dev-demo' \
    || ! has_raw_field 'client_payload[action]=deploy' \
    || ! has_raw_field "client_payload[image_tag]=${TEST_HEAD_SHA}" \
    || ! has_raw_field "client_payload[head_sha]=${TEST_HEAD_SHA}" \
    || ! has_raw_field 'client_payload[hostname]=dev.preview.firedevops.net' \
    || ! has_raw_field 'client_payload[telnet_port]=32016'; then
    echo "unexpected gh dev-demo dispatch" >&2
    exit 2
  fi
  printf 'dispatch\n' >>"$TEST_GH_LOG"
  exit 0
fi

if [[ "$endpoint" != "$runs_endpoint" ]]; then
  echo "unexpected gh endpoint: $endpoint" >&2
  exit 2
fi

if [[ "$event" == push ]]; then
  if [[ "$method" != GET || "$method_explicit" != true || -n "$jq_filter" \
    || ${#raw_fields[@]} -ne 3 || ${#typed_fields[@]} -ne 1 ]] \
    || ! has_raw_field 'branch=develop' \
    || ! has_raw_field 'event=push' \
    || ! has_raw_field "head_sha=${TEST_HEAD_SHA}" \
    || ! has_typed_field 'per_page=1'; then
    echo "unexpected gh develop push anchor lookup" >&2
    exit 2
  fi
  printf 'anchor\n' >>"$TEST_GH_TRACE"
  if [[ "$TEST_SCENARIO" == develop-push-run-api-failure ]]; then
    echo "simulated develop push run API failure" >&2
    exit 3
  fi
  if [[ "$TEST_SCENARIO" == bootstrap-two-failures \
    || "$TEST_SCENARIO" == bootstrap-missing-created-at ]]; then
    printf '%s\n' '{"workflow_runs":[]}'
    exit 0
  fi
  printf '%s\n' '{"workflow_runs":[{"created_at":"2026-09-09T05:00:00Z"}]}'
  exit 0
fi

if [[ "$method" != GET || "$method_explicit" != true || -n "$jq_filter" \
  || ${#typed_fields[@]} -ne 3 ]] \
  || ! has_typed_field 'branch=develop' \
  || ! has_typed_field 'per_page=100' \
  || ! has_typed_field "page=${page}"; then
  echo "unexpected gh workflow-run page lookup" >&2
  exit 2
fi
[[ ${#raw_fields[@]} -eq 0 ]] || {
  echo "unexpected gh raw-field workflow-run lookup" >&2
  exit 2
}

empty_runs() {
  printf '%s\n' '{"workflow_runs":[]}'
}

printf 'runs status=all page=%s\n' "$page" >>"$TEST_GH_TRACE"
if [[ "$TEST_SCENARIO" == history-page-api-failure ]]; then
  echo "simulated workflow-run page API failure" >&2
  exit 3
fi

case "$TEST_SCENARIO:$page" in
  empty:*|aligned-no-record:*|aligned-request-repair:*)
    empty_runs
    ;;
  aligned-newest-failed:1)
    jq -nc --arg head "$TEST_HEAD_SHA" \
      '{workflow_runs:[{
        id:709,head_sha:$head,status:"completed",conclusion:"failure",created_at:"2026-09-09T05:03:00Z",display_title:("Develop Dev Demo Environment deploy head-" + $head)
      }]}'
    ;;
  aligned-failure-budget-repair:1)
    jq -nc --arg head "$TEST_HEAD_SHA" \
      '{workflow_runs:[
        {id:712,head_sha:$head,status:"completed",conclusion:"failure",created_at:"2026-09-09T05:03:00Z",display_title:("Develop Dev Demo Environment deploy head-" + $head)},
        {id:711,head_sha:$head,status:"completed",conclusion:"cancelled",created_at:"2026-09-09T05:02:00Z",display_title:("Develop Dev Demo Environment deploy head-" + $head)},
        {id:710,head_sha:$head,status:"completed",conclusion:"timed_out",created_at:"2026-09-09T05:01:00Z",display_title:("Develop Dev Demo Environment deploy head-" + $head)}
      ]}'
    ;;
  three-failures:1|three-failures:2)
    jq -nc --arg other "$TEST_OTHER_HEAD_SHA" --argjson page "$page" \
      '{workflow_runs:[range(0;100) as $index | {
        id:(900 - (($page - 1) * 100) - $index), head_sha:$other,
        status:"completed", conclusion:"failure",
        created_at:"2026-09-09T05:10:00Z",
        display_title:("Develop Dev Demo Environment deploy head-" + $other)
      }]}'
    ;;
  three-failures:3)
    jq -nc --arg head "$TEST_HEAD_SHA" \
      '{workflow_runs:[
        {id:700,head_sha:$head,status:"completed",conclusion:"cancelled",created_at:"2026-09-09T05:00:00Z",display_title:("Develop Dev Demo Environment deploy head-" + $head)},
        {id:699,head_sha:$head,status:"completed",conclusion:"failure",created_at:"2026-09-09T05:00:00Z",display_title:("Develop Dev Demo Environment deploy head-" + $head)},
        {id:698,head_sha:$head,status:"completed",conclusion:"timed_out",created_at:"2026-09-09T05:00:00Z",display_title:("Develop Dev Demo Environment deploy head-" + $head)}
      ]}'
    ;;
  one-failure:1)
    jq -nc --arg head "$TEST_HEAD_SHA" \
      '{workflow_runs:[{
        id:701,head_sha:$head,status:"completed",conclusion:"failure",created_at:"2026-09-09T05:00:00Z",display_title:("Develop Dev Demo Environment deploy head-" + $head)
      }]}'
    ;;
  one-failure:*)
    empty_runs
    ;;
  bootstrap-two-failures:1)
    jq -nc --arg head "$TEST_HEAD_SHA" \
      '{workflow_runs:[
        {id:702,head_sha:$head,status:"completed",conclusion:"failure",created_at:"2026-09-09T05:00:00Z",display_title:("Develop Dev Demo Environment deploy head-" + $head)},
        {id:701,head_sha:$head,status:"completed",conclusion:"cancelled",created_at:"2026-09-09T04:59:00Z",display_title:("Develop Dev Demo Environment deploy head-" + $head)}
      ]}'
    ;;
  bootstrap-two-failures:*)
    empty_runs
    ;;
  bootstrap-missing-created-at:1)
    jq -nc --arg head "$TEST_HEAD_SHA" \
      '{workflow_runs:[{
        id:703,head_sha:$head,status:"completed",conclusion:"success",
        display_title:("Develop Dev Demo Environment deploy head-" + $head)
      }]}'
    ;;
  bootstrap-missing-created-at:*)
    empty_runs
    ;;
  successful-unaligned:1)
    jq -nc --arg head "$TEST_HEAD_SHA" \
      '{workflow_runs:[{
        id:704,head_sha:$head,status:"completed",conclusion:"success",
        created_at:"2026-09-09T05:00:00Z",
        display_title:("Develop Dev Demo Environment deploy head-" + $head)
      }]}'
    ;;
  successful-unaligned:*)
    empty_runs
    ;;
  successful-unaligned-budget:1)
    jq -nc --arg head "$TEST_HEAD_SHA" \
      '{workflow_runs:[
        {id:707,head_sha:$head,status:"completed",conclusion:"success",created_at:"2026-09-09T05:02:00Z",display_title:("Develop Dev Demo Environment deploy head-" + $head)},
        {id:706,head_sha:$head,status:"completed",conclusion:"success",created_at:"2026-09-09T05:01:00Z",display_title:("Develop Dev Demo Environment deploy head-" + $head)},
        {id:705,head_sha:$head,status:"completed",conclusion:"success",created_at:"2026-09-09T05:00:00Z",display_title:("Develop Dev Demo Environment deploy head-" + $head)}
      ]}'
    ;;
  successful-unaligned-budget:*)
    empty_runs
    ;;
  successful-aligned:1|successful-race-aligned:1)
    jq -nc --arg head "$TEST_HEAD_SHA" \
      '{workflow_runs:[{
        id:708,head_sha:$head,status:"completed",conclusion:"success",
        created_at:"2026-09-09T05:00:00Z",
        display_title:("Develop Dev Demo Environment deploy head-" + $head)
      }]}'
    ;;
  successful-aligned:*|successful-race-aligned:*)
    empty_runs
    ;;
  three-failures:*)
    empty_runs
    ;;
  other-titles:1)
    jq -nc --arg head "$TEST_HEAD_SHA" --arg other "$TEST_OTHER_HEAD_SHA" \
      '{workflow_runs:[
        {id:600,head_sha:$head,status:"completed",conclusion:"failure",created_at:"2026-09-09T05:10:00Z",display_title:("Develop Dev Demo Environment destroy head-" + $head)},
        {id:599,head_sha:$head,status:"completed",conclusion:"cancelled",created_at:"2026-09-09T05:09:00Z",display_title:("Develop Dev Demo Environment destroy head-" + $head)},
        {id:598,head_sha:$head,status:"completed",conclusion:"timed_out",created_at:"2026-09-09T05:08:00Z",display_title:("Develop Dev Demo Environment destroy head-" + $head)},
        {id:597,head_sha:$other,status:"completed",conclusion:"failure",created_at:"2026-09-09T05:07:00Z",display_title:("Develop Dev Demo Environment deploy head-" + $other)},
        {id:596,head_sha:$other,status:"completed",conclusion:"cancelled",created_at:"2026-09-09T05:06:00Z",display_title:("Develop Dev Demo Environment deploy head-" + $other)},
        {id:595,head_sha:$other,status:"completed",conclusion:"timed_out",created_at:"2026-09-09T05:05:00Z",display_title:("Develop Dev Demo Environment deploy head-" + $other)}
      ]}'
    ;;
  nonterminal-old:1)
    jq -nc --arg other "$TEST_OTHER_HEAD_SHA" \
      '{workflow_runs:[range(0;100) as $index | {
        id:(700 + $index), head_sha:$other, status:"requested", conclusion:null,
        created_at:"2026-09-09T05:10:00Z",
        display_title:("Develop Dev Demo Environment deploy head-" + $other)
      }]}'
    ;;
  nonterminal-old:2)
    : >"$TEST_ACTIVE_MARKER"
    jq -nc --arg head "$TEST_HEAD_SHA" \
      '{workflow_runs:[{
        id:699, head_sha:$head, status:"requested", conclusion:null,
        event:"push",
        created_at:"2026-09-09T05:00:00Z",
        display_title:("Develop Dev Demo Environment deploy head-" + $head)
      }]}'
    ;;
  nonterminal-before-anchor:1)
    jq -nc --arg other "$TEST_OTHER_HEAD_SHA" \
      '{workflow_runs:[range(0;100) as $index | {
        id:(800 + $index), head_sha:$other, status:"requested", conclusion:null,
        created_at:"2026-09-09T04:59:00Z",
        display_title:("Develop Dev Demo Environment deploy head-" + $other)
      }]}'
    ;;
  nonterminal-before-anchor:*)
    echo "unexpected history page after anchor cutoff" >&2
    exit 2
    ;;
  other-titles:*|nonterminal-old:*)
    empty_runs
    ;;
  *)
    echo "unexpected fixture request: $TEST_SCENARIO page $page" >&2
    exit 2
    ;;
esac
SH

chmod +x "$stub_dir/gh" "$stub_dir/kubectl"
test_head_sha="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
test_other_head_sha="bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"

missing_kubeconfig_output="$fixture_dir/reconciler-missing-kubeconfig.out"
set +e
(
  cd "$ROOT_DIR"
  env -u KUBECONFIG \
    PATH="$stub_dir:$PATH" \
    GITHUB_REPOSITORY="benhook1013/FireMUD" \
    GH_TOKEN="fixture-token" \
    bash "$reconcile_step"
) >"$missing_kubeconfig_output" 2>&1
missing_kubeconfig_status=$?
set -e
if [[ "$missing_kubeconfig_status" -eq 0 ]] || ! grep -Fq \
  "KUBECONFIG must be non-empty for dev-demo reconciliation" "$missing_kubeconfig_output"; then
  echo "reconciler did not fail closed when KUBECONFIG was missing" >&2
  cat "$missing_kubeconfig_output" >&2
  exit 1
fi

run_reconcile_fixture() {
  local scenario="$1"
  local expected_status="$2"
  local expected_dispatches="$3"
  local expected_output="$4"
  local current_head_sha="${5:-}"
  local requested_head_sha="${6:-}"
  local refreshed_current_head_sha="${7:-}"
  local refreshed_requested_head_sha="${8:-}"
  local command_log="$fixture_dir/${scenario}-gh.log"
  local trace_log="$fixture_dir/${scenario}-gh.trace"
  local active_marker="$fixture_dir/${scenario}-active-seen"
  local repair_marker="$fixture_dir/${scenario}-repair-seen"
  local last_lookup_marker="$fixture_dir/${scenario}-last-lookup-seen"
  local requested_lookup_marker="$fixture_dir/${scenario}-requested-lookup-seen"
  local output="$fixture_dir/${scenario}.out"
  local actual_status actual_dispatches
  : >"$command_log"
  : >"$trace_log"
  rm -f "$active_marker" "$repair_marker" "$last_lookup_marker" "$requested_lookup_marker"

  set +e
  (
    cd "$ROOT_DIR"
    env \
      PATH="$stub_dir:$PATH" \
      GITHUB_REPOSITORY="benhook1013/FireMUD" \
      GH_TOKEN="fixture-token" \
      KUBECONFIG="$fixture_dir/fake-kubeconfig" \
      TEST_SCENARIO="$scenario" \
      TEST_HEAD_SHA="$test_head_sha" \
      TEST_OTHER_HEAD_SHA="$test_other_head_sha" \
      TEST_CURRENT_HEAD_SHA="$current_head_sha" \
      TEST_REQUESTED_HEAD_SHA="$requested_head_sha" \
      TEST_REFRESHED_CURRENT_HEAD_SHA="$refreshed_current_head_sha" \
      TEST_REFRESHED_REQUESTED_HEAD_SHA="$refreshed_requested_head_sha" \
      TEST_GH_LOG="$command_log" \
      TEST_GH_TRACE="$trace_log" \
      TEST_ACTIVE_MARKER="$active_marker" \
      TEST_REPAIR_MARKER="$repair_marker" \
      TEST_LAST_LOOKUP_MARKER="$last_lookup_marker" \
      TEST_REQUESTED_LOOKUP_MARKER="$requested_lookup_marker" \
      bash "$reconcile_step"
  ) >"$output" 2>&1
  actual_status=$?
  set -e

  if [[ "$actual_status" != "$expected_status" ]]; then
    echo "reconciler fixture $scenario exited $actual_status, expected $expected_status" >&2
    cat "$output" >&2
    exit 1
  fi
  actual_dispatches="$(wc -l <"$command_log")"
  if [[ "$actual_dispatches" != "$expected_dispatches" ]]; then
    echo "reconciler fixture $scenario dispatched $actual_dispatches times, expected $expected_dispatches" >&2
    cat "$output" >&2
    exit 1
  fi
  grep -Fq -- "$expected_output" "$output" || {
    echo "reconciler fixture $scenario lacks expected output: $expected_output" >&2
    cat "$output" >&2
    exit 1
  }
  if [[ "$scenario" == aligned-request-repair \
    || "$scenario" == aligned-failure-budget-repair \
    || "$scenario" == successful-race-aligned ]]; then
    [[ -f "$repair_marker" ]] || {
      echo "reconciler did not repair stale requested-head evidence" >&2
      cat "$output" >&2
      exit 1
    }
  elif [[ -f "$repair_marker" ]]; then
    echo "reconciler unexpectedly rewrote requested-head evidence" >&2
    exit 1
  fi

  if [[ "$scenario" == nonterminal-old ]]; then
    expected_trace=$'anchor\nruns status=all page=1\nruns status=all page=2'
    actual_trace="$(<"$trace_log")"
    if [[ "$actual_trace" != "$expected_trace" || ! -f "$active_marker" ]]; then
      echo "reconciler fixture $scenario did not discover the active re-run before completed history" >&2
      printf 'expected trace:\n%s\nactual trace:\n%s\n' "$expected_trace" "$actual_trace" >&2
      cat "$output" >&2
      exit 1
    fi
  fi
  if [[ "$scenario" == nonterminal-before-anchor ]]; then
    expected_trace=$'anchor\nruns status=all page=1'
    actual_trace="$(<"$trace_log")"
    if [[ "$actual_trace" != "$expected_trace" ]]; then
      echo "reconciler fixture $scenario crossed the history anchor" >&2
      printf 'expected trace:\n%s\nactual trace:\n%s\n' "$expected_trace" "$actual_trace" >&2
      cat "$output" >&2
      exit 1
    fi
  fi
  if [[ "$scenario" == aligned-newest-failed \
    || "$scenario" == aligned-failure-budget-repair ]]; then
    [[ ! -s "$trace_log" ]] || {
      echo "reconciler fixture $scenario consumed retry history despite namespace alignment" >&2
      cat "$trace_log" >&2
      exit 1
    }
  fi
}

run_reconcile_fixture empty 0 1 "Dispatching dev-demo deploy"
run_reconcile_fixture develop-head-api-failure 1 0 "Develop head lookup failed"
run_reconcile_fixture develop-push-run-api-failure 1 0 \
  "Develop push run lookup failed::Unable to find the develop push run anchor"
run_reconcile_fixture history-page-api-failure 1 0 \
  "Dev-demo run history lookup failed::Unable to list dev-demo runs page 1."
run_reconcile_fixture aligned-no-record 0 0 "no retry or redispatch required" "$test_head_sha" "$test_head_sha"
run_reconcile_fixture aligned-request-repair 0 0 "Repaired missing or stale requested dev-demo head annotation" "$test_head_sha" ""
run_reconcile_fixture aligned-newest-failed 0 0 "no retry or redispatch required" "$test_head_sha" "$test_head_sha"
run_reconcile_fixture aligned-failure-budget-repair 0 0 "Repaired missing or stale requested dev-demo head annotation" "$test_head_sha" ""
run_reconcile_fixture three-failures 1 0 "Dev-demo retry budget exhausted"
run_reconcile_fixture one-failure 0 1 "Redispatching failed dev-demo candidate"
run_reconcile_fixture bootstrap-two-failures 0 1 "Redispatching failed dev-demo candidate"
run_reconcile_fixture bootstrap-missing-created-at 1 0 "Dev-demo history bootstrap invalid"
run_reconcile_fixture successful-unaligned 0 1 "Redispatching successful dev-demo candidate"
run_reconcile_fixture successful-unaligned-budget 1 0 "Dev-demo alignment retry budget exhausted"
run_reconcile_fixture successful-aligned 0 0 "no retry or redispatch required" "$test_head_sha" "$test_head_sha"
run_reconcile_fixture successful-race-aligned 0 0 "no retry or redispatch required" "" "" "$test_head_sha" ""
run_reconcile_fixture nonterminal-old 0 0 "already converging develop head"
run_reconcile_fixture nonterminal-before-anchor 0 1 "Dispatching dev-demo deploy"
run_reconcile_fixture other-titles 0 1 "Dispatching dev-demo deploy"
