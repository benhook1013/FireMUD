#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT
FIXTURE_ROOT="$TMP_DIR/checkout"
mkdir -p "$FIXTURE_ROOT/dev-tools/validation" "$FIXTURE_ROOT/dev-tools/smoke" "$FIXTURE_ROOT/docker"
for service_dir in "$ROOT_DIR"/services/*/; do
  mkdir -p "$FIXTURE_ROOT/services/$(basename "$service_dir")"
done
cp "$ROOT_DIR/dev-tools/validation/"{run-locked-gradle.sh,heavy-job-runner.sh,gradle-run-supervisor.py,inspect-test-results.sh} "$FIXTURE_ROOT/dev-tools/validation/"
cp "$ROOT_DIR/dev-tools/"{verify-fresh-bootstrap.sh,ensure-local-compose-env.sh} "$FIXTURE_ROOT/dev-tools/"
cp "$ROOT_DIR/dev-tools/smoke/"{run-owned-compose.sh,held-admission-qualification.sh,pre-v1-signer-fixtures.sh} "$FIXTURE_ROOT/dev-tools/smoke/"
cp "$ROOT_DIR/.env.sample" "$FIXTURE_ROOT/.env.sample"
LOCKED_RUNNER="$FIXTURE_ROOT/dev-tools/validation/run-locked-gradle.sh"
INSPECTOR="$FIXTURE_ROOT/dev-tools/validation/inspect-test-results.sh"
BOOTSTRAP_PROOF="$FIXTURE_ROOT/dev-tools/verify-fresh-bootstrap.sh"

# The shared queue is outside all FireMUD locks and budgets. This runner is a
# synthetic argv recorder, not Ben's queue, and never starts Gradle.
QUEUE_HELPER="$FIXTURE_ROOT/dev-tools/validation/heavy-job-runner.sh"
export QUEUE_FIXTURE_LOG="$TMP_DIR/queued-args"
cat >"$TMP_DIR/fake-heavy" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
[[ ! ${HEAVY_JOB_RUNNER+x} && "$1" == --require-limit ]]
shift
printf '%s\0' "$@" > "$QUEUE_FIXTURE_LOG"
if [[ "${QUEUE_FIXTURE_REFUSE:-}" == 1 ]]; then
  exit 75
fi
exec "$@"
EOF
chmod +x "$TMP_DIR/fake-heavy"
queue_prefix="$TMP_DIR/fake-heavy --require-limit"
queue_env=(env -u CI -u FIREMUD_LOCAL_RESOURCE_SESSION_FD
  HEAVY_JOB_RUNNER="$queue_prefix" QUEUE_FIXTURE_REFUSE=1)
queue_status=0
"${queue_env[@]}" bash "$LOCKED_RUNNER" --resource-session bash -c "two words * \$HOME" || queue_status=$?
[[ "$queue_status" == 75 && ! -d "$FIXTURE_ROOT/.gradle" ]]
mapfile -d '' -t queued_args < "$QUEUE_FIXTURE_LOG"
[[ "${#queued_args[@]}" == 6 &&
   "${queued_args[0]}" == bash && "${queued_args[1]}" == "$LOCKED_RUNNER" &&
   "${queued_args[2]}" == --resource-session && "${queued_args[3]}" == bash &&
   "${queued_args[4]}" == -c && "${queued_args[5]}" == "two words * \$HOME" ]]
rm "$QUEUE_FIXTURE_LOG"
usage_status=0
"${queue_env[@]}" bash "$LOCKED_RUNNER" --help >/dev/null 2>&1 || usage_status=$?
[[ "$usage_status" == 1 && ! -e "$QUEUE_FIXTURE_LOG" ]]
[[ "$("${queue_env[@]}" bash "$LOCKED_RUNNER" --print-lock-targets :game-session-service:test)" == service:game-session-service ]]
[[ ! -e "$QUEUE_FIXTURE_LOG" ]]

# Test the shared helper in isolation so CI and session guards cannot invoke
# even the synthetic runner. The real supervisor still validates inherited FDs.
helper_skip="source \"\$1\"; firemud_maybe_queue_heavy_job false; echo skipped"
for ci in true TRUE 1; do
  [[ "$(env -u FIREMUD_LOCAL_RESOURCE_SESSION_FD CI="$ci" HEAVY_JOB_RUNNER="$queue_prefix" \
    bash -eu -c "$helper_skip" fixture "$QUEUE_HELPER")" == skipped ]]
done
[[ "$(env -u CI FIREMUD_LOCAL_RESOURCE_SESSION_FD='' HEAVY_JOB_RUNNER="$queue_prefix" \
  bash -eu -c "$helper_skip" fixture "$QUEUE_HELPER")" == skipped ]]
for runner in '' '   ' "$TMP_DIR/missing-heavy --require-limit"; do
  [[ "$(env -u CI -u FIREMUD_LOCAL_RESOURCE_SESSION_FD HEAVY_JOB_RUNNER="$runner" \
    bash -eu -c "$helper_skip" fixture "$QUEUE_HELPER")" == skipped ]]
done
[[ ! -e "$QUEUE_FIXTURE_LOG" ]]
nested="source \"\$1\"; [[ ! \${HEAVY_JOB_RUNNER+x} ]]; firemud_maybe_queue_heavy_job false; printf \"%s\\n\" \"\$2\""
# Literal newline and tab separators must not silently discard queue flags.
queue_multiline_prefix="$TMP_DIR/fake-heavy"$'\n\t--require-limit\t '
[[ "$(env -u CI -u FIREMUD_LOCAL_RESOURCE_SESSION_FD -u QUEUE_FIXTURE_REFUSE HEAVY_JOB_RUNNER="$queue_multiline_prefix" \
  bash -eu -c "IFS=,; source \"\$1\"; firemud_maybe_queue_heavy_job bash -eu -c \"\$2\" fixture \"\$1\" \"\$3\"" \
  fixture "$QUEUE_HELPER" "$nested" "two words * \$HOME")" == "two words * \$HOME" ]]

# Direct smoke entrypoints use the same queue helper; all heavy commands are fake.
python3 "$ROOT_DIR/dev-tools/validation/test_heavy_job_direct_entrypoints.py"
python3 "$ROOT_DIR/dev-tools/validation/test_heavy_job_installed_smoke.py"

# These original checks prove output guards independently of the local resource guard.
export CI=true

cat >"$TMP_DIR/fake-gradlew.sh" <<'EOF'
#!/usr/bin/env bash
sleep "${FIREMUD_FAKE_GRADLE_SLEEP:-2}"
EOF
chmod +x "$TMP_DIR/fake-gradlew.sh"

single_service="$(bash "$LOCKED_RUNNER" --print-lock-targets :game-session-service:check -PfullCheck)"
[[ "$single_service" == "service:game-session-service" ]]

single_service_with_tests="$(bash "$LOCKED_RUNNER" --print-lock-targets :game-session-service:test --tests net.firedevops.ExampleTest)"
[[ "$single_service_with_tests" == "service:game-session-service" ]]

single_service_with_exclusion="$(bash "$LOCKED_RUNNER" --print-lock-targets :game-session-service:check -x test)"
[[ "$single_service_with_exclusion" == "service:game-session-service" ]]

multi_service="$(bash "$LOCKED_RUNNER" --print-lock-targets :tcp-proxy-service:check :game-session-service:check)"
expected_multi=$'service:game-session-service\nservice:tcp-proxy-service'
[[ "$multi_service" == "$expected_multi" ]]

repo_wide="$(bash "$LOCKED_RUNNER" --print-lock-targets check)"
[[ "$repo_wide" == "repo" ]]

mixed_scope="$(bash "$LOCKED_RUNNER" --print-lock-targets :game-session-service:check check)"
[[ "$mixed_scope" == "repo" ]]

env FIREMUD_LOCK_GRADLE_EXEC="$TMP_DIR/fake-gradlew.sh" FIREMUD_FAKE_GRADLE_SLEEP=3 \
  bash "$LOCKED_RUNNER" :game-session-service:check >/dev/null 2>"$TMP_DIR/service-lock.err" &
service_holder_pid=$!
sleep 0.3
set +e
service_conflict_output="$(env FIREMUD_LOCK_GRADLE_EXEC="$TMP_DIR/fake-gradlew.sh" bash "$LOCKED_RUNNER" check 2>&1)"
service_conflict_status=$?
set -e
[[ $service_conflict_status -ne 0 ]]
grep -q "Verification lock unavailable for repo." <<<"$service_conflict_output"
wait "$service_holder_pid"

env FIREMUD_LOCK_GRADLE_EXEC="$TMP_DIR/fake-gradlew.sh" FIREMUD_FAKE_GRADLE_SLEEP=3 \
  bash "$LOCKED_RUNNER" check >/dev/null 2>"$TMP_DIR/repo-lock.err" &
repo_holder_pid=$!
sleep 0.3
set +e
repo_conflict_output="$(env FIREMUD_LOCK_GRADLE_EXEC="$TMP_DIR/fake-gradlew.sh" bash "$LOCKED_RUNNER" :game-session-service:check 2>&1)"
repo_conflict_status=$?
set -e
[[ $repo_conflict_status -ne 0 ]]
grep -q "Verification lock unavailable for repo." <<<"$repo_conflict_output"
wait "$repo_holder_pid"

mkdir -p "$TMP_DIR/services/demo-service/build/test-results/test"
mkdir -p "$TMP_DIR/services/demo-service/build/test-results/integrationTest"

cat >"$TMP_DIR/services/demo-service/build/test-results/test/TEST-demo-unit.xml" <<'XML'
<testsuite name="demo-unit" tests="3" failures="0" errors="0" skipped="1"/>
XML

cat >"$TMP_DIR/services/demo-service/build/test-results/integrationTest/TEST-demo-integration.xml" <<'XML'
<testsuite name="demo-integration" tests="2" failures="1" errors="0" skipped="0"/>
XML

inspection_output="$(bash "$INSPECTOR" --root "$TMP_DIR" demo-service)"
grep -q "Service: demo-service" <<<"$inspection_output"
grep -q "Per-suite summary from XML currently on disk:" <<<"$inspection_output"
grep -q "test: 1 file(s), 3 test(s), 0 failure(s), 0 error(s), 1 skipped" <<<"$inspection_output"
grep -q "integrationTest: 1 file(s), 2 test(s), 1 failure(s), 0 error(s), 0 skipped" <<<"$inspection_output"
grep -q "Most recent XML on disk:" <<<"$inspection_output"
grep -q "Failing XML files:" <<<"$inspection_output"
grep -q "Diagnostic only:" <<<"$inspection_output"

# Generic strict-mode fixtures; these names are parser samples, not current Account CI coverage.
JOIN_SUITE="net.firedevops.firemud.accountservice.AccountJoinPostgresIntegrationTest"
EXCHANGE_SUITE="integration.net.firedevops.firemud.accountservice.AccountBareLoginExchangeRepositoryIntegrationTest"
JOIN_CASE="$JOIN_SUITE#positiveMembershipSnapshotRejectsScalarAndWrongTenantVersionMaps()"
EXCHANGE_CASE="$EXCHANGE_SUITE#claimOnlyTransactionRollsBackPendingExchange()"

inspect_strict() {
  bash "$INSPECTOR" --root "$1" --strict \
    --require-suite "$JOIN_SUITE" \
    --require-suite "$EXCHANGE_SUITE" \
    --require-case "$JOIN_CASE" \
    --require-case "$EXCHANGE_CASE" \
    account-service
}

new_strict_fixture() {
  mkdir -p "$1/services/account-service/build/test-results/integrationTest"
}

STRICT_GREEN_ROOT="$TMP_DIR/strict-green"
new_strict_fixture "$STRICT_GREEN_ROOT"
cat >"$STRICT_GREEN_ROOT/services/account-service/build/test-results/integrationTest/TEST-join.xml" <<XML
<testsuite name="$JOIN_SUITE" tests="2" failures="0" errors="0" skipped="0">
  <testcase classname="$JOIN_SUITE" name="positiveMembershipSnapshotRejectsScalarAndWrongTenantVersionMaps()"/>
  <testcase classname="$JOIN_SUITE" name="anotherMembershipCase()"/>
  <system-out>STRICT_OUTPUT_SENTINEL</system-out>
</testsuite>
XML
cat >"$STRICT_GREEN_ROOT/services/account-service/build/test-results/integrationTest/TEST-exchange.xml" <<XML
<testsuite name="$EXCHANGE_SUITE" tests="1" failures="0" errors="0" skipped="0">
  <testcase classname="$EXCHANGE_SUITE" name="claimOnlyTransactionRollsBackPendingExchange()"/>
</testsuite>
XML
strict_green_output="$(inspect_strict "$STRICT_GREEN_ROOT")"
grep -q '^Strict JUnit proof: passed$' <<<"$strict_green_output"
grep -Fq "Suite $JOIN_SUITE: tests=2 skipped=0 failures=0 errors=0 outcome=passed" <<<"$strict_green_output"
grep -Fq "Case $JOIN_CASE: executions=1 outcome=passed" <<<"$strict_green_output"
grep -Fq "Case $EXCHANGE_CASE: executions=1 outcome=passed" <<<"$strict_green_output"
if grep -q "STRICT_OUTPUT_SENTINEL" <<<"$strict_green_output"; then
  echo "Strict inspection leaked test output." >&2
  exit 1
fi

STRICT_MISSING_SUITE_ROOT="$TMP_DIR/strict-missing-suite"
new_strict_fixture "$STRICT_MISSING_SUITE_ROOT"
cp "$STRICT_GREEN_ROOT/services/account-service/build/test-results/integrationTest/TEST-join.xml" \
  "$STRICT_MISSING_SUITE_ROOT/services/account-service/build/test-results/integrationTest/TEST-join.xml"
if missing_suite_output="$(inspect_strict "$STRICT_MISSING_SUITE_ROOT" 2>&1)"; then
  echo "Strict inspection unexpectedly accepted a missing suite." >&2
  exit 1
fi
grep -Fq "Missing required suite: $EXCHANGE_SUITE" <<<"$missing_suite_output"

STRICT_NO_REPORTS_ROOT="$TMP_DIR/strict-no-reports"
new_strict_fixture "$STRICT_NO_REPORTS_ROOT"
if no_reports_output="$(inspect_strict "$STRICT_NO_REPORTS_ROOT" 2>&1)"; then
  echo "Strict inspection unexpectedly accepted an empty report directory." >&2
  exit 1
fi
grep -Fq "No JUnit XML reports were found." <<<"$no_reports_output"

STRICT_MISSING_CASE_ROOT="$TMP_DIR/strict-missing-case"
new_strict_fixture "$STRICT_MISSING_CASE_ROOT"
cat >"$STRICT_MISSING_CASE_ROOT/services/account-service/build/test-results/integrationTest/TEST-join.xml" <<XML
<testsuite name="$JOIN_SUITE" tests="1" failures="0" errors="0" skipped="0">
  <testcase classname="$JOIN_SUITE" name="differentMembershipCase()"/>
</testsuite>
XML
cp "$STRICT_GREEN_ROOT/services/account-service/build/test-results/integrationTest/TEST-exchange.xml" \
  "$STRICT_MISSING_CASE_ROOT/services/account-service/build/test-results/integrationTest/TEST-exchange.xml"
if missing_case_output="$(inspect_strict "$STRICT_MISSING_CASE_ROOT" 2>&1)"; then
  echo "Strict inspection unexpectedly accepted a missing case." >&2
  exit 1
fi
grep -Fq "Missing required case: $JOIN_CASE" <<<"$missing_case_output"

STRICT_ZERO_TESTS_ROOT="$TMP_DIR/strict-zero-tests"
new_strict_fixture "$STRICT_ZERO_TESTS_ROOT"
cat >"$STRICT_ZERO_TESTS_ROOT/services/account-service/build/test-results/integrationTest/TEST-join.xml" <<XML
<testsuite name="$JOIN_SUITE" tests="0" failures="0" errors="0" skipped="0"/>
XML
cp "$STRICT_GREEN_ROOT/services/account-service/build/test-results/integrationTest/TEST-exchange.xml" \
  "$STRICT_ZERO_TESTS_ROOT/services/account-service/build/test-results/integrationTest/TEST-exchange.xml"
if zero_tests_output="$(inspect_strict "$STRICT_ZERO_TESTS_ROOT" 2>&1)"; then
  echo "Strict inspection unexpectedly accepted an empty required suite." >&2
  exit 1
fi
grep -Fq "Required suite has zero tests: $JOIN_SUITE" <<<"$zero_tests_output"

STRICT_SKIPPED_ROOT="$TMP_DIR/strict-skipped"
new_strict_fixture "$STRICT_SKIPPED_ROOT"
cat >"$STRICT_SKIPPED_ROOT/services/account-service/build/test-results/integrationTest/TEST-join.xml" <<XML
<testsuite name="$JOIN_SUITE" tests="1" failures="0" errors="0" skipped="1">
  <testcase classname="$JOIN_SUITE" name="positiveMembershipSnapshotRejectsScalarAndWrongTenantVersionMaps()"><skipped/></testcase>
</testsuite>
XML
cp "$STRICT_GREEN_ROOT/services/account-service/build/test-results/integrationTest/TEST-exchange.xml" \
  "$STRICT_SKIPPED_ROOT/services/account-service/build/test-results/integrationTest/TEST-exchange.xml"
if skipped_output="$(inspect_strict "$STRICT_SKIPPED_ROOT" 2>&1)"; then
  echo "Strict inspection unexpectedly accepted a skipped suite." >&2
  exit 1
fi
grep -Fq "Required suite is failing, errored, or skipped: $JOIN_SUITE" <<<"$skipped_output"
grep -Fq "Case $JOIN_CASE: executions=1 outcome=skipped" <<<"$skipped_output"

STRICT_FAILING_ROOT="$TMP_DIR/strict-failing"
new_strict_fixture "$STRICT_FAILING_ROOT"
cat >"$STRICT_FAILING_ROOT/services/account-service/build/test-results/integrationTest/TEST-join.xml" <<XML
<testsuite name="$JOIN_SUITE" tests="1" failures="1" errors="0" skipped="0">
  <testcase classname="$JOIN_SUITE" name="positiveMembershipSnapshotRejectsScalarAndWrongTenantVersionMaps()">
    <failure message="SENSITIVE_FAILURE_SENTINEL">SENSITIVE_FAILURE_SENTINEL</failure>
  </testcase>
  <system-out>SENSITIVE_STDOUT_SENTINEL</system-out>
</testsuite>
XML
cp "$STRICT_GREEN_ROOT/services/account-service/build/test-results/integrationTest/TEST-exchange.xml" \
  "$STRICT_FAILING_ROOT/services/account-service/build/test-results/integrationTest/TEST-exchange.xml"
if failing_output="$(inspect_strict "$STRICT_FAILING_ROOT" 2>&1)"; then
  echo "Strict inspection unexpectedly accepted a failing suite." >&2
  exit 1
fi
grep -Fq "Required suite is failing, errored, or skipped: $JOIN_SUITE" <<<"$failing_output"
grep -Fq "Case $JOIN_CASE: executions=1 outcome=failure" <<<"$failing_output"
if grep -q "SENSITIVE_" <<<"$failing_output"; then
  echo "Strict inspection leaked failure details." >&2
  exit 1
fi

STRICT_DUPLICATE_SUITE_ROOT="$TMP_DIR/strict-duplicate-suite"
new_strict_fixture "$STRICT_DUPLICATE_SUITE_ROOT"
cp "$STRICT_GREEN_ROOT/services/account-service/build/test-results/integrationTest/TEST-join.xml" \
  "$STRICT_DUPLICATE_SUITE_ROOT/services/account-service/build/test-results/integrationTest/TEST-join.xml"
cp "$STRICT_GREEN_ROOT/services/account-service/build/test-results/integrationTest/TEST-join.xml" \
  "$STRICT_DUPLICATE_SUITE_ROOT/services/account-service/build/test-results/integrationTest/TEST-join-copy.xml"
cp "$STRICT_GREEN_ROOT/services/account-service/build/test-results/integrationTest/TEST-exchange.xml" \
  "$STRICT_DUPLICATE_SUITE_ROOT/services/account-service/build/test-results/integrationTest/TEST-exchange.xml"
if duplicate_suite_output="$(inspect_strict "$STRICT_DUPLICATE_SUITE_ROOT" 2>&1)"; then
  echo "Strict inspection unexpectedly accepted a duplicate suite report." >&2
  exit 1
fi
grep -Fq "Duplicate required suite: $JOIN_SUITE (2 report(s))" <<<"$duplicate_suite_output"

STRICT_DUPLICATE_CASE_ROOT="$TMP_DIR/strict-duplicate-case"
new_strict_fixture "$STRICT_DUPLICATE_CASE_ROOT"
cat >"$STRICT_DUPLICATE_CASE_ROOT/services/account-service/build/test-results/integrationTest/TEST-join.xml" <<XML
<testsuite name="$JOIN_SUITE" tests="2" failures="0" errors="0" skipped="0">
  <testcase classname="$JOIN_SUITE" name="positiveMembershipSnapshotRejectsScalarAndWrongTenantVersionMaps()"/>
  <testcase classname="$JOIN_SUITE" name="positiveMembershipSnapshotRejectsScalarAndWrongTenantVersionMaps()"/>
</testsuite>
XML
cp "$STRICT_GREEN_ROOT/services/account-service/build/test-results/integrationTest/TEST-exchange.xml" \
  "$STRICT_DUPLICATE_CASE_ROOT/services/account-service/build/test-results/integrationTest/TEST-exchange.xml"
if duplicate_case_output="$(inspect_strict "$STRICT_DUPLICATE_CASE_ROOT" 2>&1)"; then
  echo "Strict inspection unexpectedly accepted duplicate requested case execution." >&2
  exit 1
fi
grep -Fq "Duplicate required case: $JOIN_CASE (2 execution(s))" <<<"$duplicate_case_output"

STRICT_CROSS_SUITE_CASE_ROOT="$TMP_DIR/strict-cross-suite-case"
new_strict_fixture "$STRICT_CROSS_SUITE_CASE_ROOT"
cross_suite_reports="$STRICT_CROSS_SUITE_CASE_ROOT/services/account-service/build/test-results/integrationTest"
cp "$STRICT_GREEN_ROOT/services/account-service/build/test-results/integrationTest/TEST-join.xml" "$cross_suite_reports/"
cp "$STRICT_GREEN_ROOT/services/account-service/build/test-results/integrationTest/TEST-exchange.xml" "$cross_suite_reports/"
cat >"$cross_suite_reports/TEST-unrelated.xml" <<XML
<testsuite name="example.Unrelated" tests="1" failures="0" errors="0" skipped="0">
  <testcase classname="$JOIN_SUITE" name="${JOIN_CASE#*#}"/>
</testsuite>
XML
if cross_suite_case_output="$(inspect_strict "$STRICT_CROSS_SUITE_CASE_ROOT" 2>&1)"; then
  echo "Strict proof unexpectedly accepted a case duplicated in another suite" >&2
  exit 1
fi
grep -Fq "Case $JOIN_CASE: executions=2 outcome=duplicate" <<<"$cross_suite_case_output"
grep -Fq "Duplicate required case: $JOIN_CASE (2 execution(s))" <<<"$cross_suite_case_output"
grep -Fq "Suite $JOIN_SUITE: tests=2 skipped=0 failures=0 errors=0 outcome=passed" <<<"$cross_suite_case_output"

STRICT_MALFORMED_ROOT="$TMP_DIR/strict-malformed"
new_strict_fixture "$STRICT_MALFORMED_ROOT"
cp "$STRICT_GREEN_ROOT/services/account-service/build/test-results/integrationTest/TEST-join.xml" \
  "$STRICT_MALFORMED_ROOT/services/account-service/build/test-results/integrationTest/TEST-join.xml"
cp "$STRICT_GREEN_ROOT/services/account-service/build/test-results/integrationTest/TEST-exchange.xml" \
  "$STRICT_MALFORMED_ROOT/services/account-service/build/test-results/integrationTest/TEST-exchange.xml"
printf '<testsuite name="malformed"' >"$STRICT_MALFORMED_ROOT/services/account-service/build/test-results/integrationTest/TEST-malformed.xml"
if malformed_output="$(inspect_strict "$STRICT_MALFORMED_ROOT" 2>&1)"; then
  echo "Strict inspection unexpectedly accepted malformed JUnit XML." >&2
  exit 1
fi
grep -Fq "malformed reports: 1" <<<"$malformed_output"

bootstrap_validation_output="$(
  FIREMUD_SMOKE_COMPOSE_SERVICES=$'gateway\ngame-session-service\n' \
  FIREMUD_SMOKE_NO_CACHE_SERVICES='gateway game-session-service' \
  FIREMUD_SMOKE_VALIDATE_ONLY=1 \
  bash "$BOOTSTRAP_PROOF"
)"
grep -q "Validation-only mode: compose service selector parsing succeeded." <<<"$bootstrap_validation_output"

set +e
bootstrap_invalid_output="$(
  FIREMUD_SMOKE_COMPOSE_SERVICES=$'gateway\ngame-session-service' \
  FIREMUD_SMOKE_NO_CACHE_SERVICES='spring-cloud-gateway' \
  FIREMUD_SMOKE_VALIDATE_ONLY=1 \
  bash "$BOOTSTRAP_PROOF" 2>&1
)"
bootstrap_invalid_status=$?
set -e
[[ $bootstrap_invalid_status -ne 0 ]]
grep -q "Use Docker Compose service ids here" <<<"$bootstrap_invalid_output"

python3 -m unittest discover -s "$ROOT_DIR/dev-tools/tests" -p '*gradle*test*.py'
python3 -m unittest discover -s "$ROOT_DIR/dev-tools/tests" -p 'test_gradle_compile_failure.py'

echo "gradle proof tooling contract checks passed"
