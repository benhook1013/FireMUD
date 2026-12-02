"use strict";

// Behaviour test for the live-API preview runtime refresh observer.
const test = require("node:test");
const assert = require("node:assert/strict");
const path = require("node:path");

const observe = require(path.join(__dirname, "../hosted/preview/preview-runtime-refresh.cjs"));

const sha = (c) => c.repeat(40);
const repo = { owner: "owner", repo: "repo" };
const full = "owner/repo";

function fixture({ run = {}, pull = {}, pulls, baseSha = sha("b"), parents, eligible = true, tag, refError } = {}) {
  const livePull = {
    number: 7, state: "open", mergeable: true, merge_commit_sha: sha("d"),
    head: { sha: sha("c"), repo: { full_name: full } },
    base: { ref: "develop", repo: { full_name: full } },
    ...pull,
  };
  const calls = { dispatches: [], pullsGet: [], pullsList: [], refs: [], commits: [] };
  const github = {
    rest: {
      pulls: {
        get: async ({ pull_number }) => {
          calls.pullsGet.push(pull_number);
          const next = pulls?.shift() ?? {};
          return { data: { ...livePull, ...next, number: pull_number } };
        },
        list: async (args) => { calls.pullsList.push(args.head); return { data: [{ number: 7 }] }; },
      },
      git: { getRef: async ({ ref }) => {
        calls.refs.push(ref);
        if (refError) throw Object.assign(new Error("ref"), { status: refError });
        return { data: { object: { sha: baseSha } } };
      } },
      repos: {
        getCommit: async ({ ref }) => calls.commits.push(ref) && ({ data: { sha: sha("d"), parents: (parents ?? [baseSha, sha("c")]).map((s) => ({ sha: s })) } }),
        createDispatchEvent: async (args) => { calls.dispatches.push(args); },
      },
    },
  };
  const context = {
    repo,
    payload: { workflow_run: {
      event: "pull_request", head_repository: { full_name: full }, head_branch: "feature",
      path: ".github/workflows/preview.yml",
      pull_requests: [{ number: 7, base: { ref: "develop", sha: sha("a") } }],
      ...run,
    } },
  };
  const core = { info: () => {} };
  return {
    calls,
    run: () => observe({ github, context, core, isEligible: () => eligible, imageTag: tag ?? ((merge) => `pr-merge-${merge}`), wait: async () => {} }),
  };
}

test("dispatches the live tuple when the base moved since the event", async () => {
  const f = fixture();
  await f.run();
  assert.equal(f.calls.dispatches.length, 1);
  assert.equal(f.calls.dispatches[0].event_type, "pr-runtime-base-refresh");
  assert.deepEqual(f.calls.dispatches[0].client_payload, {
    pr_number: "7", base_ref: "develop", base_sha: sha("b"), head_sha: sha("c"), merge_sha: sha("d"),
  });
  assert.deepEqual([f.calls.refs, f.calls.commits], [["heads/develop"], [sha("d")]], "reads the live base ref and test merge");
});

test("skips when the native build already covers the live main/develop base", async () => {
  const f = fixture({ run: { pull_requests: [{ number: 7, base: { ref: "develop", sha: sha("b") } }] } });
  await f.run();
  assert.equal(f.calls.dispatches.length, 0);
});

test("an empty association falls back to the refs/pull path", async () => {
  const f = fixture({ run: { pull_requests: [], path: ".github/workflows/preview.yml@refs/pull/9/merge" } });
  await f.run();
  assert.deepEqual(f.calls.pullsGet, [9]);
  assert.equal(f.calls.dispatches.length, 1);
  assert.deepEqual(f.calls.dispatches[0].client_payload, {
    pr_number: "9", base_ref: "develop", base_sha: sha("b"), head_sha: sha("c"), merge_sha: sha("d"),
  });
});

test("an empty association without a PR path looks the PR up by head branch", async () => {
  const f = fixture({ run: { pull_requests: [] } });
  await f.run();
  assert.deepEqual(f.calls.pullsList, ["owner:feature"]);
  assert.equal(f.calls.dispatches.length, 1);
});

test("never dispatches for a stale merge, an ineligible or closed PR, base images or a fork", async () => {
  for (const options of [
    { parents: [sha("e"), sha("c")] },
    { parents: [sha("b"), sha("e")] },
    { eligible: false },
    { pull: { state: "closed" } },
    { pull: { mergeable: null } },
    { tag: () => sha("b") },
    { run: { head_repository: { full_name: "fork/repo" } } },
  ]) {
    const f = fixture(options);
    await f.run();
    assert.equal(f.calls.dispatches.length, 0, JSON.stringify(options));
  }
});

test("retries pending mergeability before deciding", async () => {
  const f = fixture({ pulls: [{ mergeable: null }, { mergeable: null }] });
  await f.run();
  assert.deepEqual(f.calls.pullsGet, [7, 7, 7]);
  assert.equal(f.calls.dispatches.length, 1);
});

test("a deleted base branch skips the candidate; other ref errors stay fatal", async () => {
  const missing = fixture({ refError: 404 });
  await missing.run();
  assert.equal(missing.calls.dispatches.length, 0);
  await assert.rejects(fixture({ refError: 503 }).run());
});
