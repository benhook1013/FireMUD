const assert = require('node:assert/strict');
const { spawnSync } = require('node:child_process');
const { readFileSync } = require('node:fs');
const path = require('node:path');
const { test } = require('node:test');

const read = (file) => readFileSync(path.join(__dirname, '../..', file), 'utf8');
const workflow = read('.github/workflows/runtime-images.yml');
const assessor = read('.github/actions/preserve-required-gate/assess-required-gate.sh');
const changes = workflow.split('\n  changes:\n')[1].split('\n  image-meta:\n')[0];
const gate = workflow.split('\n  smoke-gate:\n')[1];
const body = (line) => line.slice(line.indexOf('$' + '{{') + 3, line.lastIndexOf('}}')).trim();
const changesCondition = body(changes.split('\n').find((line) => /^    if:/.test(line)));
const gateName = body(gate.split('\n').find((line) => /^    name:/.test(line)));
const runName = body(workflow.split('\n').find((line) => /^run-name:/.test(line)));
const classify = body(gate.split('id: smoke_gate_context\n')[1].split('\n')[0]);
const evaluate = (expr, github, needs = {}, steps = {}) =>
  Function('github', 'needs', 'steps', 'format', 'return (' + expr.replaceAll('needs.image-meta', "needs['image-meta']") + ')')(
    github, needs, steps, (s, ...args) => s.replace(/\{(\d+)\}/g, (_, i) => args[i]));
const repo = 'example/game';
const needs = { changes: { result: 'success', outputs: { run_smoke_full: 'true' } }, 'image-meta': { result: 'success', outputs: { smoke_owner: '' } } };
const steps = { smoke_follower: { outcome: 'skipped' } };
const event = (action, base, label, sameRepo = true, retarget = null) => ({
  event_name: 'pull_request', sha: 'merge', run_attempt: '1', repository: repo,
  event: { action, label: { name: label }, changes: { base: { ref: retarget } },
    pull_request: { number: 9, base: { ref: base, sha: 'base', repo: { full_name: repo } },
      head: { sha: 'head', repo: { full_name: sameRepo ? repo : 'example/fork' } } } },
});

test('every runtime image path list covers the helper sourced by the local image build', () => {
  const helper = 'dev-tools/validation/source-images.sh';
  assert.ok(read('dev-tools/build-local-smoke-images.sh').includes(helper));
  const lists = [...workflow.matchAll(/const (?:fullRelevantFiles|runtimeFiles) = new Set\(\[([\s\S]*?)\]\);/g)];
  assert.equal(lists.length, 3);
  for (const [, files] of lists) assert.ok(files.includes(JSON.stringify(helper)));
});

test('only stacked priority and develop run-smoke labels open runtime build mode', () => {
  for (const [input, builds, requiredName] of [
    [event('labeled', 'stack', 'preview:priority'), true, false],
    [event('labeled', 'stack', 'other'), false, false],
    [event('labeled', 'stack', 'preview:priority', false), false, false],
    [event('labeled', 'main', 'preview:priority'), false, false],
    [event('labeled', 'develop', 'preview:priority'), false, false],
    [event('labeled', 'develop', 'run-smoke'), true, true],
    [event('labeled', 'develop', 'run-smoke', false), false, false],
    [event('labeled', 'main', 'run-smoke'), false, false],
    [event('labeled', 'stack', 'run-smoke'), false, false],
    [event('edited', 'main'), false, true],
    [event('edited', 'develop'), false, false],
    [event('edited', 'develop', undefined, true, { from: 'stack', to: 'develop' }), true, true],
    [event('edited', 'main', undefined, true, { from: 'stack', to: 'main' }), true, true],
    [event('synchronize', 'develop'), true, true],
  ]) {
    assert.equal(evaluate(changesCondition, input), builds);
    assert.match(evaluate(runName, input), new RegExp('mode-' + (builds ? 'required' : 'metadata') + '$'));
    const executionNeeds = { ...needs, changes: { result: builds ? 'success' : 'skipped',
      outputs: { run_smoke_full: builds ? 'true' : '' } } };
    assert.equal(evaluate(gateName, input, executionNeeds) === 'Smoke Gate', requiredName);
    assert.equal(evaluate(classify, input, executionNeeds, steps),
      builds || (input.event.action === 'edited' && requiredName));
  }
});

test('priority label starts full exact-merge scope for an otherwise unchanged stacked PR', async () => {
  const script = changes.split('id: compute\n')[1].split('          script: |\n')[1]
    .split(/\n(?=      - |  [a-z])/)[0];
  const fn = new (Object.getPrototypeOf(async function () {}).constructor)('context', 'core', 'github', script);
  const run = async (action, labels) => {
    const context = { eventName: 'pull_request', payload: {
      action, pull_request: { base: { ref: 'stack' }, labels: labels.map(name => ({ name })) },
    } };
    const outputs = {};
    await fn(context, { setOutput: (name, value) => { outputs[name] = value; } }, {});
    return outputs;
  };
  assert.deepEqual(await run('labeled', ['preview:priority']), { run_smoke_full: 'true' });
  assert.deepEqual(await run('synchronize', []), { run_smoke_full: 'false' });
});

test('a develop PR holds Smoke until its event carries run-smoke', async () => {
  const script = changes.split('id: compute\n')[1].split('          script: |\n')[1]
    .split(/\n(?=      - |  [a-z])/)[0];
  const fn = new (Object.getPrototypeOf(async function () {}).constructor)('context', 'core', 'github', script);
  const run = async (base, action, labels, filename = 'services/world/Main.java') => {
    const outputs = {};
    const context = { eventName: 'pull_request', sha: 'merge', repo: {}, payload: { action, pull_request: {
      base: { ref: base, sha: 'base' }, head: { sha: 'head' }, labels: labels.map(name => ({ name })) } } };
    const github = { request: async (route) => ({ data: route.includes('/compare/')
      ? { files: filename ? [{ filename }] : null, status: 'ahead',
        base_commit: { sha: 'base' }, merge_base_commit: { sha: 'base' } }
      : { parents: [{ sha: 'base' }, { sha: 'head' }] } }) };
    await fn(context, { setOutput: (name, value) => { outputs[name] = value; }, warning() {} }, github);
    return outputs.run_smoke_full;
  };
  assert.equal(await run('develop', 'synchronize', []), 'held');
  assert.equal(await run('develop', 'edited', []), 'held');
  assert.equal(await run('develop', 'synchronize', [], null), 'held');
  assert.equal(await run('develop', 'labeled', ['run-smoke']), 'true');
  assert.equal(await run('develop', 'synchronize', ['run-smoke']), 'true');
  assert.equal(await run('develop', 'synchronize', ['preview:priority']), 'true');
  assert.equal(await run('develop', 'synchronize', [], 'design/a.md'), 'false');
  assert.equal(await run('develop', 'labeled', ['run-smoke'], 'design/a.md'), 'false');
  assert.equal(await run('main', 'synchronize', []), 'true');

  // A held head has no Smoke Gate, so a required gate waits instead of passing.
  const heldNeeds = { ...needs, changes: { result: 'success', outputs: { run_smoke_full: 'held' } } };
  assert.equal(evaluate(gateName, event('synchronize', 'develop'), heldNeeds), 'Smoke waiting for review close');
});

test('only the newest run keeps the PR Smoke status', async () => {
  const run = async (step, statuses) => {
    const script = gate.split(`- name: ${step}\n`)[1].split('          script: |\n')[1].split(/\n\n? {2,6}\S/)[0];
    const fn = new (Object.getPrototypeOf(async function () {}).constructor)('context', 'github', 'process', script);
    const posted = [];
    await fn({ runId: 20, serverUrl: 'https://host', repo: { owner: 'o', repo: 'r' },
      payload: { pull_request: { head: { sha: 'head' } } } },
      { rest: { repos: { listCommitStatusesForRef: async () => ({ data: statuses }),
        createCommitStatus: async (status) => posted.push(status.state) } } }, { env: { SMOKE_STATE: 'success' } });
    return posted;
  };
  const status = (runId, context = 'PR Smoke') => ({ context, target_url: `https://host/o/r/actions/runs/${runId}` });
  for (const [step, state] of [['Report Smoke waiting for review close', 'pending'], ['Report PR Smoke result', 'success']]) {
    // The label's own run finished first, or a retarget started a newer held run.
    assert.deepEqual(await run(step, [status(30)]), []);
    // An older run may have tested another base of the same head.
    assert.deepEqual(await run(step, [status(10), status(30, 'Other')]), [state]);
  }
});

test('a develop refresh is held without preview:priority', () => {
  const step = workflow.split("      - name: Hold a develop PR's refresh\n")[1].split('\n\n')[0];
  const script = step.split('        run: |\n')[1];
  const run = (priority) => {
    const result = spawnSync('bash', ['-c',
      `set -e; gh() { [[ "$2" == */pulls/7 ]] && echo ${priority}; }; GITHUB_OUTPUT=$(mktemp)\n${script}\ncat "$GITHUB_OUTPUT" >&2; rm "$GITHUB_OUTPUT"`],
    { encoding: 'utf8', env: { ...process.env, GITHUB_REPOSITORY: 'o/r', PR_NUMBER: '7' } });
    assert.equal(result.status, 0, result.stderr);
    return result.stderr.trim();
  };
  assert.equal(run('false'), 'held=true');
  assert.equal(run('true'), '');
  assert.match(workflow, /skip_build: \$\{\{ \(steps\.refresh_hold\.outputs\.held == 'true' \|\|/);
});

test('stacked preview reconciliation requires a selected merge image refresh', async () => {
  const marker = '            for (const {tuple, pullRequest} of refreshTargets) {';
  const start = workflow.indexOf(marker);
  const end = workflow.indexOf('            if (dispatchFailures.length)', start);
  assert.ok(start >= 0 && end > start);
  const run = new (Object.getPrototypeOf(async function () {}).constructor)(
    'refreshTargets', 'hasRuntimeChange', 'isPreviewEligible', 'dispatch', 'core',
    workflow.slice(start, end),
  );
  for (const [baseRef, labeled, runtimeChanged, expected] of [
    ['stack/parent', true, false, []],
    ['stack/parent', true, true, ['pr-runtime-base-refresh', 'preview-deploy']],
    ['stack/parent', false, true, []],
    ['develop', false, false, ['preview-deploy']],
  ]) {
    const requests = [];
    const pullRequest = { labels: labeled ? [{ name: 'preview:priority' }] : [] };
    const tuple = { prNumber: 9, baseRef, baseSha: 'base', headSha: 'head', mergeSha: 'merge' };
    await run([{ tuple, pullRequest }], async () => runtimeChanged,
      () => baseRef === 'develop' || labeled, async type => requests.push(type), { info() {} });
    assert.deepEqual(requests, expected);
  }
});

test('Smoke preservation accepts exact current or historical full evidence, not a stacked no-op', () => {
  const filter = assessor.match(/--arg target "Record protected Smoke target \$\{BASE_REF\}" '([\s\S]*?)'\s*<<<"\$\{job_json\}"/)[1];
  const completed = (name, conclusion = 'success') => ({ name, status: 'completed', conclusion });
  const main = completed('Record protected Smoke target main');
  const develop = completed('Record protected Smoke target develop');
  const oldFull = completed("Require this run's runtime smoke");
  const oldNoOp = completed('Record skipped runtime smoke');
  for (const [jobSteps, expected] of [
    [[main, oldFull], 0], [[main, oldNoOp], 0], [[oldFull], 0],
    [[oldNoOp], 1], [[develop, oldFull], 1], [[main, main], 1],
    [[completed(main.name, 'skipped')], 1], [[completed(oldFull.name, 'skipped')], 1],
  ]) {
    const result = spawnSync('jq', ['-e', '--arg', 'target', main.name, filter],
      { input: JSON.stringify({ steps: jobSteps }), encoding: 'utf8' });
    assert.ifError(result.error);
    assert.equal(result.status, expected, result.stderr || JSON.stringify(jobSteps));
  }
});

test('publisher and both resolver paths supply the verified current base to Smoke reassessment', () => {
  const publisher = read('.github/actions/publish-required-gate-status/publish-required-gate-status.sh');
  const resolver = read('.github/actions/preserve-required-gate/resolve-deferred-gate.sh');
  for (const [source, sites] of [[publisher, 1], [resolver, 2]]) {
    assert.match(source, /\.base\.ref == \$base_(?:ref|branch)/);
    const calls = source.replace(/\\\r?\n[ \t]*/g, ' ').split(/\r?\n/)
      .filter(line => /^\s*if\s/.test(line) && line.includes('assess-required-gate.sh"; then'));
    assert.equal(calls.length, sites);
    for (const call of calls) {
      assert.ok(call.includes('BASE_REF="$' + '{base_branch}"'), call);
    }
  }
});
