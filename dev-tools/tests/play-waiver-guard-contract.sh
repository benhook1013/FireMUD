#!/usr/bin/env bash
# Behaviour test: the PR Full-Stack Smoke terminal guard waives a failed smoke
# only for the exact known PLAY failure with successful cleanup, and only while
# a live API read shows the canonical-play-transition label.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT

python3 - "$ROOT_DIR/.github/workflows/runtime-images.yml" "$work" <<'PY'
import sys
# The wiring checks below are assertions; optimized Python would drop them.
if sys.flags.optimize:
    raise SystemExit("play-waiver guard contract must not run with PYTHONOPTIMIZE")
from pathlib import Path
import yaml

workflow = yaml.load(Path(sys.argv[1]).read_text(encoding="utf-8"), Loader=yaml.BaseLoader)
steps = workflow["jobs"]["pr-local-smoke"]["steps"]
guard, = (s for s in steps if s.get("name") == "Require successful runtime smoke and authenticated cleanup")
# The terminal guard always runs and its failure fails the job.
assert guard.get("if") in ("always()", "${{ always() }}"), guard.get("if")
assert str(guard.get("continue-on-error", "false")).lower() == "false"
assert guard["env"] == {
    "RUNTIME_SMOKE_REQUIRED": "${{ needs.image-meta.outputs.runtime_smoke_required }}",
    "RUNTIME_SMOKE_OUTCOME": "${{ steps.runtime-smoke.outcome }}",
    "RUNTIME_CLEANUP_OUTCOME": "${{ steps.runtime-cleanup.outcome }}",
    "KNOWN_PLAY_EXCEPTION_OUTCOME": "${{ steps.canonical-play-transition.outcome }}",
    "PR_NUMBER": "${{ needs.image-meta.outputs.pr_number }}",
}, guard["env"]
marker, = (s for s in steps if s.get("id") == "canonical-play-transition")
Path(sys.argv[2], "guard.js").write_text(guard["with"]["script"])
Path(sys.argv[2], "marker.txt").write_text(marker["if"])
gate, = (s for s in workflow["jobs"]["smoke-gate"]["steps"] if s.get("name") == "Require this run's runtime smoke")
# GitHub supplies needs.<job>.result only for direct dependencies.
if set(workflow["jobs"]["smoke-gate"]["needs"]) != {"changes", "image-meta", "pr-local-smoke", "pr-controller-smoke"}:
    raise SystemExit("Smoke Gate must directly need changes, image-meta and both smoke jobs")
# The enforcement runs whenever the gate executes for a runtime-scoped change.
assert gate["if"] == "${{ steps.smoke_gate_context.outputs.execute == 'true' && needs.changes.outputs.run_smoke_full == 'true' }}", gate["if"]
assert str(gate.get("continue-on-error", "false")).lower() == "false"
assert gate["env"] == {
    "IMAGE_META_RESULT": "${{ needs.image-meta.result }}",
    "LOCAL_SMOKE_RESULT": "${{ needs.pr-local-smoke.result }}",
    "CONTROLLER_SMOKE_RESULT": "${{ needs.pr-controller-smoke.result }}",
    "CONTROLLER_SMOKE_REQUIRED": "${{ needs.image-meta.outputs.controller_smoke_required }}",
}, gate["env"]
Path(sys.argv[2], "gate.sh").write_text(gate["run"])
PY

# The marker attests only the exact failure code and cleanup; labels are not read there.
for clause in "steps.runtime-smoke.outputs.known_play_failure == 'direct-backend-play-entitlement-unavailable-after-login'" \
  "steps.runtime-cleanup.outcome == 'success'" "steps.runtime-smoke.outcome == 'failure'"; do
  grep -Fq "$clause" "$work/marker.txt" || { echo "PLAY marker lacks: $clause" >&2; exit 1; }
done
# Every clause is required: no alternative branch can set the marker.
if grep -Fq '||' "$work/marker.txt"; then
  echo "PLAY marker clauses must all be required" >&2
  exit 1
fi
if grep -Fq 'labels' "$work/marker.txt"; then
  echo "PLAY marker must not read event-payload labels; the guard reads them live" >&2
  exit 1
fi

# Smoke Gate passes only on this run's successful smoke jobs.
gate() {
  IMAGE_META_RESULT="$1" LOCAL_SMOKE_RESULT="$2" CONTROLLER_SMOKE_RESULT="$3" CONTROLLER_SMOKE_REQUIRED="$4" \
    bash "$work/gate.sh" >/dev/null 2>&1
}
gate success success success true || { echo "Smoke Gate must pass on successful smoke" >&2; exit 1; }
gate success success skipped false || { echo "Smoke Gate must pass without required controller smoke" >&2; exit 1; }
for args in "success failure success true" "success success skipped true" "failure success success true" \
  "success cancelled skipped false" "success success failure false"; do
  # shellcheck disable=SC2086
  if gate $args; then echo "Smoke Gate must fail for: $args" >&2; exit 1; fi
done

node - "$work/guard.js" <<'NODE'
const assert = require("node:assert/strict");
const fs = require("node:fs");
const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;
const guard = new AsyncFunction("github", "context", "core", "process", fs.readFileSync(process.argv[2], "utf8"));

async function run(env, labels) {
  const failures = [], warnings = [], reads = [];
  const github = {rest: {pulls: {get: async args => {
    reads.push(args.pull_number);
    if (labels instanceof Error) throw labels;
    return {data: {labels}};
  }}}};
  await guard(github, {repo: {owner: "o", repo: "r"}},
    {setFailed: m => failures.push(m), warning: m => warnings.push(m)},
    {env: {RUNTIME_SMOKE_REQUIRED: "true", RUNTIME_CLEANUP_OUTCOME: "success", PR_NUMBER: "42", ...env}});
  return {failures, warnings, reads};
}
const waiver = {RUNTIME_SMOKE_OUTCOME: "failure", KNOWN_PLAY_EXCEPTION_OUTCOME: "success"};
const label = [{name: "canonical-play-transition"}];

(async () => {
  let r = await run({RUNTIME_SMOKE_OUTCOME: "success"}, []);
  assert.deepEqual([r.failures, r.reads], [[], []], "passing smoke needs no label read");
  r = await run({RUNTIME_SMOKE_REQUIRED: "false"}, []);
  assert.deepEqual(r.failures, [], "out-of-scope smoke passes");
  r = await run({RUNTIME_SMOKE_REQUIRED: ""}, []);
  assert.equal(r.failures.length, 1, "unknown scope fails");

  r = await run(waiver, label);
  assert.deepEqual([r.failures, r.reads, r.warnings.length], [[], [42], 1], "labelled exact PLAY failure is waived");
  for (const labels of [[], [{name: "preview:priority"}], null, new Error("HTTP 503")]) {
    r = await run(waiver, labels);
    assert.equal(r.failures.length, 1, `no waiver without a readable live label: ${labels}`);
  }
  for (const env of [
    {...waiver, KNOWN_PLAY_EXCEPTION_OUTCOME: "skipped"},
    {...waiver, RUNTIME_CLEANUP_OUTCOME: "failure"},
    {...waiver, RUNTIME_SMOKE_OUTCOME: "cancelled"},
    {RUNTIME_SMOKE_OUTCOME: "success", RUNTIME_CLEANUP_OUTCOME: "skipped"},
  ]) {
    r = await run(env, label);
    assert.equal(r.failures.length, 1, `must fail: ${JSON.stringify(env)}`);
  }
  console.log("PLAY waiver guard contract passed");
})().catch(error => { console.error(error); process.exitCode = 1; });
NODE
