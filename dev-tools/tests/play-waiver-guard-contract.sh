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
    "RUNTIME_HELD_PLAY_PHASE": "${{ steps.runtime-smoke.outputs.held_play_phase }}",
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

metadata = workflow["jobs"]["image-meta"]
assert metadata["concurrency"] == {
    "group": "runtime-smoke-admission-${{ github.event_name == 'pull_request' && format('pr-{0}-merge-{1}', github.event.pull_request.number, github.sha) || format('run-{0}', github.run_id) }}",
    "cancel-in-progress": "false",
    "queue": "max",
}
election, = (step for step in metadata["steps"] if step.get("id") == "smoke_admission")
assert metadata["outputs"]["smoke_owner"] == "${{ steps.smoke_admission.outputs.owner }}"
assert election["if"] == "${{ github.event_name == 'pull_request' && steps.meta.outputs.head_current == 'true' }}"
assert metadata["steps"][-1]["name"] == "Admit native Smoke ${{ steps.smoke_admission.outputs.identity }}"
assert metadata["steps"][-1]["if"] == "${{ steps.smoke_admission.outputs.identity != '' && steps.smoke_admission.outputs.owner == '' }}"
follower, = (step for step in workflow["jobs"]["smoke-gate"]["steps"] if step.get("id") == "smoke_follower")
protected_primary = (
    "(github.event.action != 'labeled' && (github.event.pull_request.base.ref == 'main' "
    "|| github.event.pull_request.base.ref == 'develop'))"
)
assert workflow["jobs"]["smoke-gate"]["name"] == (
    follower["if"][:-3] + " && 'Smoke duplicate follower' || " + protected_primary
    + " && 'Smoke Gate' || 'Optional stacked Smoke' }}"
)
assert follower["env"]["SMOKE_OWNER"] == "${{ needs.image-meta.outputs.smoke_owner }}"
assert "$SMOKE_OWNER" in follower["run"]
for job_id in ("pr-local-smoke", "pr-controller-smoke"):
    condition = workflow["jobs"][job_id]["if"]
    assert "&& (github.run_attempt != '1' || needs.image-meta.outputs.smoke_owner == '')" in condition
    assert "(github.event_name == 'repository_dispatch' && needs.image-meta.outputs.skip_build == 'false')" in condition
Path(sys.argv[2], "smoke-admission.js").write_text(election["with"]["script"])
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

node - "$work/smoke-admission.js" <<'NODE'
const assert = require("node:assert/strict");
const fs = require("node:fs");
const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;
const elect = new AsyncFunction("github", "context", "core", "process", "require", fs.readFileSync(process.argv[2], "utf8"));

const repo = {full_name: "o/r"};
const base = {ref: "Stack/Base", sha: "a".repeat(40), repo};
const head = {ref: "stack/child", sha: "b".repeat(40), repo};
const merge = "c".repeat(40);
const path = ".github/workflows/runtime-images.yml";
const ref = "refs/pull/42/merge";
const pr = {number: 42, state: "open", base, head, merge_commit_sha: merge, labels: []};
const context = {
  eventName: "pull_request", ref, sha: merge, repo: {owner: "o", repo: "r"}, runId: 100,
  payload: {repository: repo, pull_request: pr, action: "synchronize"},
};
const env = {
  VERIFIED_MERGE_SHA: merge, WORKFLOW_SHA: merge, WORKFLOW_REF: `o/r/${path}@${ref}`,
  RUNTIME_SMOKE_REQUIRED: "true", CONTROLLER_SMOKE_REQUIRED: "false", GITHUB_RUN_ATTEMPT: "1",
};
const current = {
  id: 100, workflow_id: 14, path, repository: repo, head_repository: repo,
  head_branch: head.ref, head_sha: head.sha, event: "pull_request", run_attempt: 1,
  display_title: `Build Runtime Images pr-42 base-${base.sha} head-${head.sha} merge-${merge} mode-required`,
  created_at: "2026-12-10T12:10:00Z", status: "in_progress", conclusion: null,
};
const earlier = {...current, id: 90, created_at: "2026-12-10T12:09:00Z"};
const earliest = {...earlier, id: 91, created_at: "2026-12-10T12:08:00Z"};

function attested(run, identity) {
  return {
    name: "Derive Runtime Image Metadata", run_id: run.id, run_attempt: 1, head_sha: head.sha,
    status: "completed", conclusion: "success",
    steps: [{name: `Admit native Smoke ${identity}`, status: "completed", conclusion: "success"}],
  };
}

async function decide(options = {}) {
  const outputs = {};
  const matched = options.runs ?? [current];
  const actions = {
    listWorkflowRuns: async () => ({data: {workflow_runs: matched, total_count: options.total ?? matched.length}}),
    listJobsForWorkflowRunAttempt: async ({run_id: id}) => {
      if (options.failLookup) throw new Error("unavailable");
      const jobs = options.jobs?.[id] ?? [];
      return {data: {jobs, total_count: jobs.length}};
    },
    getWorkflowRun: async ({run_id: id}) => ({data: options.fresh?.[id] ?? matched.find(run => run.id === id)}),
  };
  const github = {rest: {actions, pulls: {get: async () => ({data: options.live ?? pr})}}};
  await elect(github, options.context ?? context,
    {setOutput: (name, value) => { outputs[name] = value; }, warning: () => {}},
    {env: {...env, ...options.env}}, require);
  return outputs;
}

(async () => {
  const {identity} = await decide();
  assert.match(identity, /^[0-9a-f]{64}$/);
  const later = {...current, id: 101, created_at: "2026-12-10T12:11:00Z"};
  const second = {runs: [current, earlier], jobs: {[earlier.id]: [attested(earlier, identity)]}};
  assert.equal((await decide(second)).owner, "90");
  assert.equal((await decide({runs: [later, earlier, current, earliest],
    jobs: {...second.jobs, [earliest.id]: [attested(earliest, identity)]}})).owner, "91");
  // A newer run can acquire the metadata queue first. The waiting run
  // cannot own proof until it has a completed admission of its own.
  const reversed = {runs: [later, current], jobs: {[later.id]: [attested(later, identity)]}};
  assert.equal((await decide({...reversed, context: {...context, runId: later.id}})).owner, undefined);
  assert.equal((await decide(reversed)).owner, "101");
  for (const jobs of [[], [{...attested(earlier, identity), status: "queued"}],
    [attested(earlier, "different")], [{...attested(earlier, identity), steps: []}]]) {
    assert.equal((await decide({runs: [earlier, current, later],
      jobs: {...reversed.jobs, [earlier.id]: jobs}})).owner, "101");
  }
  assert.equal((await decide({...second, total: 101})).owner, undefined);
  assert.equal((await decide({...second, failLookup: true})).owner, undefined);
  assert.equal((await decide({...second, jobs: {[earlier.id]: [{...attested(earlier, identity), status: "in_progress"}]}})).owner, undefined);
  assert.equal((await decide({...second, jobs: {[earlier.id]: [{...attested(earlier, identity), steps: []}]}})).owner, undefined);
  for (const conclusion of ["cancelled", "failure", "timed_out", "success"]) {
    const completed = {...earlier, status: "completed", conclusion};
    assert.equal((await decide({...second, runs: [current, completed]})).owner, undefined, `terminal owner ${conclusion}`);
    assert.equal((await decide({...second, fresh: {[earlier.id]: completed}})).owner, undefined, `owner completed during lookup ${conclusion}`);
  }
  for (const name of ["Smoke Gate", "PR Hosted Identity Controller Smoke", "PR Full-Stack Smoke (runtime-required=true)"]) {
    assert.equal((await decide({...second, jobs: {[earlier.id]: [
      ...second.jobs[earlier.id], {name, status: "completed", conclusion: "failure"},
    ]}})).owner, undefined, name);
  }
  for (const envChange of [
    {CONTROLLER_SMOKE_REQUIRED: "true"}, {WORKFLOW_SHA: head.sha},
    {VERIFIED_MERGE_SHA: head.sha}, {GITHUB_RUN_ATTEMPT: "2"}, {RUNTIME_SMOKE_REQUIRED: ""},
  ]) assert.equal((await decide({...second, env: envChange})).owner, undefined);
  const changedRef = {...pr, base: {...base, ref: "stack/base"}};
  assert.equal((await decide({...second, context: {...context, payload: {...context.payload, pull_request: changedRef}},
    live: changedRef})).owner, undefined, "case-only aliases must not share proof");
  assert.equal((await decide({...second, context: {...context, payload: {...context.payload, action: "edited"}}})).owner,
    undefined, "different raw actions must not share proof");
  for (const live of [{...pr, merge_commit_sha: head.sha}, {...pr, state: "closed"},
    {...pr, labels: [{name: "canonical-play-transition"}]}]) {
    assert.equal((await decide({...second, live})).owner, undefined, "stale comparison or changed PLAY label");
  }
  const labelled = {...pr, labels: [{name: "canonical-play-transition"}]};
  const {identity: labelledIdentity} = await decide({live: labelled});
  const eligible = {...second, jobs: {[earlier.id]: [attested(earlier, labelledIdentity)]}};
  assert.equal((await decide({...eligible, live: labelled})).owner, "90");
  assert.equal((await decide(eligible)).owner, undefined, "live label removal requires fresh proof");
})().catch(error => { console.error(error); process.exitCode = 1; });
NODE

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
  for (const phase of ["before-first-open", "login"]) {
    r = await run({RUNTIME_SMOKE_OUTCOME: "success", RUNTIME_HELD_PLAY_PHASE: phase}, label);
    assert.equal(r.failures.length, 1, `partial ${phase} phase cannot qualify full Smoke`);
    assert.deepEqual(r.reads, [], "a partial phase does not consult waiver labels");
  }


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
