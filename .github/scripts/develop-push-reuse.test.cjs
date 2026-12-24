"use strict";

const test = require("node:test");
const assert = require("node:assert/strict");
const { findReusablePrRun } = require("./develop-push-reuse.cjs");

const BASE = "a".repeat(40);
const HEAD = "b".repeat(40);
const MERGE = "c".repeat(40);

function world(overrides = {}) {
  const w = {
    parents: [BASE, HEAD],
    pulls: [{
      number: 7, merge_commit_sha: MERGE, merged_at: "2026-12-24T00:00:00Z",
      base: { ref: "develop", repo: { full_name: "o/r" } }, head: { sha: HEAD, repo: { full_name: "o/r" } },
    }],
    timeline: [],
    issueEvents: [],
    runs: [{
      id: 11, run_attempt: 1, display_title: `CI — Validation pr-7 base-${BASE} head-${HEAD}`,
      conclusion: "success", head_sha: HEAD, path: ".github/workflows/ci.yml",
      head_repository: { full_name: "o/r" }, created_at: "2026-12-23T12:00:00Z", html_url: "https://example/run/11",
    }],
    gate: {
      name: "Validation Gate", conclusion: "success",
      steps: [
        { name: "Preserve successful required gate on metadata-only edit", conclusion: "skipped" },
        { name: "Enforce validation success", conclusion: "success" },
      ],
    },
    ...overrides,
  };
  const github = {
    rest: {
      repos: {
        getCommit: async () => ({ data: { sha: MERGE, parents: w.parents.map((sha) => ({ sha })) } }),
        listPullRequestsAssociatedWithCommit: async () => ({ data: w.pulls }),
      },
      issues: { listEventsForTimeline: "timeline", listEvents: "issue-events" },
      actions: { listWorkflowRuns: async () => ({ data: { workflow_runs: w.runs } }) },
    },
    paginate: async (route, params) => {
      if (route === "timeline") return w.timeline;
      if (route === "issue-events") {
        assert.deepEqual(params, { owner: "o", repo: "r", issue_number: 7, per_page: 100 });
        return w.issueEvents;
      }
      assert.equal(route, "GET /repos/{owner}/{repo}/actions/runs/{run_id}/attempts/{attempt_number}/jobs");
      return [w.gate];
    },
  };
  const context = {
    eventName: "push", ref: "refs/heads/develop", sha: MERGE, repo: { owner: "o", repo: "r" },
    payload: { forced: false, before: BASE, after: MERGE },
    ...(overrides.context || {}),
  };
  return { github, context };
}

test("reuses the passed PR run for the exact merge", async () => {
  const { github, context } = world();
  assert.deepEqual(await findReusablePrRun(github, context),
    { runId: 11, runAttempt: 1, pr: 7, url: "https://example/run/11" });
});

test("reuses an exact successful run created after the latest retarget", async () => {
  const { github, context } = world({ issueEvents: [
    { event: "base_ref_changed", created_at: "2026-12-23T11:00:00Z" },
    { event: "automatic_base_change_succeeded", created_at: "2026-12-23T11:30:00Z" },
    { event: "base_ref_changed", created_at: "2026-12-23T10:00:00Z" },
  ] });
  assert.equal((await findReusablePrRun(github, context)).runId, 11);
});

test("runs its own checks when anything differs", async (t) => {
  const base = world().context;
  const otherBase = {
    number: 7, merge_commit_sha: MERGE, merged_at: "2026-12-24T00:00:00Z",
    base: { ref: "main", repo: { full_name: "o/r" } }, head: { sha: HEAD, repo: { full_name: "o/r" } },
  };
  const otherRun = {
    id: 12, run_attempt: 1, display_title: `CI — Validation pr-7 base-${"d".repeat(40)} head-${HEAD}`,
    conclusion: "success", head_sha: HEAD, path: ".github/workflows/ci.yml",
    head_repository: { full_name: "o/r" }, created_at: "2026-12-23T12:00:00Z", html_url: "https://example/run/12",
  };
  const cases = {
    "a main push": { context: { ...base, ref: "refs/heads/main" } },
    "a PR event": { context: { ...base, eventName: "pull_request" } },
    "a forced push": { context: { ...base, payload: { ...base.payload, forced: true } } },
    "a squash merge": { parents: [BASE] },
    "develop moved before the merge": { context: { ...base, payload: { ...base.payload, before: "d".repeat(40) } } },
    "no merged PR": { pulls: [] },
    "a PR into another branch": { pulls: [otherBase] },
    "a run for another base": { runs: [otherRun] },
    "a run from before a retarget on a later issue-events page": { issueEvents: [
      ...Array.from({ length: 100 }, () => ({ event: "labeled" })),
      { event: "base_ref_changed", created_at: "2026-12-23T13:00:00Z" },
    ] },
    "a run from before an automatic retarget": { issueEvents: [
      { event: "automatic_base_change_succeeded", created_at: "2026-12-23T13:00:00Z" },
    ] },
    "a run at the same second as a retarget": { issueEvents: [
      { event: "base_ref_changed", created_at: "2026-12-23T12:00:00Z" },
    ] },
    "a retarget without a valid timestamp": { issueEvents: [{ event: "base_ref_changed" }] },
    "a failed gate": { gate: { name: "Validation Gate", conclusion: "failure", steps: [] } },
    "a preserved metadata-only gate": { gate: { name: "Validation Gate", conclusion: "success", steps: [
      { name: "Preserve successful required gate on metadata-only edit", conclusion: "success" },
      { name: "Enforce validation success", conclusion: "skipped" },
    ] } },
  };
  for (const [name, overrides] of Object.entries(cases)) {
    await t.test(name, async () => {
      const { github, context } = world(overrides);
      assert.equal(await findReusablePrRun(github, context), null);
    });
  }
});
