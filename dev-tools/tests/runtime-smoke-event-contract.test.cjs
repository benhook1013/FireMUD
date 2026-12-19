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
const needs = { changes: { result: 'success' }, 'image-meta': { result: 'success', outputs: { smoke_owner: '' } } };
const steps = { smoke_follower: { outcome: 'skipped' } };
const event = (action, base, label, sameRepo = true, retarget = null) => ({
  event_name: 'pull_request', sha: 'merge', run_attempt: '1', repository: repo,
  event: { action, label: { name: label }, changes: { base: { ref: retarget } },
    pull_request: { number: 9, base: { ref: base, sha: 'base', repo: { full_name: repo } },
      head: { sha: 'head', repo: { full_name: sameRepo ? repo : 'example/fork' } } } },
});

test('only same-repository stacked priority labeling opens runtime build mode', () => {
  for (const [input, builds, requiredName] of [
    [event('labeled', 'stack', 'preview:priority'), true, false],
    [event('labeled', 'stack', 'other'), false, false],
    [event('labeled', 'stack', 'preview:priority', false), false, false],
    [event('labeled', 'main', 'preview:priority'), false, false],
    [event('labeled', 'develop', 'preview:priority'), false, false],
    [event('edited', 'main'), false, true],
    [event('edited', 'main', undefined, true, { from: 'stack', to: 'main' }), true, true],
    [event('synchronize', 'develop'), true, true],
  ]) {
    assert.equal(evaluate(changesCondition, input), builds);
    assert.match(evaluate(runName, input), new RegExp('mode-' + (builds ? 'required' : 'metadata') + '$'));
    assert.equal(evaluate(gateName, input, needs) === 'Smoke Gate', requiredName);
    const executionNeeds = { ...needs, changes: { result: builds ? 'success' : 'skipped' } };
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
