const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');

const workflowPath = path.join(__dirname, '../../.github/workflows/cancel-superseded-pr-runs.yml');
const workflow = fs.readFileSync(workflowPath, 'utf8');
const step = workflow.split('      - name: Cancel superseded gate runs for this PR\n')[1];
const script = step.split('          script: |\n')[1];
const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;
const runStep = new AsyncFunction('context', 'github', 'core', script);

const head = 'a'.repeat(40);
const older = 'b'.repeat(40);
const newer = 'd'.repeat(40);
const base = 'c'.repeat(40);
const otherBase = 'e'.repeat(40);
const repo = { owner: 'example', repo: 'game' };
const repository = { id: 101 };
const prEvent = { number: 17, base: { repo: repository }, head: { sha: head, ref: 'feature/x', repo: repository } };
const live = { state: 'open', head: { sha: head } };
const titles = {
  'ci.yml': 'CI — Validation',
  'security.yml': 'Security Gate',
  'codeql.yml': 'CodeQL Analysis',
  'license-scan.yml': 'License Gate',
};

function makeRun(id, workflow, sha, { pr = 17, runBase = base, title } = {}) {
  return {
    id, head_sha: sha, workflow,
    repository, head_repository: repository,
    pull_requests: [{ number: pr, base: { repo: repository }, head: { repo: repository } }],
    display_title: title ?? `${titles[workflow]} pr-${pr} base-${runBase} head-${sha}`,
  };
}

const defaultRuns = [
  makeRun(11, 'ci.yml', older),
  makeRun(12, 'security.yml', older),
  makeRun(13, 'codeql.yml', older),
  makeRun(14, 'license-scan.yml', older),
  // The live head against an older base: the exact-tuple case that must survive.
  makeRun(15, 'ci.yml', head, { runBase: otherBase }),
  // Another PR on the same branch name, a newer run, and a foreign title.
  makeRun(16, 'ci.yml', older, { pr: 18 }),
  makeRun(21, 'ci.yml', newer),
  makeRun(17, 'ci.yml', older, { title: `CI — Validation develop` }),
];

async function evaluate({ pulls = [live], runs = defaultRuns, payload } = {}) {
  const cancellations = [];
  let prReads = 0;
  const listWorkflowRuns = Symbol('listWorkflowRuns');
  const github = {
    rest: {
      pulls: { get: async () => ({ data: pulls[Math.min(prReads++, pulls.length - 1)] }) },
      actions: {
        listWorkflowRuns,
        cancelWorkflowRun: async ({ run_id }) => cancellations.push(run_id),
      },
    },
    paginate: async (method, { workflow_id, event, branch, status }) => {
      assert.equal(method, listWorkflowRuns);
      assert.equal(event, 'pull_request');
      assert.equal(branch, 'feature/x');
      if (status !== 'in_progress') return [];
      return runs.filter((run) => run.workflow === workflow_id);
    },
  };
  await runStep({
    repo, runId: 20, eventName: 'pull_request',
    payload: payload ?? { repository, pull_request: prEvent },
  }, github, { info() {}, warning() {} });
  return cancellations;
}

test('the live head cancels only older runs of earlier heads across the four gates', async () => {
  assert.deepEqual(await evaluate(), [11, 12, 13, 14]);
});

test('a stale event cancels nothing, so it can never cancel the current comparison', async () => {
  assert.deepEqual(await evaluate({ pulls: [{ ...live, head: { sha: newer } }] }), []);
  assert.deepEqual(await evaluate({ pulls: [{ ...live, state: 'closed' }] }), []);
});

test('the live head is rechecked before each cancellation', async () => {
  assert.deepEqual(await evaluate({ pulls: [live, live, { ...live, head: { sha: newer } }] }), [11]);
});

test('malformed events cancel nothing', async () => {
  for (const pullRequest of [
    { number: 0, head: { sha: head, ref: 'feature/x' } },
    { number: 17, head: { sha: 'short', ref: 'feature/x' } },
    { number: 17, head: { sha: head, ref: '' } },
  ]) {
    assert.deepEqual(await evaluate({ payload: { repository, pull_request: { ...prEvent, ...pullRequest, head: { ...prEvent.head, ...pullRequest.head } } } }), []);
  }
});

test('requires an unambiguous native repository and PR association', async () => {
  const run = makeRun(11, 'ci.yml', older);
  const [association] = run.pull_requests;
  const otherRepository = { id: 202 };
  for (const missingOrNonmatching of [
    { repository: undefined },
    { head_repository: otherRepository },
    { pull_requests: undefined },
    { pull_requests: [] },
    { pull_requests: [association, association] },
    { pull_requests: [{ ...association, number: 18 }] },
    { pull_requests: [{ ...association, base: { repo: otherRepository } }] },
    { pull_requests: [{ ...association, head: { repo: otherRepository } }] },
    { pull_requests: [null] },
  ]) {
    assert.deepEqual(await evaluate({ runs: [{ ...run, ...missingOrNonmatching }] }), []);
  }
  assert.deepEqual(await evaluate({ runs: [run] }), [11]);
  assert.deepEqual(await evaluate({ runs: [run], payload: { pull_request: prEvent } }), []);
});

test('the workflow is limited to same-repository PR pushes with narrow permissions', () => {
  const header = workflow.split('\njobs:\n')[0];
  assert.match(header, /\non:\n  pull_request:\n    types: \[opened, synchronize, reopened\]\n\n/);
  assert.match(header, /\npermissions: \{\}\n/);
  assert.match(workflow, /    permissions:\n      actions: write # [^\n]*\n      pull-requests: read # [^\n]*\n    steps:/);
  assert.match(workflow, /    if: \$\{\{ github\.event\.pull_request\.head\.repo\.full_name == github\.repository \}\}\n/);
  assert.match(step, /^        continue-on-error: true/);
  assert.ok(!workflow.includes('actions/checkout@'));
});

test('every required gate workflow keeps its run title and exact-tuple concurrency group', () => {
  for (const [file, name] of Object.entries(titles)) {
    const gate = fs.readFileSync(path.join(__dirname, '../../.github/workflows', file), 'utf8');
    assert.ok(gate.includes(`run-name: ${name} \${{ github.event_name == 'pull_request' && format('pr-{0} base-{1} head-{2}'`), file);
    assert.ok(gate.includes("format('pr-{0}-base-{1}-head-{2}'"), file);
  }
});
