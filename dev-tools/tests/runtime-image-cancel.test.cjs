const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');

const workflow = fs.readFileSync(path.join(__dirname, '../../.github/workflows/runtime-images.yml'), 'utf8');
const step = workflow.split('      - name: Cancel superseded runs for this PR\n')[1]
  .split('      - name: Compute smoke scope\n')[0];
const script = step.split('          script: |\n')[1];
const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;
const runStep = new AsyncFunction('context', 'github', 'core', script);
const head = 'a'.repeat(40);
const base = 'b'.repeat(40);
const merge = 'c'.repeat(40);
const other = 'd'.repeat(40);
const repo = { owner: 'example', repo: 'game' };
const repoIdentity = { full_name: 'example/game' };
const ref = 'stack/parent';
const live = {
  state: 'open',
  mergeable: true,
  head: { sha: head, repo: repoIdentity },
  base: { sha: base, ref, repo: repoIdentity },
  merge_commit_sha: merge,
  labels: [{ name: 'preview:priority' }],
};

async function evaluate({
  native = false, pulls = [live], refSha = base, parents = [base, head],
} = {}) {
  const cancellations = [];
  let prReads = 0;
  const listWorkflowRuns = Symbol('listWorkflowRuns');
  const github = {
    rest: {
      pulls: { get: async () => ({ data: pulls[Math.min(prReads++, pulls.length - 1)] }) },
      git: {
        getRef: async (arg) => {
          assert.equal(arg.ref, 'heads/stack/parent');
          return { data: { ref: 'refs/heads/stack/parent', object: { sha: refSha } } };
        },
        getCommit: async (arg) => {
          assert.equal(arg.commit_sha, merge);
          return { data: { sha: merge, parents: parents.map((sha) => ({ sha })) } };
        },
      },
      actions: {
        listWorkflowRuns,
        cancelWorkflowRun: async ({ run_id }) => cancellations.push(run_id),
      },
    },
    paginate: async (method, { status }) => {
      assert.equal(method, listWorkflowRuns);
      if (status !== 'in_progress') return [];
      const makeRun = (id, sha, event = 'repository_dispatch') => ({
        id, event, display_title: `Build Runtime Images pr-17 base-${base} head-${head} merge-${sha} mode-required`,
      });
      return [makeRun(19, other), makeRun(11, merge), makeRun(12, other, 'pull_request'), makeRun(21, other)];
    },
  };
  const payload = native ? { pull_request: { ...live, number: 17 } }
    : { client_payload: { pr_number: 17, head_sha: head, base_sha: base, base_ref: ref, merge_sha: merge } };
  await runStep({
    repo, runId: 20, sha: merge, payload, eventName: native ? 'pull_request' : 'repository_dispatch',
  }, github, { info() {}, warning() {} });
  return cancellations;
}

test('a current tuple keeps same-merge and newer runs, and refresh keeps native runs', async () => {
  assert.deepEqual(await evaluate(), [19]);
  assert.deepEqual(await evaluate({ native: true, pulls: [{ ...live, labels: [] }] }), [19, 12]);
});

test('cancellation requires a current clean PR, current branch ref, and ordered merge parents', async () => {
  for (const options of [
    { pulls: [{ ...live, base: { ...live.base, sha: other } }] },
    { pulls: [{ ...live, merge_commit_sha: other }] },
    { pulls: [{ ...live, mergeable: null }] },
    { refSha: other },
    { parents: [head, base] },
    { parents: [base, head, other] },
  ]) {
    assert.deepEqual(await evaluate(options), []);
  }
});

test('the PR identity is rechecked after listing runs', async () => {
  assert.deepEqual(await evaluate({
    pulls: [live, { ...live, base: { ...live.base, sha: other } }],
  }), []);
});

test('typed refresh does not cancel older runs for an unlabeled stacked PR', async () => {
  assert.deepEqual(await evaluate({ pulls: [{ ...live, labels: [] }] }), []);
});

test('typed refresh stops cancelling when priority is removed during a recheck', async () => {
  assert.deepEqual(await evaluate({ pulls: [live, { ...live, labels: [] }] }), []);
});

test('labels do not own cancellation', () => {
  const condition = step.split('\n').find((line) => line.trimStart().startsWith('if:'));
  assert.match(condition, /github\.event\.action != 'labeled'/);
});
