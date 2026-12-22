#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
fixture="$(mktemp -d)"
trap 'rm -rf -- "$fixture"' EXIT
mkdir -p "$fixture/dev-tools/smoke" "$fixture/dev-tools/certs" "$fixture/bin"
cp "$root/dev-tools/verify-restart-state.sh" "$fixture/dev-tools/"
cp "$root/dev-tools/smoke/run-owned-compose.sh" "$fixture/dev-tools/smoke/"
cat >> "$fixture/dev-tools/smoke/run-owned-compose.sh" <<'STUBS'
initialize_run_owned_compose_proof() {
  FIREMUD_SMOKE_PROOF_CLAIMED=false
  FIREMUD_SMOKE_KEEP_RUNNING=false
  FIREMUD_SMOKE_OWNERSHIP_DIR_RESOLVED="$TEST_ROOT"
  FIREMUD_SMOKE_PROJECT_KEY=stub
}
require_run_owned_compose_project() { printf '%s\n' ownership >> "$TEST_LOG"; }
ensure_run_owned_initial_admission_capability() {
  [[ "$2" == reuse-only ]] || return 99
  printf '%s\n' capability >> "$TEST_LOG"
  return "$PREFLIGHT_STATUS"
}
stop_run_owned_mtls_compose_project() { printf '%s\n' cleanup >> "$TEST_LOG"; }
STUBS
for path in ensure-local-compose-env.sh build-compose-service-jars.sh; do
  printf '#!/usr/bin/env bash\nexit 0\n' > "$fixture/dev-tools/$path"
done
cat > "$fixture/dev-tools/certs/ensure-dev-certs.sh" <<'STUB'
#!/usr/bin/env bash
printf '%s\n' certificates >> "$TEST_LOG"
exit "$CERT_STATUS"
STUB
cat > "$fixture/bin/docker" <<'STUB'
#!/usr/bin/env bash
printf '%s\n' docker >> "$TEST_LOG"
[[ "$*" == *' up -d --build' ]] || exit 99
exit 43
STUB
chmod +x "$fixture/bin/docker"
run_case() {
  local cert="$1" preflight="$2" expected_status="$3" expected_log="$4" status=0
  : > "$fixture/log"
  env -i PATH="$fixture/bin:$PATH" TEST_ROOT="$fixture" TEST_LOG="$fixture/log" \
    CERT_STATUS="$cert" PREFLIGHT_STATUS="$preflight" bash "$fixture/dev-tools/verify-restart-state.sh" \
    > "$fixture/output" 2>&1 || status=$?
  if [[ "$status" != "$expected_status" || "$(cat "$fixture/log")" != "$expected_log" ]]; then
    printf 'preflight %s: expected exit %s, got %s\n' "$preflight" "$expected_status" "$status" >&2
    cat "$fixture/log" "$fixture/output" >&2
    return 1
  fi
}
run_case 41 0 41 $'ownership\ncertificates'
run_case 0 42 42 $'ownership\ncertificates\ncapability'
run_case 0 0 43 $'ownership\ncertificates\ncapability\ndocker\ncleanup'
