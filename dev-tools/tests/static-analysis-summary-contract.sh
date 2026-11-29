#!/usr/bin/env bash
set -euo pipefail

repo_root="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
workflow="$repo_root/.github/workflows/static-analysis-summary.yml"

test_root="$(mktemp -d)"
trap 'rm -rf -- "$test_root"' EXIT

python3 - "$workflow" "$test_root" <<'PY'
import sys
from pathlib import Path
import yaml
if not __debug__:
    raise SystemExit("Static analysis summary resolver proof requires Python assertions")
workflow = yaml.load(Path(sys.argv[1]).read_text(), Loader=yaml.BaseLoader)
assert "concurrency" not in workflow, "unvalidated callbacks must not share a workflow queue"
trigger = workflow["on"]["workflow_run"]
assert set(trigger["workflows"]) == {"License Gate", "CodeQL Analysis"}
assert trigger["types"] == ["completed"]
resolver = workflow["jobs"]["resolve-summary-target"]
publisher = workflow["jobs"]["publish-summary"]
assert resolver["permissions"] == {}, "resolver must not receive write authority"
expected_publisher_permissions = {
    "contents": "read",
    "actions": "read",
    "pull-requests": "write",
}
effective_publisher_permissions = publisher.get("permissions", workflow.get("permissions"))
assert effective_publisher_permissions == expected_publisher_permissions, (
    "publisher must retain only the exact permissions required to read producer evidence and update PR summaries"
)
assert resolver["if"] == "${{ github.event.workflow_run.event == 'pull_request' }}"
assert publisher["needs"] == ["resolve-summary-target"]
assert publisher["if"] == "${{ needs.resolve-summary-target.outputs.pull-number != '' }}"
assert publisher["concurrency"] == {
    "group": "static-analysis-summary-pr-${{ needs.resolve-summary-target.outputs.pull-number }}",
    "cancel-in-progress": "false",
    "queue": "max",
}
step = next(step for step in resolver["steps"] if step.get("id") == "target")
assert resolver["outputs"]["pull-number"] == "${{ steps.target.outputs.pull-number }}"
assert publisher["timeout-minutes"] == "15"
publish = next(step for step in publisher["steps"] if "script" in step.get("with", {}))
assert publish["env"]["SUMMARY_PULL_NUMBER"] == "${{ needs.resolve-summary-target.outputs.pull-number }}"
test_root = Path(sys.argv[2])
(test_root / "summary-target.js").write_text(step["with"]["script"])
(test_root / "static-analysis-summary.js").write_text(publish["with"]["script"])
PY
node - "$test_root/static-analysis-summary.js" "$test_root/summary-target.js" <<'NODE'
const fs = require("node:fs");
const assert = require("node:assert/strict");
const script = fs.readFileSync(process.argv[2], "utf8");
const resolve = new Function("context", "core", fs.readFileSync(process.argv[3], "utf8"));
const headSha = "a".repeat(40);
const baseSha = "b".repeat(40);

function callbackFixture(number = 42, workflow = "CodeQL Analysis", sha = headSha) {
  return {event: "pull_request", name: workflow,
    path: workflow === "CodeQL Analysis" ? ".github/workflows/codeql.yml" : ".github/workflows/license-scan.yml",
    display_title: `${workflow} pr-${number} base-${baseSha} head-${sha}`, head_sha: sha,
    head_repository: {id: 123}, head_branch: "shared", pull_requests: [{number}]};
}
function resolvePullNumber(context) {
  let pullNumber;
  resolve(context, {setOutput: (key, value) => {
    assert.equal(key, "pull-number");
    pullNumber = value;
  }});
  return pullNumber;
}
function group(run) {
  const number = resolvePullNumber({payload: {workflow_run: run}});
  return number ? `static-analysis-summary-pr-${number}` : null;
}
const a = group(callbackFixture()), b = group(callbackFixture(99));
assert.equal(a, "static-analysis-summary-pr-42");
assert.equal(b, "static-analysis-summary-pr-99");
assert.equal(group({...callbackFixture(), display_title: callbackFixture().display_title + " mode-metadata"}), null);

assert.equal(a, group(callbackFixture(42, "License Gate")), "producer channels must serialize per PR");
for (const run of [callbackFixture(), callbackFixture(42, "License Gate")]) {
  assert.equal(a, group({...run, path: run.path + "@refs/pull/42/merge"}));
  assert.equal(null, group({...run, path: run.path + "@refs/pull/99/merge"}));
  assert.equal(null, group({...run, path: run.path + "@refs/heads/develop"}));
}
assert.equal(a, group(callbackFixture(42, "CodeQL Analysis", "c".repeat(40))), "head advance must keep the PR queue");
for (const pull_requests of [[{number: 99}, {number: 42}], [{number: 42}, {number: 99}]]) {
  assert.equal(group({...callbackFixture(), pull_requests}), a, "association order must not select another PR");
}
for (const override of [
  {event: "push"}, {event: "schedule"}, {display_title: "malformed"},
  {head_sha: "d".repeat(40)}, {path: ".github/workflows/unrelated.yml"}, {name: "forged"},
  {head_repository: {id: 0}}, {head_repository: null}, {head_branch: ""},
  {pull_requests: null}, {pull_requests: [{number: 99}]},
  {pull_requests: [{number: 42}, {number: 42}]},
]) assert.equal(group({...callbackFixture(), ...override}), null, JSON.stringify(override));
// Fork identity is not authority: keep a valid association routable; the existing
// publisher independently verifies the live PR repository/branch before any write.
assert.equal(group({...callbackFixture(), head_repository: {id: 456}}), a);
console.log("static summary target and queue isolation contract passed");

let currentHeadSha = headSha;
let currentBaseSha = baseSha;
let currentBaseRef = "develop";
let pullRequestReads = 0;
let changeBaseDuringRun = false;
let changeHeadDuringRun = false;
let changeHeadDuringComments = false;
let deleteStatus = null;
let existingBody = "### Static Analysis Summary\nold";
const calls = { paginate: [], deleted: [], updated: [], created: [] };
const mutationCounts = () => [calls.updated.length, calls.created.length, calls.deleted.length];
const mutationsChanged = before => mutationCounts().some((count, index) => count !== before[index]);
const codeqlListWorkflowRuns = async () => undefined;
const commentsList = async () => undefined;
const association = (ref, number = 42) => ({number, base: {ref}});
const jobRequests = [];
const workflowRunsById = new Map();
const attemptJobIdentities = [];
const rememberWorkflowRuns = rows => {
  for (const row of rows) workflowRunsById.set(row.id, {...row});
  return rows;
};
const completedJob = (id, name, conclusion, steps) =>
  ({id, name, status: "completed", conclusion, steps});
const step = (name, conclusion) => ({name, status: "completed", conclusion});
const codeqlGate = "CodeQL Gate";
const licenseGate = "License Gate";
const javaAnalysis = "CodeQL Analysis (java)";
const nativeJobs = {
  100: [completedJob(1001, codeqlGate, "success"), completedJob(1002, javaAnalysis, "success")],
  200: [completedJob(2001, codeqlGate, "failure"), completedJob(2002, javaAnalysis, "failure")],
  270: [completedJob(2701,
    "github.event.action == 'edited' && 'PR Metadata Edit (CodeQL Gate)' || 'CodeQL Gate'", "skipped")],
  275: [completedJob(2751, codeqlGate, "success", [
    step("Preserve successful required gate on metadata-only edit", "success"),
    step("Enforce successful CodeQL analysis", "skipped"),
  ])],
  300: [completedJob(3001, licenseGate, "success")],
};
let jobFixtures = (runId) => nativeJobs[runId] ?? [];
function withOutcome(job, conclusion) {
  const status = conclusion === null ? "in_progress" : "completed";
  return {...job, status, conclusion, steps: job.steps?.map(step => ({...step, status, conclusion}))};
}
function completedRun(id, created_at, conclusion, {name = "CodeQL Analysis", number = 42, base = baseSha} = {}) {
  return {
    id, created_at, conclusion, run_attempt: 1, event: "pull_request", status: "completed",
    head_sha: headSha, pull_requests: [association("develop", number)],
    display_title: `${name} pr-${number} base-${base} head-${headSha}`,
  };
}
const github = {
  request: async (route, input) => {
    if (route !== "GET /repos/{owner}/{repo}/actions/runs/{run_id}/attempts/{attempt_number}/jobs") throw new Error("unexpected native request");
    jobRequests.push(input);
    if (input.per_page !== 100) throw new Error("candidate must use bounded jobs");
    const selectedRun = workflowRunsById.get(input.run_id);
    if (!selectedRun) throw new Error("candidate jobs must use the selected workflow run ID");
    attemptJobIdentities.push({run_id: input.run_id, run_attempt: input.attempt_number,
      head_sha: selectedRun.head_sha});
    const fromAttempt = (row) => ({
      ...row, run_id: input.run_id, head_sha: selectedRun.head_sha,
      ...(["License Gate", "CodeQL Gate"].includes(row.name) ? {steps: row.steps ?? [
        {name: row.name === "License Gate" ? "Verify ORT results" : "Enforce successful CodeQL analysis",
          status: "completed", conclusion: row.conclusion},
      ]} : {}),
    });
    let jobs = jobFixtures(input.run_id).map(fromAttempt);
    if (input.attempt_number === 2) jobs = jobs.map(job => ({...job, id: job.id + 10000,
      status: "in_progress", conclusion: null}));
    return {data: {total_count: jobs.length, jobs}};
  },
  rest: {
    pulls: { get: async () => {
      pullRequestReads += 1;
      if (changeHeadDuringRun && pullRequestReads === 2) currentHeadSha = "e".repeat(40);
      if (changeBaseDuringRun && pullRequestReads === 2) currentBaseSha = "c".repeat(40);
      return { data: { state: "open", head: { sha: currentHeadSha, repo: { id: 123 }, ref: "feature" }, base: { sha: currentBaseSha, ref: currentBaseRef } } };
    } },
    actions: {
      listWorkflowRuns: codeqlListWorkflowRuns,
      getWorkflowRun: async ({run_id}) => {
        const run = workflowRunsById.get(run_id);
        if (run) return {data: {...run}};
        throw new Error("unexpected current producer read " + run_id);
      },
    },
    issues: {
      listComments: commentsList,
      deleteComment: async (input) => {
        calls.deleted.push(input.comment_id);
        if (deleteStatus !== null) throw { status: deleteStatus };
      },
      updateComment: async (input) => calls.updated.push(input),
      createComment: async (input) => calls.created.push(input),
    },
  },
  paginate: async (method, input) => {
    calls.paginate.push({ method, input });
    if (method === codeqlListWorkflowRuns) {
      assert.equal(input.event, "pull_request");
      if (input.workflow_id === "codeql.yml") return rememberWorkflowRuns([
        completedRun(100, "2026-09-19T00:00:00Z", "success"),
        completedRun(200, "2026-09-20T00:00:00Z", "failure"),
        // Neither historical skipped jobs nor same-name preservation may hide the failure.
        completedRun(270, "2026-09-20T12:00:00Z", "skipped"),
        completedRun(275, "2026-09-20T15:00:00Z", "success"),
        completedRun(250, "2026-09-21T00:00:00Z", "success", {number: 99}),
        completedRun(260, "2026-09-21T01:00:00Z", "success", {base: "c".repeat(40)}),
      ]);
      assert.equal(input.workflow_id, "license-scan.yml");
      return rememberWorkflowRuns([
        completedRun(300, "2026-09-20T00:00:00Z", "success", {name: licenseGate}),
      ]);
    }
    if (method === commentsList) {
      if (changeHeadDuringComments) currentHeadSha = "9".repeat(40);
      return [
        ...Array.from({ length: 35 }, (_, index) => ({
          id: 10000 + index,
          user: { login: "github-actions[bot]" },
          body: `### Unrelated Summary ${index + 1}`,
          created_at: "2026-09-01T00:00:00Z",
        })),
        {
          id: 1,
          user: { login: "contributor" },
          body: "### Static Analysis Summary\nspoof",
          created_at: "2026-09-18T00:00:00Z",
          updated_at: "2026-09-21T00:00:00Z",
        },
        {
          id: 2,
          user: { login: "github-actions[bot]" },
          body: existingBody,
          created_at: "2026-09-19T00:00:00Z",
          updated_at: "2026-09-21T00:00:00Z",
        },
        {
          id: 3,
          user: { login: "github-actions[bot]" },
          body: "### Static Analysis Summary\nnew",
          created_at: "2026-09-20T00:00:00Z",
          updated_at: "2026-09-19T00:00:00Z",
        },
        {
          id: 4,
          user: { login: "github-actions[bot]" },
          body: "### Unrelated Summary\nnot a static-analysis summary",
          created_at: "2026-09-18T00:00:00Z",
          updated_at: "2026-09-22T00:00:00Z",
        },
      ];
    }
    throw new Error(`unexpected paginate method: ${String(method)}`);
  },
};
const context = {
  repo: { owner: "owner", repo: "repo" },
  payload: {
    workflow_run: {...callbackFixture(), head_branch: "feature"},
  },
};
const core = { info: () => {} };
const publish = new Function("github", "context", "core", "process",
  `return (async () => {
${script}
})()`);
async function run(github, context, core) {
  const number = resolvePullNumber(context);
  if (number) await publish(github, context, core, {env: {SUMMARY_PULL_NUMBER: number}});
}
// Model the two serialized workflow_run callbacks against a persistent comment store.
async function assertCompletionOrders() {
  const advancedHeadSha = "f".repeat(40);
  const originalPaginate = github.paginate;
  const originalIssues = github.rest.issues;
  const originalJobFixtures = jobFixtures;
  const originalTimeout = global.setTimeout;
  global.setTimeout = () => { throw new Error("completion snapshots must not sleep or poll"); };
  try {
    for (const first of ["codeql", "license"]) {
      for (const absentCounterpart of [false, true]) {
        currentBaseSha = baseSha;
        currentBaseRef = "develop";
        const completed = new Set([first]);
        let currentTuplePublished = true;
        let comments = [];
        let creates = 0;
        let updates = 0;
        github.rest.issues = {
          ...originalIssues,
          createComment: async ({ body }) => {
            creates += 1;
            comments.push({ id: 42, user: { login: "github-actions[bot]" }, body });
          },
          updateComment: async ({ comment_id, body }) => {
            updates += 1;
            const comment = comments.find(({ id }) => id === comment_id);
            if (!comment) throw new Error("completion must update the same bot comment");
            comment.body = body;
          },
          deleteComment: async () => { throw new Error("single summary must not be deleted"); },
        };
        github.paginate = async (method, input) => {
          const rows = await originalPaginate(method, input);
          if (method === commentsList) return comments;
          if (!currentTuplePublished) return rows;
          const key = input.workflow_id === "codeql.yml" ? "codeql" : "license";
          if (!completed.has(key) && absentCounterpart) return [];
          const shiftedHead = input.head_sha === advancedHeadSha;
          return rememberWorkflowRuns(rows.filter(row => [100, 200, 300].includes(row.id)).map(row => ({
            ...row,
            id: row.id + runOffset(shiftedHead),
            head_sha: input.head_sha,
            pull_requests: [association(currentBaseRef)],
            display_title: row.display_title.replace(`base-${baseSha}`, `base-${currentBaseSha}`)
              .replace(`head-${headSha}`, `head-${input.head_sha}`),
            status: completed.has(key) ? "completed" : "in_progress",
            conclusion: completed.has(key) ? "success" : null,
          })));
        };
        const runOffset = (shiftedHead) => (currentBaseSha === baseSha ? 0 : 1000) + (shiftedHead ? 2000 : 0);
        jobFixtures = (runId) => {
          const offset = runOffset(currentHeadSha === advancedHeadSha);
          const fixtureId = runId - offset;
          const key = fixtureId === 300 ? "license" : "codeql";
          return originalJobFixtures(fixtureId).map(job => ({
            ...withOutcome(job, !completed.has(key) ? null :
              offset === 1000 && job.id === 2001 ? "failure" : "success"),
            id: job.id + offset,
          }));
        };
        const callback = async (key) => {
          const name = key === "codeql" ? "CodeQL Analysis" : "License Gate";
          Object.assign(context.payload.workflow_run, {
            name, path: `.github/workflows/${key === "codeql" ? "codeql" : "license-scan"}.yml@refs/pull/42/merge`,
            display_title: `${name} pr-42 base-${baseSha} head-${headSha}`,
          });
          calls.paginate.length = 0;
          await run(github, context, core);
          const reads = /checks (passed|failed)/.test(comments[0]?.body ?? "") ? 5 : 3;
          if (calls.paginate.length !== reads) throw new Error("producer selection should repeat for terminal snapshots");
        };
        await callback(first);
        if (creates !== 1 || updates !== 0 || comments.length !== 1 || !comments[0].body.includes("still running")) {
          throw new Error(`${first}-first callback must create one honest pending summary`);
        }
        const counterpart = first === "codeql" ? "license" : "codeql";
        const pendingLabel = counterpart === "codeql" ? "CodeQL gate" : "License gate";
        const pendingStatus = absentCounterpart ? "pending" : "in_progress";
        if (!comments[0].body.includes(`${pendingLabel}: \`${pendingStatus}\``)) throw new Error("counterpart pending result missing");
        completed.add(counterpart);
        await callback(counterpart);
        if (creates !== 1 || updates !== 1 || comments.length !== 1 || !comments[0].body.includes("checks passed")) {
          throw new Error(`${first}-first completion sequence did not converge in the same comment`);
        }
        // A delayed earlier callback must not regress the terminal snapshot.
        await callback(first);
        if (creates !== 1 || updates !== 1 || comments.length !== 1) throw new Error("delayed source callback must retain the final comment");
        // A late older-base event may replace the pending current-base callback.
        // Both base advancement and retargeting must wake a new current-tuple snapshot.
        for (const [nextBase, nextRef] of [["c".repeat(40), "develop"], ["d".repeat(40), "codex/stack-parent"]]) {
          currentBaseSha = nextBase;
          currentBaseRef = nextRef;
          // callback() deliberately retains the original base in its source title.
          const before = updates;
          await callback(first);
          if (creates !== 1 || updates !== before + 1 || comments.length !== 1 ||
              !comments[0].body.includes("CodeQL gate: `failure`") ||
              !comments[0].body.includes(`Source: base ${nextRef}@${nextBase}, head ${headSha}`)) {
            throw new Error("older-base wakeup must summarize current-base failure after advancement or retargeting");
          }
          const writes = updates;
          await callback(counterpart);
          if (updates !== writes) throw new Error("older-base callback must not regress the current-base snapshot");
        }
        // Both producer orders must recover current-head proof even if the
        // final wake is an obsolete head and all current-head wakes coalesced.
        currentHeadSha = advancedHeadSha;
        const writesBeforeHeadAdvance = updates;
        await callback(first);
        if (updates !== writesBeforeHeadAdvance + 1 ||
            !comments[0].body.includes(currentHeadSha)) {
          throw new Error("older-head wake must publish new head identity in the existing comment");
        }
        if (!comments[0].body.includes("CodeQL gate: `success`") ||
            !comments[0].body.includes("License gate: `success`") ||
            !comments[0].body.includes("✅ Static analysis checks passed")) {
          throw new Error("stale-head wake must publish both passing gates for the live head");
        }
        const writesAfterHeadAdvance = updates;
        await callback(counterpart);
        if (updates !== writesAfterHeadAdvance || creates !== 1 || comments.length !== 1) {
          throw new Error("counterpart callback must leave the live-head summary unchanged");
        }
        currentHeadSha = headSha;
        currentBaseSha = "e".repeat(40);
        currentTuplePublished = false;
        await callback(first);
        if (!comments[0].body.includes("CodeQL gate: `pending`") || !comments[0].body.includes("License gate: `pending`")) {
          throw new Error("completed older-base source and checks cannot substitute for missing current-tuple proof");
        }
      }
    }
  } finally {
    currentBaseSha = baseSha;
    currentBaseRef = "develop";
    github.paginate = originalPaginate;
    github.rest.issues = originalIssues;
    jobFixtures = originalJobFixtures;
    global.setTimeout = originalTimeout;
  }
}
async function assertAttemptEvidencePinnedWhenLiveHeadAdvances() {
  const originalPaginate = github.paginate;
  const originalHead = currentHeadSha;
  const originalBase = currentBaseSha;
  const originalBaseRef = currentBaseRef;
  const advancedHeadSha = "f".repeat(40);
  currentHeadSha = headSha;
  currentBaseSha = baseSha;
  currentBaseRef = "develop";
  pullRequestReads = 0;
  changeBaseDuringRun = false;
  changeHeadDuringRun = false;
  Object.assign(context.payload.workflow_run, {
    name: "CodeQL Analysis", path: ".github/workflows/codeql.yml",
    head_sha: headSha, display_title: `CodeQL Analysis pr-42 base-${baseSha} head-${headSha}`,
    head_repository: {id: 123}, head_branch: "feature", pull_requests: [{number: 42}],
  });
  const requestStart = attemptJobIdentities.length;
  const writesBefore = mutationCounts();
  let headAdvancedAfterSelection = false;
  const listedAttempts = new Map();
  const producerQueries = new Map();
  github.paginate = async (method, input) => {
    const rows = await originalPaginate(method, input);
    if (method === codeqlListWorkflowRuns) {
      const requests = producerQueries.get(input.workflow_id) ?? [];
      requests.push(input.head_sha);
      producerQueries.set(input.workflow_id, requests);
      if (input.head_sha === advancedHeadSha) return [];
      for (const {id, run_attempt} of rows) listedAttempts.set(id, run_attempt);
    }
    if (method === codeqlListWorkflowRuns && input.workflow_id === "codeql.yml" && !headAdvancedAfterSelection) {
      headAdvancedAfterSelection = true;
      currentHeadSha = advancedHeadSha;
    }
    return rows;
  };
  try {
    await run(github, context, core);
    const reads = attemptJobIdentities.slice(requestStart);
    for (const workflow of ["codeql.yml", "license-scan.yml"]) {
      const requestedHeads = producerQueries.get(workflow) ?? [];
      if (requestedHeads.length === 0 || requestedHeads.some(sha => sha !== headSha)) {
        throw new Error(`Producer queries for ${workflow} must use the captured head after a live head change`);
      }
    }
    if (!headAdvancedAfterSelection ||
        [200, 300].some(runId => !reads.some(read => read.run_id === runId &&
          read.run_attempt === listedAttempts.get(runId))) ||
        reads.some(({head_sha}) => head_sha !== headSha)) {
      throw new Error("native job evidence must stay bound to each selected run ID/attempt after the live PR head advances");
    }
    if (jobRequests.slice(-reads.length).some(({run_id, attempt_number}) =>
      listedAttempts.get(run_id) !== attempt_number)) {
      throw new Error("native jobs request must use each selected producer's run ID and attempt");
    }
    if (mutationsChanged(writesBefore)) {
      throw new Error("an advanced live head must prevent publication from the earlier native evidence snapshot");
    }
  } finally {
    github.paginate = originalPaginate;
    currentHeadSha = originalHead;
    currentBaseSha = originalBase;
    currentBaseRef = originalBaseRef;
    pullRequestReads = 0;
  }
}
async function assertAssociationSelection() {
  const source = context.payload.workflow_run;
  Object.assign(source, { name: "CodeQL Analysis", path: ".github/workflows/codeql.yml",
    display_title: `CodeQL Analysis pr-42 base-${baseSha} head-${headSha}` });
  const reset = () => {
    pullRequestReads = 0;
    for (const values of Object.values(calls)) values.length = 0;
  };
  const getPull = github.rest.pulls.get;
  for (const associations of [[{number: 99}, {number: 42}], [{number: 42}, {number: 99}]]) {
    reset(); source.pull_requests = associations;
    github.rest.pulls.get = async input => {
      if (input.pull_number !== 42) throw new Error("canonical live reads must use PR 42");
      return getPull(input);
    };
    try {
      await run(github, context, core);
    } finally {
      github.rest.pulls.get = getPull;
    }
    if (pullRequestReads < 2) throw new Error("both live comparison reads are required");
    const commentLookups = calls.paginate.filter(({method}) => method === commentsList);
    if (calls.updated.length !== 1 || commentLookups.length !== 1 || commentLookups[0].input.issue_number !== 42) {
      throw new Error("unrelated associations must not hide or redirect canonical PR publication");
    }
  }
  reset();
  source.pull_requests = [{number: 99}, {number: 42}];
  const paginate = github.paginate;
  github.paginate = async (method, input) => {
    const rows = await paginate(method, input);
    return method === commentsList ? [] : rows;
  };
  try {
    await run(github, context, core);
  } finally {
    github.paginate = paginate;
  }
  assert.deepEqual(calls.created.map(({issue_number}) => issue_number), [42],
    "the initial summary must be posted to the PR named by the callback");
  assert.equal(calls.updated.length, 0);
  for (const associations of [[{number: 42}, {number: 42}], [{number: 99}], null]) {
    reset(); source.pull_requests = associations;
    await run(github, context, core);
    if (pullRequestReads || calls.paginate.length || calls.created.length || calls.updated.length || calls.deleted.length) {
      throw new Error("missing or duplicate matching association must fail before provider reads");
    }
  }
  source.pull_requests = [{number: 42}];
  for (const [repository, branch] of [[null, "feature"], [{id: 0}, "feature"], [{id: 123}, ""], [{id: 456}, "feature"], [{id: 123}, "different"]]) {
    reset(); source.head_repository = repository; source.head_branch = branch;
    await run(github, context, core);
    if (calls.paginate.length || calls.created.length || calls.updated.length || calls.deleted.length) {
      throw new Error("invalid or mismatched concurrency identity must not publish");
    }
  }
  source.head_repository = {id: 123}; source.head_branch = "feature";
}
async function assertProducerSelectionRace() {
  const originalPaginate = github.paginate;
  const comments = [{id: 42, user: {login: "github-actions[bot]"},
    body: "### Static Analysis Summary\nchecks are still running"}];
  const originalRequest = github.request;
  for (const movedWorkflow of ["codeql.yml", "license-scan.yml", "gate-evidence"]) {
    let readComments = false;
    currentHeadSha = headSha; currentBaseSha = baseSha;
    currentBaseRef = "develop"; pullRequestReads = 0;
    Object.assign(context.payload.workflow_run, {
      name: "CodeQL Analysis", path: ".github/workflows/codeql.yml", head_sha: headSha,
      display_title: `CodeQL Analysis pr-42 base-${baseSha} head-${headSha}`,
      head_repository: {id: 123}, head_branch: "feature", pull_requests: [{number: 42}],
    });
    const fixturePaginate = async (method, input) => {
      const rows = await originalPaginate(method, input);
      if (method === commentsList) {
        readComments = true;
        return comments;
      }
      if (method !== codeqlListWorkflowRuns) return rows;
      const selected = rows.filter(row => row.id === (input.workflow_id === "codeql.yml" ? 200 : 300));
      if (!readComments || input.workflow_id !== movedWorkflow) return selected;
      return rememberWorkflowRuns([...selected, {...selected[0], id: 999, created_at: "2026-09-24T00:00:00Z",
        status: "in_progress", conclusion: null}]);
    };
    github.paginate = fixturePaginate;
    let lostEnforcementRead = false;
    github.request = async (route, input) => {
      const result = await originalRequest(route, input);
      const missingEnforcement = movedWorkflow === "gate-evidence" && readComments && input.run_id === 200;
      if (missingEnforcement) lostEnforcementRead = true;
      const jobs = result.data.jobs.map(job => {
        const successful = withOutcome(job, "success");
        return missingEnforcement && job.name === codeqlGate ? {...successful, steps: []} : successful;
      });
      return {data: {...result.data, jobs}};
    };
    const before = mutationCounts();
    try { await run(github, context, core); } finally {
      github.paginate = originalPaginate;
      github.request = originalRequest;
    }
    if (!readComments || mutationsChanged(before)) throw new Error("changed producer evidence must preserve the pending comment");
    if (movedWorkflow === "gate-evidence") {
      if (!lostEnforcementRead) throw new Error("the same attempt's latest gate result was not checked");
    } else if (!jobRequests.some(({run_id}) => run_id === 999)) {
      throw new Error("the newer producer was not checked");
    }
    jobRequests.length = 0;
  }
}
async function assertSharedJobInventoryBudget(metadataCount = null) {
  const assert = require("node:assert/strict");
  const savedPaginate = github.paginate;
  const savedRequest = github.request;
  const start = calls.updated.length;
  let syntheticInventories = 0;
  const initialRealInventories = jobRequests.length;
  currentHeadSha = headSha; currentBaseSha = baseSha;
  currentBaseRef = "develop"; pullRequestReads = 0;
  existingBody = "### Static Analysis Summary\nold";
  Object.assign(context.payload.workflow_run, {
    name: "CodeQL Analysis", path: ".github/workflows/codeql.yml", head_sha: headSha,
    display_title: `CodeQL Analysis pr-42 base-${baseSha} head-${headSha}`,
    head_repository: {id: 123}, head_branch: "feature", pull_requests: [{number: 42}],
  });
  github.paginate = async (method, input) => {
    const rows = await savedPaginate(method, input);
    if (method !== codeqlListWorkflowRuns) return rows;
    const codeql = input.workflow_id === "codeql.yml";
    if (codeql && metadataCount === null) return rows.filter(row => row.id === 200);
    const substantive = rows.find(row => row.id === (codeql ? 100 : 300));
    assert(substantive);
    const laterMetadata = Array.from({length: metadataCount === null ? 30 : (codeql ? metadataCount : 0)}, (_, offset) => ({
      ...substantive, id: (codeql ? 9000 : 8000) + offset, created_at: "2026-09-25T00:00:00Z",
      status: "completed", conclusion: "skipped",
    }));
    return rememberWorkflowRuns([substantive, ...laterMetadata]);
  };
  github.request = async (route, input) => {
    if (input.run_id < 8000) return savedRequest(route, input);
    syntheticInventories += 1;
    return {data: {total_count: 1, jobs: [{
      id: input.run_id * 10, run_id: input.run_id, run_attempt: input.attempt_number,
      head_sha: headSha, name: `PR Metadata Edit (${input.run_id >= 9000 ? "CodeQL" : "License"} Gate)`,
      status: "completed", conclusion: "skipped",
    }]}};
  };
  try {
    await run(github, context, core);
    const exhaustedOnConfirmation = metadataCount === 21;
    const expectedRealInventories = metadataCount === null ? 1 : exhaustedOnConfirmation ? 3 : 4;
    assert.equal(jobRequests.length - initialRealInventories, expectedRealInventories);
    assert.equal(syntheticInventories, metadataCount ?? 23, "both selections share the callback budget");
    const published = calls.updated.slice(start);
    assert.equal(published.length, 1);
    if (metadataCount !== null && !exhaustedOnConfirmation) {
      assert(published[0].body.includes("Static analysis checks passed"));
    } else {
      assert(published[0].body.includes("License gate: `unavailable`"));
      assert(published[0].body.includes("Static analysis evidence is unavailable"));
      assert(!published[0].body.includes("Static analysis checks passed"));
    }
  } finally {
    github.paginate = savedPaginate;
    github.request = savedRequest;
  }
}

async function assertFinalProducerRead() {
  const originalPaginate = github.paginate;
  const originalRequest = github.request;
  const originalGetRun = github.rest.actions.getWorkflowRun;
  const originalBody = existingBody;
  for (const change of ["codeql-attempt", "license-outcome", "superseding-codeql", "stable", "codeql-rerun-during-license", "codeql-rerun-during-final-license",
    "license-rerun-during-final-codeql", "pending-to-failure", "stable-pending"]) {
    const licensePending = ["pending-to-failure", "stable-pending"].includes(change);
    currentHeadSha = headSha; currentBaseSha = baseSha;
    currentBaseRef = "develop"; pullRequestReads = 0;
    let licenseJobReads = 0;
    let licenseRerunStarted = false;
    const directReads = [];
    const fixturePaginate = async (method, input) => {
      const rows = await originalPaginate(method, input);
      if (method !== codeqlListWorkflowRuns) return rows;
      const selected = rows.filter(row => row.id === (input.workflow_id === "codeql.yml" ? 200 : 300));
      if (change === "license-rerun-during-final-codeql" && licenseRerunStarted &&
          input.workflow_id === "license-scan.yml") {
        return rememberWorkflowRuns(selected.map(row => ({...row,
          created_at: "2026-09-25T00:00:00Z", run_attempt: 2,
          status: "completed", conclusion: "failure"})));
      }
      if (licensePending && input.workflow_id === "license-scan.yml") {
        return rememberWorkflowRuns(selected.map(row => ({...row, status: "in_progress", conclusion: null})));
      }
      if (change !== "superseding-codeql" || input.workflow_id !== "codeql.yml" || licenseJobReads === 0) {
        return selected;
      }
      return rememberWorkflowRuns([...selected, {...selected[0], id: 999, created_at: "2026-09-24T00:00:00Z",
        status: "in_progress", conclusion: null}]);
    };
    const fixtureRequest = async (route, input) => {
      const result = await originalRequest(route, input);
      if (input.run_id === 300) licenseJobReads += 1;
      const jobs = result.data.jobs.map(job => withOutcome(job,
        input.run_id === 300 && licensePending ? null :
          change === "license-rerun-during-final-codeql" && input.run_id === 300 &&
            input.attempt_number === 2 && job.name === licenseGate ? "failure" : "success"));
      return {data: {...result.data, jobs}};
    };
    const fixtureGetRun = async (input) => {
      const result = await originalGetRun(input);
      const {run_id: id} = input;
      directReads.push(id);
      if (change === "codeql-attempt" && id === 200) return {data: {...result.data, run_attempt: 2}};
      if (change === "codeql-rerun-during-license" && id === 200 && licenseJobReads === 2) {
        return {data: {...result.data, run_attempt: 2}};
      }
      if (change === "codeql-rerun-during-final-license" && id === 200 && directReads.includes(300)) {
        return {data: {...result.data, run_attempt: 2}};
      }
      if (change === "license-rerun-during-final-codeql" && id === 200 &&
          directReads.filter(read => read === 200).length === 2 && directReads.includes(300)) {
        // The bounded snapshot already read License; its rerun starts during
        // the final CodeQL read and is corrected by that rerun's completion callback.
        licenseRerunStarted = true;
      }
      if (change === "license-outcome" && id === 300) {
        return {data: {...result.data, status: "in_progress", conclusion: null}};
      }
      if (change === "pending-to-failure" && id === 300) {
        return {data: {...result.data, status: "completed", conclusion: "failure"}};
      }
      return result;
    };
    github.paginate = fixturePaginate;
    github.request = fixtureRequest;
    github.rest.actions.getWorkflowRun = fixtureGetRun;
    const before = mutationCounts();
    try {
      await run(github, context, core);
    } finally {
      github.paginate = originalPaginate;
      github.request = originalRequest;
      github.rest.actions.getWorkflowRun = originalGetRun;
    }
    if (change === "stable" || change === "stable-pending") {
      const published = [...calls.updated.slice(before[0]), ...calls.created.slice(before[1])];
      const headline = licensePending ? "Static analysis checks are still running" : "Static analysis checks passed";
      if (![200, 300].every(id => directReads.includes(id)) || published.length !== 1 ||
          !published[0].body.includes(headline)) {
        throw new Error("a stable selection must recheck both attempts and publish its current headline");
      }
    } else if (change === "license-rerun-during-final-codeql") {
      const firstPublished = [...calls.updated.slice(before[0]), ...calls.created.slice(before[1])];
      if (!licenseRerunStarted || !directReads.includes(300) || firstPublished.length !== 1 ||
          !firstPublished[0].body.includes("Static analysis checks passed")) {
        throw new Error("the bounded producer snapshot must publish the selected success before a later rerun starts");
      }
      existingBody = firstPublished[0].body;
      currentHeadSha = headSha; currentBaseSha = baseSha; currentBaseRef = "develop"; pullRequestReads = 0;
      const originalCallback = {...context.payload.workflow_run};
      Object.assign(context.payload.workflow_run, {
        id: 300, run_attempt: 2, event: "pull_request", name: "License Gate",
        path: ".github/workflows/license-scan.yml", conclusion: "failure",
        display_title: `License Gate pr-42 base-${baseSha} head-${headSha}`,
      });
      const correctionBefore = mutationCounts();
      github.paginate = fixturePaginate;
      github.request = fixtureRequest;
      github.rest.actions.getWorkflowRun = fixtureGetRun;
      try {
        await run(github, context, core);
      } finally {
        github.paginate = originalPaginate;
        github.request = originalRequest;
        github.rest.actions.getWorkflowRun = originalGetRun;
      }
      const corrected = [...calls.updated.slice(correctionBefore[0]), ...calls.created.slice(correctionBefore[1])];
      Object.assign(context.payload.workflow_run, originalCallback);
      if (corrected.length !== 1 || !corrected[0].body.includes("Static analysis checks failed") ||
          !corrected[0].body.includes("- ✅ CodeQL gate: `success`") ||
          !corrected[0].body.includes("- ❌ License gate: `failure`")) {
        throw new Error("the License rerun completion callback must correct the bounded success snapshot");
      }
    } else {
      const changedId = change.startsWith("codeql-") ? 200 : 300;
      const superseded = change === "superseding-codeql";
      if ((!superseded && !directReads.includes(changedId)) || mutationsChanged(before)) {
        throw new Error("changed producer attempt or outcome must preserve the existing summary");
      }
      if (superseded && !jobRequests.some(({run_id}) => run_id === 999)) {
        throw new Error("a newer CodeQL run was not checked in the final inventory");
      }
      if (change === "codeql-rerun-during-license" && licenseJobReads !== 2) {
        throw new Error("the final License inventory must precede the direct CodeQL attempt read");
      }
    }
  }
  existingBody = originalBody;
}
async function assertLicenseSetupFailureClassification() {
  const originalPaginate = github.paginate;
  const originalRequest = github.request;
  for (const changesConclusion of ["skipped", "success", "failure"]) {
    currentHeadSha = headSha; currentBaseSha = baseSha;
    currentBaseRef = "develop"; pullRequestReads = 0;
    github.paginate = async (method, input) => {
      const rows = await originalPaginate(method, input);
      if (method !== codeqlListWorkflowRuns || input.workflow_id !== "license-scan.yml") return rows;
      const prior = rows.find(row => row.id === 300);
      return rememberWorkflowRuns([
        ...rows,
        {...prior, id: 380, created_at: "2026-09-23T00:00:00Z", conclusion: "failure"},
      ]);
    };
    github.request = async (route, input) => {
      if (input.run_id !== 380) return originalRequest(route, input);
      jobRequests.push(input);
      const common = {run_id: input.run_id, run_attempt: input.attempt_number,
        head_sha: headSha, status: "completed"};
      return {data: {total_count: 2, jobs: [
        {...common, id: 3801, name: "Detect License-Relevant Changes", conclusion: changesConclusion},
        {...common, id: 3802, name: "License Gate", conclusion: "failure", steps: [
          {name: "Harden runner", status: "completed", conclusion: "failure"},
          {name: "Preserve successful required gate on metadata-only edit", status: "completed", conclusion: "skipped"},
          {name: "Verify ORT results", status: "completed", conclusion: "skipped"},
        ]},
      ]}};
    };
    const start = calls.updated.length;
    const jobsStart = jobRequests.length;
    try { await run(github, context, core); } finally {
      github.paginate = originalPaginate;
      github.request = originalRequest;
    }
    const expected = changesConclusion === "skipped" ? "success" : "failure";
    if (!jobRequests.slice(jobsStart).some(({run_id}) => run_id === 380) ||
        !calls.updated.slice(start).some(({body}) => body.includes("License gate: `" + expected + "`"))) {
      throw new Error("License setup failure misclassified with change job " + changesConclusion);
    }
  }
}

async function assertCodeqlSetupFailureClassification() {
  const originalPaginate = github.paginate;
  const originalRequest = github.request;
  currentHeadSha = headSha; currentBaseSha = baseSha; currentBaseRef = "develop";
  pullRequestReads = 0;
  try {
    for (const analysisConclusion of [null, "success", "failure"]) {
      const metadataOnly = analysisConclusion === null;
      const setupStep = metadataOnly ? "Check out required-gate action" : "Harden runner";
      github.paginate = async (method, input) => {
        const rows = await originalPaginate(method, input);
        if (method !== codeqlListWorkflowRuns || input.workflow_id !== "codeql.yml") return rows;
        const priorSuccess = rows.find(row => row.id === 100);
        const failedCheckout = rows.find(row => row.id === 200);
        return rememberWorkflowRuns([
          priorSuccess,
          {...failedCheckout, id: 380, created_at: "2026-09-23T00:00:00Z", conclusion: "failure"},
        ]);
      };
      github.request = async (route, input) => {
        if (input.run_id !== 380) return originalRequest(route, input);
        jobRequests.push(input);
        const common = {run_id: 380, run_attempt: input.attempt_number, head_sha: headSha,
          status: "completed"};
        const jobs = [
          {...common, id: 3801, name: "Detect CodeQL-Relevant Changes",
            conclusion: metadataOnly ? "skipped" : "success"},
          {...common, id: 3802, name: "CodeQL Gate", conclusion: "failure", steps: [
            {name: setupStep, status: "completed", conclusion: "failure"},
            {name: "Preserve successful required gate on metadata-only edit", status: "completed", conclusion: "skipped"},
            {name: "Enforce successful CodeQL analysis", status: "completed", conclusion: "skipped"},
          ]},
        ];
        if (!metadataOnly) {
          jobs.push(
            {...common, id: 3803, name: "CodeQL Analysis (java)", conclusion: analysisConclusion},
            {...common, id: 3804, name: "CodeQL Analysis (javascript-typescript)", conclusion: analysisConclusion},
          );
        }
        return {data: {total_count: jobs.length, jobs}};
      };
      const start = calls.updated.length;
      const jobsStart = jobRequests.length;
      await run(github, context, core);
      const body = calls.updated.slice(start).at(-1)?.body ?? "";
      if (!jobRequests.slice(jobsStart).some(({run_id}) => run_id === 380)) {
        throw new Error("CodeQL setup failure was not observed in the native jobs");
      }
      if (metadataOnly) {
        if (!body.includes("CodeQL gate: `success`") ||
            !body.includes("CodeQL analysis (java): `success`") ||
            !body.includes("CodeQL analysis (javascript-typescript): `skipped`")) {
          throw new Error("metadata-only checkout failure replaced earlier substantive CodeQL evidence");
        }
      } else if (!body.includes("CodeQL gate: `failure`") ||
                 !body.includes("CodeQL analysis (java): `" + analysisConclusion + "`") ||
                 !body.includes("CodeQL analysis (javascript-typescript): `" + analysisConclusion + "`") ||
                 body.includes("checks passed")) {
        throw new Error("skipped enforcement hid a substantive CodeQL gate or its selected analysis results");
      }
    }
  } finally {
    github.paginate = originalPaginate;
    github.request = originalRequest;
    currentHeadSha = headSha; currentBaseSha = baseSha; currentBaseRef = "develop";
    pullRequestReads = 0;
  }
}

async function assertUnclassifiedCancellation() {
  const originalPaginate = github.paginate;
  currentHeadSha = headSha; currentBaseSha = baseSha;
  currentBaseRef = "develop"; pullRequestReads = 0;
  github.paginate = async (method, input) => {
    const rows = await originalPaginate(method, input);
    if (method !== codeqlListWorkflowRuns || input.workflow_id !== "codeql.yml") return rows;
    const prior = rows.find(row => row.id === 200);
    return rememberWorkflowRuns([
      ...rows,
      {...prior, id: 280, created_at: "2026-09-23T00:00:00Z", status: "completed", conclusion: "cancelled"},
    ]);
  };
  const start = calls.updated.length;
  try { await run(github, context, core); } finally { github.paginate = originalPaginate; }
  if (!jobRequests.some(({run_id}) => run_id === 280) ||
      !calls.updated.slice(start).some(({body}) => body.includes("CodeQL gate: `cancelled`"))) {
    throw new Error("a native cancellation with no jobs must not be presumed metadata");
  }
}

async function assertExactBaseRef() {
  const originalPaginate = github.paginate;
  const originalActions = github.rest.actions;
  const originalRequest = github.request;
  const originalExistingBody = existingBody;
  currentBaseRef = "main";
  try {
    const pendingStart = calls.updated.length;
    const jobStart = jobRequests.length;
    await run(github, context, core);
    if (jobRequests.length !== jobStart ||
        !calls.updated.slice(pendingStart).some(({body}) =>
          body.includes("CodeQL gate: `pending`") && body.includes("License gate: `pending`"))) {
      throw new Error("same-SHA retarget must not read or reuse old-ref jobs");
    }

    github.paginate = async (method, input) => {
      const rows = await originalPaginate(method, input);
      if (method !== codeqlListWorkflowRuns) return rows;
      return rememberWorkflowRuns(rows.map(row => [200, 300].includes(row.id)
        ? {...row, conclusion: "success", pull_requests: [association("develop", 99), association("main")]} : row));
    };
    github.request = async (route, input) => {
      const {data} = await originalRequest(route, input);
      return {data: {...data, jobs: data.jobs.map(job => ({...job, conclusion: "success",
        steps: job.steps?.map(step => ({...step, conclusion: "success"})),
      }))}};
    };
    const passStart = calls.updated.length;
    await run(github, context, core);
    if (!calls.updated.slice(passStart).some(({body}) => body.includes("checks passed"))) {
      throw new Error("valid producers for the new base ref must qualify after a same-SHA retarget");
    }

    const beforeReadback = mutationCounts();
    github.rest.actions = {...originalActions, getWorkflowRun: async input => {
      const {data} = await originalActions.getWorkflowRun(input);
      return {data: {...data, pull_requests: [association("develop")]}};
    }};
    await run(github, context, core);
    if (mutationsChanged(beforeReadback)) throw new Error("producer ref changes on readback must prevent publication");

    github.rest.actions = {...originalActions, getWorkflowRun: async input => {
      const result = await originalActions.getWorkflowRun(input);
      currentBaseRef = "develop";
      return result;
    }};
    const beforeLiveChange = mutationCounts();
    await run(github, context, core);
    if (mutationsChanged(beforeLiveChange)) throw new Error("a live ref change at the same base SHA must prevent publication");

    github.rest.actions = originalActions;
    const exactPaginate = github.paginate;
    const exactRequest = github.request;
    currentBaseRef = "main";
    github.request = async (route, input) => {
      const {data} = await exactRequest(route, input);
      return {data: {...data, jobs: data.jobs.map(job => job.name === "License Gate"
        ? {...job, conclusion: "failure"} : job)}};
    };
    for (const pull_requests of [[], [{number: 42}], [association("main"), association("develop")]]) {
      github.paginate = async (method, input) => {
        const rows = await exactPaginate(method, input);
        if (method !== codeqlListWorkflowRuns) return rows;
        return rememberWorkflowRuns(rows.map(row =>
          row.id === 270 ? {...row, pull_requests} :
          row.id === 300 ? {...row, conclusion: "failure"} : row));
      };
      const start = calls.updated.length;
      const jobs = jobRequests.length;
      await run(github, context, core);
      const reads = jobRequests.slice(jobs);
      if (reads.some(({run_id}) => run_id === 200 || run_id === 270) ||
          !reads.some(({run_id}) => run_id === 300) ||
          !calls.updated.slice(start).some(({body}) => body.includes("CodeQL gate: `unavailable`") &&
            body.includes("License gate: `failure`") && body.includes("checks failed"))) {
        throw new Error("unattributed CodeQL must not hide a verified License failure or reuse older CodeQL proof");
      }
      existingBody = "";
    }
  } finally {
    currentBaseRef = "develop";
    existingBody = originalExistingBody;
    github.paginate = originalPaginate;
    github.rest.actions = originalActions;
    github.request = originalRequest;
  }
}
async function assertSkippedRequiredGates() {
  const originalRequest = github.request;
  const originalPaginate = github.paginate;
  try {
    for (const [jobName, label] of [["CodeQL Gate", "CodeQL gate"], ["License Gate", "License gate"]]) {
      github.paginate = async (method, input) => {
        const rows = await originalPaginate(method, input);
        return method === codeqlListWorkflowRuns
          ? rememberWorkflowRuns(rows.map(row => row.id === 200 ? {...row, conclusion: "success"} : row)) : rows;
      };
      github.request = async (route, input) => {
        const {data} = await originalRequest(route, input);
        if (![200, 300].includes(input.run_id)) return {data};
        return {data: {...data, jobs: data.jobs.map(job => {
          const conclusion = [jobName, "CodeQL Analysis (java)"].includes(job.name) ? "skipped" : "success";
          return {...job, conclusion, steps: job.steps?.map(step => ({...step, conclusion}))};
        })}};
      };
      const start = calls.updated.length;
      await run(github, context, core);
      if (!calls.updated.slice(start).some(({body}) => body.includes(label + ": `unavailable`") &&
          body.includes("Static analysis evidence is unavailable") &&
          body.includes("CodeQL analysis (java): `skipped`"))) {
        throw new Error("a skipped required gate must be unavailable while a skipped detail remains skipped");
      }
    }
    github.paginate = async (method, input) => {
      const rows = await originalPaginate(method, input);
      return method === codeqlListWorkflowRuns
        ? rememberWorkflowRuns(rows.map(row => row.id === 200 ? {...row, conclusion: "cancelled"} : row)) : rows;
    };
    for (const gateConclusion of ["skipped", "failure"]) {
      github.request = async (route, input) => {
        const {data} = await originalRequest(route, input);
        if (input.run_id !== 200) return {data};
        return {data: {...data, jobs: data.jobs.map(job => job.name === "CodeQL Gate"
          ? {...job, conclusion: gateConclusion} : job)}};
      };
      const start = calls.updated.length;
      await run(github, context, core);
      const shown = gateConclusion === "skipped" ? "cancelled" : gateConclusion;
      if (!calls.updated.slice(start).some(({body}) => body.includes("CodeQL gate: `" + shown + "`"))) {
        throw new Error("a cancelled attempt must preserve the outcome of an executed gate or report run cancellation");
      }
    }
  } finally {
    github.request = originalRequest;
    github.paginate = originalPaginate;
  }
}
async function assertDuplicateDeletionRecovery() {
  const originalPaginate = github.paginate;
  const originalIssues = github.rest.issues;
  const comments = [
    {id: 2, user: {login: "github-actions[bot]"}, body: "### Static Analysis Summary\nold"},
    {id: 3, user: {login: "github-actions[bot]"}, body: "### Static Analysis Summary\nduplicate"},
  ];
  const writes = {updated: [], created: [], deleted: []};
  const deletionFailure = {status: 500};
  let failDeletion = true;
  github.paginate = async (method, input) => method === commentsList
    ? comments.map(comment => ({...comment})) : originalPaginate(method, input);
  github.rest.issues = {
    ...originalIssues,
    updateComment: async input => {
      writes.updated.push(input);
      const comment = comments.find(({id}) => id === input.comment_id);
      if (!comment) throw new Error("recovery must update the stored canonical comment");
      comment.body = input.body;
    },
    createComment: async input => {
      writes.created.push(input);
      comments.push({id: 4, user: {login: "github-actions[bot]"}, body: input.body});
    },
    deleteComment: async ({comment_id}) => {
      writes.deleted.push(comment_id);
      if (failDeletion) throw deletionFailure;
      const index = comments.findIndex(({id}) => id === comment_id);
      if (index === -1) throw new Error("recovery must delete the stored duplicate");
      comments.splice(index, 1);
    },
  };
  try {
    let failed = false;
    try { await run(github, context, core); } catch (error) {
      if (error !== deletionFailure) throw error;
      failed = true;
    }
    if (!failed || writes.updated.length !== 1 || writes.updated[0].comment_id !== 2 ||
        writes.created.length || writes.deleted.length !== 1 || writes.deleted[0] !== 3 ||
        comments.length !== 2 || comments[0].body !== writes.updated[0].body ||
        !comments[0].body.includes("checks failed")) {
      throw new Error("duplicate deletion failure must propagate after persisting the canonical update");
    }
    const publishedBody = comments[0].body;
    failDeletion = false;
    await run(github, context, core);
    if (writes.updated.length !== 1 || writes.created.length ||
        writes.deleted.length !== 2 || writes.deleted[1] !== 3 ||
        comments.length !== 1 || comments[0].id !== 2 || comments[0].body !== publishedBody) {
      throw new Error("later callback must finish duplicate deletion without republishing the canonical summary");
    }
  } finally {
    github.paginate = originalPaginate;
    github.rest.issues = originalIssues;
  }
}
async function assertInterruptedRecovery() {
  const originalPaginate = github.paginate;
  const reset = () => {
    currentHeadSha = headSha; currentBaseSha = baseSha; pullRequestReads = 0;
    Object.assign(context.payload.workflow_run, {
      name: "CodeQL Analysis", path: ".github/workflows/codeql.yml", head_sha: headSha,
      display_title: `CodeQL Analysis pr-42 base-${baseSha} head-${headSha}`,
    });
    for (const values of Object.values(calls)) values.length = 0;
  };
  reset();
  changeHeadDuringRun = true;
  await run(github, context, core);
  if (calls.updated.length || calls.created.length || calls.deleted.length) {
    throw new Error("head movement during reconciliation must not write stale proof");
  }
  changeHeadDuringRun = false;
  reset();
  changeHeadDuringComments = true;
  await run(github, context, core);
  changeHeadDuringComments = false;
  if (calls.updated.length || calls.created.length || calls.deleted.length) {
    throw new Error("head movement while listing comments must not write stale proof");
  }
  reset();
  let commentsListed = false;
  github.paginate = async (method, input) => {
    const rows = await originalPaginate(method, input);
    if (method === commentsList) commentsListed = true;
    if (commentsListed && method === codeqlListWorkflowRuns && input.workflow_id === "codeql.yml") {
      const next = {...rows.find(row => row.id === 200), id: 390, created_at: "2026-09-27T00:00:00Z",
        status: "in_progress", conclusion: null};
      return rememberWorkflowRuns([...rows, next]);
    }
    return rows;
  };
  try {
    await run(github, context, core);
    if (!commentsListed || calls.updated.length || calls.created.length || calls.deleted.length) {
      throw new Error("newer pending producer must prevent an obsolete failure comment");
    }
  } finally {
    github.paginate = originalPaginate;
  }
  reset();
  github.paginate = async () => { throw new Error("provider interrupted"); };
  let failed = false;
  try { await run(github, context, core); } catch (error) {
    if (error.message !== "provider interrupted") throw error;
    failed = true;
  } finally { github.paginate = originalPaginate; }
  if (!failed || calls.updated.length || calls.created.length || calls.deleted.length) {
    throw new Error("failed snapshot must propagate without publication");
  }
  // A retained/pending callback or explicit rerun can recover; no false success
  // or automatic retry is invented when the provider is unavailable.
  await run(github, context, core);
  if (calls.updated.length !== 1 || !calls.updated[0].body.includes("checks failed")) {
    throw new Error("later callback must recover after interrupted reconciliation");
  }
}
const initialCallbackStart = jobRequests.length;
run(github, context, core).then(async () => {
  if (!jobRequests.slice(initialCallbackStart).some(input => input.run_id === 270 && input.attempt_number === 1)) {
    throw new Error("initial metadata race was not classified from its exact candidate attempt");
  }
  if (calls.paginate.length !== 5) throw new Error(`expected five paginated calls for the failed snapshot, got ${calls.paginate.length}`);
  if (!calls.paginate.every(({ input }) => input.per_page === 100)) throw new Error("all API listings must request page size 100");
  if (calls.updated.length !== 1 || calls.updated[0].comment_id !== 2) throw new Error("oldest bot summary was not updated");
  if (calls.deleted.length !== 1 || calls.deleted[0] !== 3) throw new Error("only the later duplicate should be deleted");
  if (calls.created.length !== 0) throw new Error("existing bot summary should be updated");
  if (!calls.updated[0].body.includes("❌ Static analysis checks failed")) throw new Error("new failure was masked by the older success");
  if (!calls.updated[0].body.includes("CodeQL gate: `failure`")) throw new Error("latest CodeQL gate result was not selected");
  const canonicalBody = calls.updated[0].body;
  assert(canonicalBody.includes(`Source: base develop@${baseSha}, head ${headSha}`));
  const source = context.payload.workflow_run;
  const validSource = {...source};
  for (const invalid of [
    {name: "Forged workflow name"},
    {head_sha: "invalid"},
    {display_title: `CodeQL Analysis pr-42 base-invalid head-${headSha}`},
    {path: ".github/workflows/unrelated.yml"},
  ]) {
    Object.assign(source, validSource, invalid);
    const before = mutationCounts();
    await run(github, context, core);
    assert(!mutationsChanged(before), "invalid source must not alter comments");
    assert.equal(calls.paginate.length, 5, "invalid source must not query runs");
  }
  Object.assign(source, validSource);
  pullRequestReads = 0;
  changeBaseDuringRun = true;
  const beforeRetarget = mutationCounts();
  await run(github, context, core);
  assert(!mutationsChanged(beforeRetarget), "base change during summarization must prevent writes");

  currentBaseSha = baseSha;
  pullRequestReads = 0;
  changeBaseDuringRun = false;
  source.name = source.display_title;
  calls.deleted.length = 0;
  deleteStatus = 404;
  await run(github, context, core);
  assert.deepEqual(calls.deleted, [3], "an already-deleted duplicate remains harmless");

  const beforeUnchanged = mutationCounts();
  existingBody = canonicalBody;
  deleteStatus = null;
  await run(github, context, core);
  assert.deepEqual(mutationCounts(), [beforeUnchanged[0], beforeUnchanged[1], beforeUnchanged[2] + 1],
    "identical summaries still remove duplicates");

  existingBody = "### Static Analysis Summary\nold";
  deleteStatus = 500;
  await assert.rejects(() => run(github, context, core), {status: 500});
  deleteStatus = null;
  await assertDuplicateDeletionRecovery();
  await assertCompletionOrders();
  await assertAttemptEvidencePinnedWhenLiveHeadAdvances();
  await assertProducerSelectionRace();
  await assertSharedJobInventoryBudget();
  await assertSharedJobInventoryBudget(11);
  await assertSharedJobInventoryBudget(20);
  await assertSharedJobInventoryBudget(21);
  await assertFinalProducerRead();
  await assertLicenseSetupFailureClassification();
  await assertCodeqlSetupFailureClassification();
  await assertUnclassifiedCancellation();
  await assertExactBaseRef();
  await assertSkippedRequiredGates();
  await assertInterruptedRecovery();
  await assertAssociationSelection();
  const savedRequest = github.request;
  const savedPaginate = github.paginate;
  github.paginate = async (method, input) => {
    const rows = await savedPaginate(method, input);
    return method === codeqlListWorkflowRuns && input.workflow_id === "codeql.yml"
      ? rememberWorkflowRuns(rows.map(row =>
        row.id === 200 ? {...row, run_attempt: 2, status: "in_progress", conclusion: null} : row))
      : rows;
  };
  const rerunStart = calls.updated.length;
  await run(github, context, core);
  const rerunWrites = calls.updated.slice(rerunStart);
  github.paginate = savedPaginate;
  if (!jobRequests.some(input => input.run_id === 200 && input.attempt_number === 2) ||
      !rerunWrites.some(row => row.body.includes("CodeQL gate: \`in_progress\`")) ||
      rerunWrites.some(row => row.body.includes("checks passed"))) {
    throw new Error("a prior attempt's status cannot replace the selected running rerun");
  }
  github.paginate = async (method, input) => {
    const rows = await savedPaginate(method, input);
    return method === codeqlListWorkflowRuns && input.workflow_id === "codeql.yml"
      ? rememberWorkflowRuns(rows.map(row => row.id === 270 ? {...row, conclusion: "startup_failure"} : row))
      : rows;
  };
  const rawNameStart = calls.updated.length;
  await run(github, context, core);
  if (!calls.updated.slice(rawNameStart).some(row => row.body.includes("CodeQL gate: \`startup_failure\`"))) {
    throw new Error("a terminal workflow failure with a raw skipped gate name must remain visible");
  }
  github.paginate = savedPaginate;
  let partialAttempt = 2, partialConclusion = "success";
  github.request = async (route, input) => {
    if (input.run_id !== 200) return savedRequest(route, input);
    if (input.attempt_number !== partialAttempt) throw new Error("wrong attempt for missing language proof");
    const job = (id, name) => ({id, name, run_id: 200, run_attempt: partialAttempt, head_sha: currentHeadSha,
      status: "completed", conclusion: "success",
      steps: name === "CodeQL Gate" ? [
        {name: "Enforce successful CodeQL analysis", status: "completed", conclusion: "success"},
      ] : [],
    });
    return {data: {total_count: 2, jobs: [job(20021, "CodeQL Gate"), job(20022, "CodeQL Analysis (javascript-typescript)")]}};
  };
  github.paginate = async (method, input) => {
    const rows = await savedPaginate(method, input);
    return method === codeqlListWorkflowRuns && input.workflow_id === "codeql.yml"
      ? rememberWorkflowRuns(rows.map(row => row.id === 200 ? {...row, run_attempt: partialAttempt, conclusion: partialConclusion} : row))
      : rows;
  };
  const partialStart = calls.updated.length;
  await run(github, context, core);
  if (!calls.updated.slice(partialStart).some(row => row.body.includes("CodeQL analysis (java): \`unavailable\`") &&
      row.body.includes("CodeQL analysis (javascript-typescript): \`success\`"))) {
    throw new Error("a partial rerun cannot report an unobserved language as skipped");
  }
  partialAttempt = 1;
  partialConclusion = "stale";
  const staleLanguageStart = calls.updated.length;
  await run(github, context, core);
  if (!calls.updated.slice(staleLanguageStart).some(row =>
      row.body.includes("CodeQL analysis (java): `unavailable`") &&
      row.body.includes("CodeQL analysis (javascript-typescript): `success`"))) {
    throw new Error("a stale first attempt cannot report an unobserved language as skipped");
  }
  github.paginate = savedPaginate;
  github.request = async (route, input) => {
    if (input.run_id !== 270) return savedRequest(route, input);
    return {data: {total_count: 1, jobs: [{
      id: 2701, run_id: input.run_id, run_attempt: input.attempt_number,
      head_sha: currentHeadSha, name: "Unrelated job",
      status: "completed", conclusion: "success",
    }]}};
  };
  for (const [status, conclusion, shown, headline] of [
    ["in_progress", null, "in_progress", "still running"],
    ["completed", "success", "unavailable", "evidence is unavailable"],
    ["completed", "skipped", "unavailable", "evidence is unavailable"],
    ["completed", null, "unavailable", "evidence is unavailable"],
    ...["failure", "cancelled", "timed_out", "action_required", "startup_failure"]
      .map(value => ["completed", value, value, "checks failed"]),
  ]) {
    github.paginate = async (method, input) => {
      const rows = await savedPaginate(method, input);
      return method === codeqlListWorkflowRuns && input.workflow_id === "codeql.yml"
        ? rememberWorkflowRuns(rows.map(row => row.id === 270 ? {...row, status, conclusion} : row))
        : rows;
    };
    const start = calls.updated.length;
    await run(github, context, core);
    const writes = calls.updated.slice(start);
    if (!writes.some(row => row.body.includes("CodeQL gate: \`" + shown + "\`") && row.body.includes(headline)) ||
        writes.some(row => row.body.includes("checks passed"))) {
      throw new Error(`no-gate candidate ${status}/${conclusion} must display ${shown} and ${headline}`);
    }
    if (status === "completed" && ["startup_failure", "failure"].includes(conclusion)) {
      const unavailable = String.fromCharCode(96) + "unavailable" + String.fromCharCode(96);
      if (!writes.some(row =>
        row.body.includes("CodeQL analysis (java): " + unavailable) &&
        row.body.includes("CodeQL analysis (javascript-typescript): " + unavailable))) {
        throw new Error("missing CodeQL language jobs on " + conclusion + " must display unavailable");
      }
    }
  }
  github.paginate = savedPaginate;
  for (const nonterminal of ["requested", "waiting"]) {
    github.request = async (route, input) => {
      const response = await savedRequest(route, input);
      if (input.run_id === 200) {
        const gate = response.data.jobs.find(job => job.name === "CodeQL Gate");
        gate.status = nonterminal;
        gate.conclusion = null;
      }
      return response;
    };
    const requestedStart = calls.updated.length;
    await run(github, context, core);
    if (!calls.updated.slice(requestedStart).some(row =>
        row.body.includes("Static analysis checks are still running") &&
        row.body.includes("⏳ CodeQL gate: `" + nonterminal + "`")) ||
        calls.updated.slice(requestedStart).some(row => row.body.includes("checks passed"))) {
      throw new Error("a " + nonterminal + " exact gate must display as pending");
    }
  }
  github.request = async (route, input) => {
    const response = await savedRequest(route, input);
    if (input.run_id === 200) {
      const gate = response.data.jobs.find(job => job.name === "CodeQL Gate");
      gate.conclusion = "stale";
    }
    return response;
  };
  const staleGateStart = calls.updated.length;
  await run(github, context, core);
  const staleGateWrites = calls.updated.slice(staleGateStart);
  if (!staleGateWrites.some(row => row.body.includes("evidence is unavailable") &&
      row.body.includes("CodeQL gate: `unavailable`")) ||
      staleGateWrites.some(row => row.body.includes("checks passed"))) {
    throw new Error("a completed stale gate cannot report a passing summary");
  }
  github.request = savedRequest;
  const savedActions = github.rest.actions;
  const staleBefore = mutationCounts();
  github.rest.actions = {...savedActions, getWorkflowRun: async (input) => {
    const {data} = await savedActions.getWorkflowRun(input);
    return {data: {...data, run_attempt: data.run_attempt + 1}};
  }};
  try { await run(github, context, core); }
  finally { github.rest.actions = savedActions; }
  if (mutationsChanged(staleBefore)) {
    throw new Error("a producer rerun after evidence read must not mutate comments");
  }
  const beforeHeadMovement = mutationCounts();
  github.rest.actions = {...savedActions, getWorkflowRun: async (input) => {
    const response = await savedActions.getWorkflowRun(input);
    currentHeadSha = "e".repeat(40);
    return response;
  }};
  try { await run(github, context, core); }
  finally { github.rest.actions = savedActions; currentHeadSha = headSha; }
  if (mutationsChanged(beforeHeadMovement)) {
    throw new Error("head movement during producer recheck must not mutate comments");
  }

  let currentAttempt = 1;
  github.rest.actions = {...savedActions, getWorkflowRun: async (input) => {
    const {data} = await savedActions.getWorkflowRun(input);
    return {data: input.run_id === 200 ? {...data, run_attempt: currentAttempt} : data};
  }};
  for (const fault of ["attempt", "duplicate", "head"]) {
    github.request = async (route, input) => {
      const response = await savedRequest(route, input);
      if (input.run_id !== 200) return response;
      const jobs = response.data.jobs;
      const gate = jobs.find(job => job.name === "CodeQL Gate");
      if (fault === "duplicate") jobs.push({...gate, id: gate.id + 50000});
      else if (fault === "head") gate.head_sha = "e".repeat(40);
      else gate.run_attempt = input.attempt_number + 1;
      return {data: {jobs, total_count: jobs.length}};
    };
    const unavailableStart = calls.updated.length;
    await run(github, context, core);
    const newWrites = calls.updated.slice(unavailableStart);
    const last = newWrites.at(-1);
    if (!last?.body.includes("Static analysis evidence is unavailable") ||
        !last.body.includes("CodeQL gate: \`unavailable\`") ||
        newWrites.some(row => row.body.includes("checks passed"))) {
      throw new Error("untrustworthy exact-attempt inventory must not leave a green summary");
    }
  }
  currentAttempt = 2;
  const staleAttemptWrites = mutationCounts();
  let staleAttemptRefused = false;
  try { await run(github, context, core); } catch (error) {
    staleAttemptRefused = error.message.includes("cannot confirm the current workflow attempt");
  } finally { github.rest.actions = savedActions; }
  if (!staleAttemptRefused || mutationsChanged(staleAttemptWrites)) {
    throw new Error("an older ambiguous snapshot must not overwrite a newer summary");
  }
  for (const total_count of [101, 2]) {
    const writesBefore = mutationCounts();
    github.request = async (route, input) => {
      const {data} = await savedRequest(route, input);
      return {data: {total_count, jobs: total_count === 2 ? data.jobs.slice(0, 1) : []}};
    };
    let refused = false;
    try { await run(github, context, core); } catch (error) {
      refused = error.message.includes("jobs are incomplete");
    } finally { github.request = savedRequest; }
    if (!refused || mutationsChanged(writesBefore)) throw new Error("incomplete candidate jobs must not mutate comments");
  }
  console.log("static analysis summary behavioral contract passed");
}).catch((error) => {
  console.error(error.stack || error);
  process.exit(1);
});
NODE

echo "static analysis summary contract passed"
