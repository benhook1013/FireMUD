#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCRIPT="$ROOT_DIR/dev-tools/hosted/preview/preview-eligibility.py"
PREVIEW_WORKFLOW="$ROOT_DIR/.github/workflows/preview.yml"
TEMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TEMP_DIR"' EXIT

extract_workflow_step_run() {
  local step_name="$1"
  local output="$2"
  python3 - "$PREVIEW_WORKFLOW" "$step_name" "$output" <<'PY'
import sys
from pathlib import Path

import yaml

workflow = yaml.safe_load(Path(sys.argv[1]).read_text(encoding="utf-8"))
matches = [
    step
    for job in workflow["jobs"].values()
    for step in job.get("steps", [])
    if step.get("name") == sys.argv[2]
]
if len(matches) != 1:
    raise SystemExit(
        f"expected exactly one workflow step named {sys.argv[2]!r}, found {len(matches)}"
    )
Path(sys.argv[3]).write_text(matches[0]["run"], encoding="utf-8")
PY
}

revalidate_deploy() {
  local pull_request_json="$1"
  printf '%s' "$pull_request_json" | python3 "$SCRIPT" \
    --revalidate-deploy \
    --expected-repository example/FireMUD \
    --expected-head-sha aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
}

revalidate_cleanup() {
  local pull_request_json="$1"
  printf '%s' "$pull_request_json" | python3 "$SCRIPT" \
    --revalidate-cleanup \
    --expected-repository example/FireMUD \
    --expected-head-sha aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
}

revalidate_open_cleanup() {
  local pull_request_json="$1"
  printf '%s' "$pull_request_json" | python3 "$SCRIPT" \
    --revalidate-open-cleanup \
    --expected-repository example/FireMUD \
    --expected-head-sha aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
}

assert_revalidation_refused() {
  local mode="$1"
  local pull_request_json="$2"
  local expected_reason="$3"
  local output

  if output="$(python3 "$SCRIPT" "$mode" \
    --expected-repository example/FireMUD \
    --expected-head-sha aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
    <<<"$pull_request_json")"; then
    echo "Revalidation unexpectedly accepted: $pull_request_json" >&2
    exit 1
  fi
  if [[ "$output" != "$expected_reason" ]]; then
    echo "Expected refusal '$expected_reason', got '$output'" >&2
    exit 1
  fi
}

valid_pull_request='{"state":"open","head":{"sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","repo":{"full_name":"example/FireMUD"}},"base":{"sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","ref":"develop","repo":{"full_name":"example/FireMUD"}},"user":{"login":"human"},"labels":[],"mergeable":true,"mergeable_state":"clean"}'
revalidate_deploy "$valid_pull_request"
valid_mixed_case_pull_request='{"state":"open","head":{"sha":"AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA","repo":{"full_name":"example/FireMUD"}},"base":{"ref":"develop","repo":{"full_name":"example/FireMUD"}},"user":{"login":"human"},"labels":[]}'
revalidate_deploy "$valid_mixed_case_pull_request"
valid_automation_pull_request='{"state":"open","head":{"sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","repo":{"full_name":"example/FireMUD"}},"base":{"ref":"develop","repo":{"full_name":"example/FireMUD"}},"user":{"login":"github-actions[bot]"},"labels":[]}'
revalidate_deploy "$valid_automation_pull_request"
valid_cleanup_pull_request='{"state":"closed","head":{"sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","repo":{"full_name":"example/FireMUD"}}}'
revalidate_cleanup "$valid_cleanup_pull_request"
revalidate_open_cleanup "$valid_pull_request"
assert_revalidation_refused \
  --revalidate-open-cleanup \
  "$valid_cleanup_pull_request" \
  'pull request is not open (state=closed)'
assert_revalidation_refused \
  --revalidate-open-cleanup \
  '{"state":"open","head":{"sha":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","repo":{"full_name":"example/FireMUD"}}}' \
  'head is stale (expected=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa, current=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb)'
if cleanup_refusal="$(revalidate_cleanup "$valid_pull_request")"; then
  echo "Cleanup revalidation unexpectedly accepted an open pull request" >&2
  exit 1
fi
test "$cleanup_refusal" = 'pull request is not closed (state=open)'
if cleanup_refusal="$(revalidate_cleanup '{"state":"closed","head":{"sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","repo":{"full_name":"fork/FireMUD"}}}')"; then
  echo "Cleanup revalidation unexpectedly accepted an untrusted head repository" >&2
  exit 1
fi
test "$cleanup_refusal" = \
  'head repository is not trusted (expected=example/FireMUD, current=fork/FireMUD)'
if invalid_expected_output="$(
  printf '%s' "$valid_pull_request" | python3 "$SCRIPT" \
    --revalidate-deploy \
    --expected-repository example/FireMUD \
    --expected-head-sha head-123
)"; then
  echo "Revalidation unexpectedly accepted a noncanonical expected head SHA" >&2
  exit 1
fi
test "$invalid_expected_output" = 'expected head SHA must be exactly 40 hexadecimal characters'
if invalid_expected_closed_output="$(
  printf '%s' "$valid_cleanup_pull_request" | python3 "$SCRIPT" \
    --revalidate-deploy \
    --expected-repository example/FireMUD \
    --expected-head-sha head-123
)"; then
  echo "Revalidation unexpectedly accepted a noncanonical expected head SHA for a closed PR" >&2
  exit 1
fi
test "$invalid_expected_closed_output" = \
  'expected head SHA must be exactly 40 hexadecimal characters'

assert_revalidation_refused \
  --revalidate-deploy \
  '{not-json' \
  'current pull request metadata is malformed'
assert_revalidation_refused \
  --revalidate-deploy \
  '[]' \
  'current pull request metadata is malformed'
assert_revalidation_refused \
  --revalidate-deploy \
  '{"state":"closed","head":{"sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","repo":{"full_name":"example/FireMUD"}},"base":{"ref":"develop","repo":{"full_name":"example/FireMUD"}},"user":{"login":"human"},"labels":[]}' \
  'pull request is not open (state=closed)'
assert_revalidation_refused \
  --revalidate-deploy \
  '{"state":"open","head":{"sha":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","repo":{"full_name":"example/FireMUD"}},"base":{"ref":"develop","repo":{"full_name":"example/FireMUD"}},"user":{"login":"human"},"labels":[]}' \
  'head is stale (expected=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa, current=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb)'
assert_revalidation_refused \
  --revalidate-deploy \
  '{"state":"open","head":{"sha":"not-a-sha","repo":{"full_name":"example/FireMUD"}},"base":{"ref":"develop","repo":{"full_name":"example/FireMUD"}},"user":{"login":"human"},"labels":[]}' \
  'head is stale (expected=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa, current=not-a-sha)'
assert_revalidation_refused \
  --revalidate-deploy \
  '{"state":"open","head":{"sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","repo":{"full_name":"fork/FireMUD"}},"base":{"ref":"develop","repo":{"full_name":"example/FireMUD"}},"user":{"login":"human"},"labels":[]}' \
  'head repository is not trusted (expected=example/FireMUD, current=fork/FireMUD)'
assert_revalidation_refused \
  --revalidate-deploy \
  '{"state":"open","head":{"sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","repo":{"full_name":"example/FireMUD"}},"base":{"ref":"develop","repo":{"full_name":"example/FireMUD"}},"user":{"login":"human"},"labels":null}' \
  'label metadata is malformed'
assert_revalidation_refused \
  --revalidate-deploy \
  '{"state":"open","head":{"sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","repo":{"full_name":"example/FireMUD"}},"base":{"ref":"feature/stack","repo":{"full_name":"example/FireMUD"}},"user":{"login":"human"},"labels":[]}' \
  'target is not preview-eligible (reason=unsupported-base-branch)'
assert_revalidation_refused \
  --revalidate-deploy \
  '{"state":"open","head":{"sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","repo":{"full_name":"example/FireMUD"}},"base":{"ref":"develop","repo":{"full_name":"example/FireMUD"}},"user":{"login":"dependabot[bot]"},"labels":[]}' \
  'target is not preview-eligible (reason=dependency-bot)'
assert_revalidation_refused \
  --revalidate-cleanup \
  '{not-json' \
  'current pull request metadata is malformed'
assert_revalidation_refused \
  --revalidate-cleanup \
  '[]' \
  'current pull request metadata is malformed'
for malformed_author_pull_request in \
  '{"state":"open","head":{"sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","repo":{"full_name":"example/FireMUD"}},"base":{"ref":"develop","repo":{"full_name":"example/FireMUD"}},"labels":[]}' \
  '{"state":"open","head":{"sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","repo":{"full_name":"example/FireMUD"}},"base":{"ref":"develop","repo":{"full_name":"example/FireMUD"}},"user":null,"labels":[]}' \
  '{"state":"open","head":{"sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","repo":{"full_name":"example/FireMUD"}},"base":{"ref":"develop","repo":{"full_name":"example/FireMUD"}},"user":{"login":42},"labels":[]}' \
  '{"state":"open","head":{"sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","repo":{"full_name":"example/FireMUD"}},"base":{"ref":"develop","repo":{"full_name":"example/FireMUD"}},"user":{"login":""},"labels":[]}'
do
  assert_revalidation_refused \
    --revalidate-deploy \
    "$malformed_author_pull_request" \
    'current pull request metadata is malformed (user.login must be a non-empty string)'
done

inspect_priority="$(python3 "$SCRIPT" --inspect-labels --labels-json '[{"name":"preview:priority"},{"name":"quote\"slash\\label"}]')"
grep -q '^labels_valid=true$' <<<"$inspect_priority"
grep -q '^priority=true$' <<<"$inspect_priority"

if python3 "$SCRIPT" --inspect-labels \
  >"$TEMP_DIR/inspect-missing-labels.out" 2>"$TEMP_DIR/inspect-missing-labels.err"; then
  echo "Label inspection accepted a missing --labels-json argument" >&2
  exit 1
fi
grep -Fq 'the following arguments are required: --labels-json' \
  "$TEMP_DIR/inspect-missing-labels.err"

for unrelated_inspection_argument in \
  '--operation deploy' '--state open' '--base-ref develop' '--author human' \
  '--expected-repository example/FireMUD' \
  '--expected-head-sha aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa'; do
  read -r -a unrelated_inspection_fields <<<"$unrelated_inspection_argument"
  if python3 "$SCRIPT" --inspect-labels --labels-json '[]' \
    "${unrelated_inspection_fields[@]}" \
    >"$TEMP_DIR/inspect-unrelated.out" 2>"$TEMP_DIR/inspect-unrelated.err"; then
    echo "Label inspection accepted unrelated argument: $unrelated_inspection_argument" >&2
    exit 1
  fi
  grep -Fq -- "--inspect-labels cannot be combined with: ${unrelated_inspection_fields[0]}" \
    "$TEMP_DIR/inspect-unrelated.err"
done

priority_labels_base64="$(printf '%s' '[{"name":"preview:priority"}]' | base64 | tr -d '\n')"
ordinary_labels_base64="$(printf '%s' '[{"name":"ordinary"}]' | base64 | tr -d '\n')"
batch_candidates="$({
  printf '901\thead-901\tfork/FireMUD\thuman\tdevelop\topen\tnot-base64!\n'
  printf '902\t2222222222222222222222222222222222222222\texample/FireMUD\thuman\tdevelop\topen\t%s\n' "$ordinary_labels_base64"
  printf '903\t3333333333333333333333333333333333333333\texample/FireMUD\thuman\tdevelop\topen\t%s\n' "$priority_labels_base64"
  printf '904\t4444444444444444444444444444444444444444\texample/FireMUD\thuman\tmain\topen\t%s\n' "$priority_labels_base64"
} | python3 "$SCRIPT" --batch-deploy-candidates --expected-repository example/FireMUD)"
test "$batch_candidates" = $'903\t3333333333333333333333333333333333333333\n904\t4444444444444444444444444444444444444444'

for unrelated_batch_argument in \
  '--operation deploy' '--state open' '--base-ref develop' '--author human' \
  '--labels-json []' \
  '--expected-head-sha aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa'; do
  read -r -a unrelated_batch_fields <<<"$unrelated_batch_argument"
  if python3 "$SCRIPT" --batch-deploy-candidates \
    --expected-repository example/FireMUD \
    "${unrelated_batch_fields[@]}" \
    </dev/null \
    >"$TEMP_DIR/batch-unrelated.out" 2>"$TEMP_DIR/batch-unrelated.err"; then
    echo "Batch eligibility accepted unrelated argument: $unrelated_batch_argument" >&2
    exit 1
  fi
  grep -Fq -- \
    "--batch-deploy-candidates cannot be combined with: ${unrelated_batch_fields[0]}" \
    "$TEMP_DIR/batch-unrelated.err"
done

if printf '905\t5555555555555555555555555555555555555555\texample/FireMUD\thuman\tdevelop\topen\tnot-base64!\n' |
  python3 "$SCRIPT" --batch-deploy-candidates --expected-repository example/FireMUD \
    >"$TEMP_DIR/batch-malformed.out" 2>"$TEMP_DIR/batch-malformed.err"; then
  echo "Batch eligibility accepted malformed same-repository label transport" >&2
  exit 1
fi
grep -Fxq 'candidate PR #905 has malformed label transport' "$TEMP_DIR/batch-malformed.err"

malformed_labels_base64="$(printf '%s' '{}' | base64 | tr -d '\n')"
if printf '905\t5555555555555555555555555555555555555555\texample/FireMUD\thuman\tdevelop\topen\t%s\n' "$malformed_labels_base64" |
  python3 "$SCRIPT" --batch-deploy-candidates --expected-repository example/FireMUD \
    >"$TEMP_DIR/batch-malformed-metadata.out" 2>"$TEMP_DIR/batch-malformed-metadata.err"; then
  echo "Batch eligibility accepted malformed same-repository label metadata" >&2
  exit 1
fi
grep -Fxq 'candidate PR #905 has malformed label metadata' \
  "$TEMP_DIR/batch-malformed-metadata.err"

if printf '906\tnot-a-commit-sha\texample/FireMUD\thuman\tdevelop\topen\t%s\n' "$priority_labels_base64" |
  python3 "$SCRIPT" --batch-deploy-candidates --expected-repository example/FireMUD \
    >"$TEMP_DIR/batch-malformed-head.out" 2>"$TEMP_DIR/batch-malformed-head.err"; then
  echo "Batch eligibility accepted a malformed same-repository head SHA" >&2
  exit 1
fi
grep -Fxq 'candidate row 1 has malformed PR identity' "$TEMP_DIR/batch-malformed-head.err"

python3 - "$priority_labels_base64" >"$TEMP_DIR/batch-limit-input" <<'PY'
import sys

for number in range(1, 1001):
    print(
        f"{number}\t{number:040x}\texample/FireMUD\thuman\tdevelop\topen\t{sys.argv[1]}"
    )
PY
python3 "$SCRIPT" --batch-deploy-candidates --expected-repository example/FireMUD \
  <"$TEMP_DIR/batch-limit-input" \
  >"$TEMP_DIR/batch-limit.out" 2>"$TEMP_DIR/batch-limit.err"
test "$(wc -l <"$TEMP_DIR/batch-limit.out")" -eq 1000
test ! -s "$TEMP_DIR/batch-limit.err"

python3 - "$priority_labels_base64" >"$TEMP_DIR/batch-overflow-input" <<'PY'
import sys

for number in range(1, 1002):
    print(
        f"{number}\t{number:040x}\texample/FireMUD\thuman\tdevelop\topen\t{sys.argv[1]}"
    )
PY
if python3 "$SCRIPT" --batch-deploy-candidates --expected-repository example/FireMUD \
  <"$TEMP_DIR/batch-overflow-input" \
  >"$TEMP_DIR/batch-overflow.out" 2>"$TEMP_DIR/batch-overflow.err"; then
  echo "Batch eligibility accepted more than 1,000 candidates" >&2
  exit 1
fi
grep -Fxq 'candidate limit exceeded (1000)' "$TEMP_DIR/batch-overflow.err"

assert_conflicting_modes_refused() {
  local conflicting_output

  if conflicting_output="$(python3 "$SCRIPT" "$@" \
    --labels-json '[]' \
    --expected-repository example/FireMUD \
    --expected-head-sha aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
    </dev/null 2>&1)"; then
    echo "Conflicting preview eligibility modes were unexpectedly accepted: $*" >&2
    exit 1
  fi
  grep -q 'not allowed with argument' <<<"$conflicting_output"
}

assert_conflicting_modes_refused --inspect-labels --revalidate-deploy
assert_conflicting_modes_refused --revalidate-deploy --inspect-labels
assert_conflicting_modes_refused --revalidate-deploy --revalidate-cleanup
assert_conflicting_modes_refused --batch-deploy-candidates --inspect-labels

assert_revalidation_argument_refused() {
  local mode="$1"
  local supplied_argument="$2"
  local output
  local -a argument_fields
  read -r -a argument_fields <<<"$supplied_argument"
  if output="$(python3 "$SCRIPT" "$mode" "${argument_fields[@]}" \
    --expected-repository example/FireMUD \
    --expected-head-sha aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
    </dev/null 2>&1)"; then
    echo "Revalidation accepted an evaluator-only argument: $mode $supplied_argument" >&2
    exit 1
  fi
  grep -Fq -- "$mode cannot be combined with: ${argument_fields[0]}" <<<"$output"
}

for revalidation_mode in --revalidate-deploy --revalidate-cleanup; do
  for evaluator_argument in \
    '--operation deploy' '--state open' '--base-ref develop' '--author human' \
    '--labels-json []'; do
    assert_revalidation_argument_refused "$revalidation_mode" "$evaluator_argument"
  done
done

if python3 "$SCRIPT" \
  --operation deploy \
  --state open \
  --base-ref develop \
  --author human \
  >"$TEMP_DIR/evaluate-missing-labels.out" 2>"$TEMP_DIR/evaluate-missing-labels.err"; then
  echo "Default eligibility evaluation accepted a missing --labels-json argument" >&2
  exit 1
fi
grep -Fq 'the following arguments are required: --labels-json' \
  "$TEMP_DIR/evaluate-missing-labels.err"

for malformed_labels in 'null' '{}' '[{"name":1}]' '{not-json'; do
  inspect_malformed="$(python3 "$SCRIPT" --inspect-labels --labels-json "$malformed_labels")"
  grep -q '^labels_valid=false$' <<<"$inspect_malformed"
  grep -q '^priority=false$' <<<"$inspect_malformed"
done

target_metadata_run="$TEMP_DIR/target-metadata.sh"
eligibility_run="$TEMP_DIR/eligibility.sh"
extract_workflow_step_run "Resolve preview target metadata" "$target_metadata_run"
extract_workflow_step_run "Resolve preview eligibility" "$eligibility_run"

run_workflow_eligibility() {
  local metadata_output="$1"
  local output="$2"
  local state base_ref author labels_json
  state="$(sed -n 's/^state=//p' "$metadata_output")"
  base_ref="$(sed -n 's/^base_ref=//p' "$metadata_output")"
  author="$(sed -n 's/^author=//p' "$metadata_output")"
  labels_json="$(sed -n 's/^labels_json=//p' "$metadata_output")"
  (
    cd "$ROOT_DIR"
    DERIVED_ACTION=deploy \
      TARGET_STATE="$state" \
      TARGET_BASE_REF="$base_ref" \
      TARGET_AUTHOR="$author" \
      TARGET_LABELS_JSON="$labels_json" \
      GITHUB_OUTPUT="$output" \
      bash "$eligibility_run"
  )
}

python3 - "$PREVIEW_WORKFLOW" <<'PY'
import sys
from pathlib import Path
import yaml

workflow = yaml.safe_load(Path(sys.argv[1]).read_text(encoding="utf-8"))
steps = [step for job in workflow["jobs"].values() for step in job.get("steps", [])]
metadata = [step for step in steps if step.get("id") == "target-metadata"]
eligibility = [step for step in steps if step.get("name") == "Resolve preview eligibility"]
if len(metadata) != 1 or metadata[0].get("env", {}).get("DERIVED_BASE_REF") != "${{ steps.derive.outputs.base_ref }}":
    raise SystemExit("preview target metadata must bind the base ref from the verified derive outputs")
if len(eligibility) != 1 or eligibility[0].get("env", {}).get("TARGET_BASE_REF") != "${{ steps.target-metadata.outputs.base_ref }}":
    raise SystemExit("preview eligibility must consume the base ref resolved from the live PR tuple")
PY

event_metadata_output="$TEMP_DIR/event-metadata.out"
(
  cd "$ROOT_DIR"
  TARGET_METADATA_JSON='{"state":"open","author":"human","labels":[{"name":"preview:priority"},{"name":"quote\"slash\\label"}]}' \
    DERIVED_BASE_REF=develop \
    GITHUB_OUTPUT="$event_metadata_output" \
    bash "$target_metadata_run"
)
event_labels_json="$(sed -n 's/^labels_json=//p' "$event_metadata_output")"
test "$event_labels_json" = '[{"name":"preview:priority"},{"name":"quote\"slash\\label"}]'

event_eligibility_output="$TEMP_DIR/event-eligibility.out"
run_workflow_eligibility "$event_metadata_output" "$event_eligibility_output"
grep -qx 'eligible=true' "$event_eligibility_output"
grep -qx 'reason=eligible' "$event_eligibility_output"
grep -qx 'priority=true' "$event_eligibility_output"

malformed_event_metadata_output="$TEMP_DIR/malformed-event-metadata.out"
(
  cd "$ROOT_DIR"
  TARGET_METADATA_JSON='{"state":"open","author":"human","labels":{}}' \
    DERIVED_BASE_REF=develop \
    GITHUB_OUTPUT="$malformed_event_metadata_output" \
    bash "$target_metadata_run"
)
malformed_event_labels_json="$(sed -n 's/^labels_json=//p' "$malformed_event_metadata_output")"
test "$malformed_event_labels_json" = '{}'
malformed_event_eligibility_output="$TEMP_DIR/malformed-event-eligibility.out"
run_workflow_eligibility \
  "$malformed_event_metadata_output" \
  "$malformed_event_eligibility_output"
grep -qx 'eligible=false' "$malformed_event_eligibility_output"
grep -qx 'reason=malformed-label-metadata' "$malformed_event_eligibility_output"
grep -qx 'priority=false' "$malformed_event_eligibility_output"

mkdir -p "$TEMP_DIR/bin"
cat > "$TEMP_DIR/bin/gh" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
printf '%s\n' "$*" >> "$FAKE_GH_LOG"
if [[ "${2:-}" == */git/ref/heads/* ]]; then
  printf '%s' "${FAKE_BASE_REF_JSON:?}"
else
  printf '%s' "$FAKE_PULL_REQUEST_JSON"
fi
EOF
chmod +x "$TEMP_DIR/bin/gh"

revalidation_helper="$ROOT_DIR/dev-tools/hosted/preview/revalidate-preview-deploy.sh"
# shellcheck disable=SC2016 # Match literal helper source.
grep -Fq -- 'echo "::error::Refusing preview deploy for PR #${pr_number}: $1"' \
  "$revalidation_helper"
# shellcheck disable=SC2016 # Match literal helper source.
grep -Fq -- 'echo "Refusing preview deploy for PR #${pr_number}: $1" >&2' \
  "$revalidation_helper"
if GITHUB_REPOSITORY=example/FireMUD \
  GH_TOKEN=test-token \
  FAKE_GH_LOG="$TEMP_DIR/revalidate-gh.log" \
  FAKE_PULL_REQUEST_JSON="$valid_pull_request" \
  FAKE_BASE_REF_JSON='{"object":{"sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}}' \
  PATH="$TEMP_DIR/bin:$PATH" \
  bash "$revalidation_helper" 42 head-123 \
  >"$TEMP_DIR/invalid-shell-revalidation.out" \
  2>"$TEMP_DIR/invalid-shell-revalidation.err"; then
  echo "revalidate-preview-deploy accepted a noncanonical expected head SHA" >&2
  exit 1
fi
grep -Fxq 'expected head SHA must be exactly 40 hexadecimal characters' \
  "$TEMP_DIR/invalid-shell-revalidation.err"
test ! -e "$TEMP_DIR/revalidate-gh.log"

if GITHUB_REPOSITORY=example/FireMUD \
  GH_TOKEN=test-token \
  FAKE_GH_LOG="$TEMP_DIR/refused-gh.log" \
  FAKE_PULL_REQUEST_JSON='not-json' \
  PATH="$TEMP_DIR/bin:$PATH" \
  bash "$revalidation_helper" 42 aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
  >"$TEMP_DIR/refused.stdout" \
  2>"$TEMP_DIR/refused.stderr"; then
  echo "revalidate-preview-deploy accepted malformed pull request metadata" >&2
  exit 1
fi
grep -Fxq \
  '::error::Refusing preview deploy for PR #42: current pull request metadata is malformed' \
  "$TEMP_DIR/refused.stdout"
grep -Fxq \
  'Refusing preview deploy for PR #42: current pull request metadata is malformed' \
  "$TEMP_DIR/refused.stderr"
grep -Fxq 'api repos/example/FireMUD/pulls/42' "$TEMP_DIR/refused-gh.log"
test "$(wc -l <"$TEMP_DIR/refused-gh.log")" -eq 1

GITHUB_REPOSITORY=example/FireMUD \
  GH_TOKEN=test-token \
  FAKE_GH_LOG="$TEMP_DIR/cleanup-gh.log" \
  FAKE_PULL_REQUEST_JSON="$valid_cleanup_pull_request" \
  PATH="$TEMP_DIR/bin:$PATH" \
  bash "$revalidation_helper" --cleanup 42 aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
grep -Fxq 'api repos/example/FireMUD/pulls/42' "$TEMP_DIR/cleanup-gh.log"
test "$(wc -l <"$TEMP_DIR/cleanup-gh.log")" -eq 1

if GITHUB_REPOSITORY=example/FireMUD \
  GH_TOKEN=test-token \
  FAKE_GH_LOG="$TEMP_DIR/reopened-gh.log" \
  FAKE_PULL_REQUEST_JSON="$valid_pull_request" \
  FAKE_BASE_REF_JSON='{"object":{"sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}}' \
  PATH="$TEMP_DIR/bin:$PATH" \
  bash "$revalidation_helper" --cleanup 42 aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
  >"$TEMP_DIR/reopened.stdout" \
  2>"$TEMP_DIR/reopened.stderr"; then
  echo "revalidate-preview-deploy cleanup mode accepted an open pull request" >&2
  exit 1
fi
grep -Fxq \
  '::error::Refusing preview cleanup for PR #42: pull request is not closed (state=open)' \
  "$TEMP_DIR/reopened.stdout"
grep -Fxq \
  'Refusing preview cleanup for PR #42: pull request is not closed (state=open)' \
  "$TEMP_DIR/reopened.stderr"
grep -Fxq 'api repos/example/FireMUD/pulls/42' "$TEMP_DIR/reopened-gh.log"
test "$(wc -l <"$TEMP_DIR/reopened-gh.log")" -eq 1

# The event's base may be the other branch after a queued retarget. Use only
# the live base and labels captured by the tuple resolver.
for live_base_ref in develop feature/stack; do
  retarget_metadata="$TEMP_DIR/retarget-${live_base_ref##*/}.out"
  retarget_eligibility="$TEMP_DIR/retarget-${live_base_ref##*/}.eligibility"
  PR_BASE_REF=feature/stack
  if [[ "$live_base_ref" == feature/stack ]]; then PR_BASE_REF=develop; fi
  TARGET_METADATA_JSON='{"state":"open","author":"human","labels":[]}' \
    DERIVED_BASE_REF="$live_base_ref" PR_BASE_REF="$PR_BASE_REF" \
    GITHUB_OUTPUT="$retarget_metadata" PATH="$TEMP_DIR/bin:$PATH" bash "$target_metadata_run"
  grep -Fxq "base_ref=$live_base_ref" "$retarget_metadata"
  run_workflow_eligibility "$retarget_metadata" "$retarget_eligibility"
  if [[ "$live_base_ref" == develop ]]; then
    grep -Fxq 'eligible=true' "$retarget_eligibility"
  else
    grep -Fxq 'reason=unsupported-base-branch' "$retarget_eligibility"
  fi
done

deploy_open="$(python3 "$SCRIPT" --operation deploy --state open --base-ref develop --author benhook1013 --labels-json '[]')"
grep -q '^eligible=true$' <<<"$deploy_open"
grep -q '^reason=eligible$' <<<"$deploy_open"
grep -q '^priority=false$' <<<"$deploy_open"

deploy_stacked="$(python3 "$SCRIPT" --operation deploy --state open --base-ref feature/design-and-mvp --author benhook1013 --labels-json '[]')"
grep -q '^eligible=false$' <<<"$deploy_stacked"
grep -q '^reason=unsupported-base-branch$' <<<"$deploy_stacked"
grep -q '^priority=false$' <<<"$deploy_stacked"

deploy_stacked_priority="$(python3 "$SCRIPT" --operation deploy --state open --base-ref feature/design-and-mvp --author benhook1013 --labels-json '[{"name":"preview:priority"}]')"
grep -q '^eligible=true$' <<<"$deploy_stacked_priority"
grep -q '^reason=eligible$' <<<"$deploy_stacked_priority"
grep -q '^priority=true$' <<<"$deploy_stacked_priority"

deploy_dependency_bot="$(python3 "$SCRIPT" --operation deploy --state open --base-ref develop --author 'renovate[bot]' --labels-json '[]')"
grep -q '^eligible=false$' <<<"$deploy_dependency_bot"
grep -q '^reason=dependency-bot$' <<<"$deploy_dependency_bot"
grep -q '^priority=false$' <<<"$deploy_dependency_bot"

retain_closed="$(python3 "$SCRIPT" --operation retain --state closed --base-ref develop --author benhook1013 --labels-json '[]')"
grep -q '^eligible=false$' <<<"$retain_closed"
grep -q '^reason=pr-not-open$' <<<"$retain_closed"

destroy_closed="$(python3 "$SCRIPT" --operation destroy --state closed --base-ref develop --author benhook1013 --labels-json '[]')"
grep -q '^eligible=true$' <<<"$destroy_closed"
grep -q '^reason=eligible$' <<<"$destroy_closed"

destroy_unsupported_base="$(python3 "$SCRIPT" --operation destroy --state closed --base-ref feature/design-and-mvp --author benhook1013 --labels-json '[]')"
grep -q '^eligible=true$' <<<"$destroy_unsupported_base"
grep -q '^reason=eligible$' <<<"$destroy_unsupported_base"

destroy_unlabelled_stacked="$(python3 "$SCRIPT" --operation destroy --state closed --base-ref feature/design-and-mvp --author benhook1013 --labels-json '[]')"
grep -q '^eligible=true$' <<<"$destroy_unlabelled_stacked"
grep -q '^reason=eligible$' <<<"$destroy_unlabelled_stacked"

destroy_dependency_bot="$(python3 "$SCRIPT" --operation destroy --state closed --base-ref develop --author 'renovate[bot]' --labels-json '[]')"
grep -q '^eligible=false$' <<<"$destroy_dependency_bot"
grep -q '^reason=dependency-bot$' <<<"$destroy_dependency_bot"

unknown_label_deploy="$(python3 "$SCRIPT" --operation deploy --state open --base-ref develop --author benhook1013 --labels-json '[{"name":"custom:label"}]')"
grep -q '^eligible=true$' <<<"$unknown_label_deploy"
grep -q '^reason=eligible$' <<<"$unknown_label_deploy"
grep -q '^priority=false$' <<<"$unknown_label_deploy"

stacked_priority_revalidated='{"state":"open","head":{"sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","repo":{"full_name":"example/FireMUD"}},"base":{"ref":"feature/design-and-mvp","repo":{"full_name":"example/FireMUD"}},"user":{"login":"human"},"labels":[{"name":"preview:priority"}]}'
revalidate_deploy "$stacked_priority_revalidated"
assert_revalidation_refused \
  --revalidate-deploy \
  '{"state":"open","head":{"sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","repo":{"full_name":"example/FireMUD"}},"base":{"ref":"feature/design-and-mvp","repo":{"full_name":"fork/FireMUD"}},"user":{"login":"human"},"labels":[{"name":"preview:priority"}]}' \
  'base repository is not trusted (expected=example/FireMUD, current=fork/FireMUD)'

malformed_deploy="$(python3 "$SCRIPT" --operation deploy --state open --base-ref develop --author benhook1013 --labels-json '{"name":"custom:label"}')"
grep -q '^eligible=false$' <<<"$malformed_deploy"
grep -q '^reason=malformed-label-metadata$' <<<"$malformed_deploy"
grep -q '^priority=false$' <<<"$malformed_deploy"

malformed_retain="$(python3 "$SCRIPT" --operation retain --state open --base-ref develop --author benhook1013 --labels-json '{"name":"custom:label"}')"
grep -q '^eligible=false$' <<<"$malformed_retain"
grep -q '^reason=malformed-label-metadata$' <<<"$malformed_retain"

invalid_json_retain="$(python3 "$SCRIPT" --operation retain --state open --base-ref develop --author benhook1013 --labels-json '{not-json')"
grep -q '^eligible=false$' <<<"$invalid_json_retain"
grep -q '^reason=malformed-label-metadata$' <<<"$invalid_json_retain"

malformed_destroy="$(python3 "$SCRIPT" --operation destroy --state closed --base-ref develop --author benhook1013 --labels-json '{"name":"custom:label"}')"
grep -q '^eligible=true$' <<<"$malformed_destroy"
grep -q '^reason=eligible$' <<<"$malformed_destroy"

echo "preview eligibility contract checks passed"
