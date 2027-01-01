const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const test = require('node:test');

// The refresh skip step: reuse only a proven earlier Smoke failure on the exact merge.
const workflow = fs.readFileSync(path.join(__dirname, '../../.github/workflows/runtime-images.yml'), 'utf8');
const step = workflow.split('      - name: Skip a refresh whose exact merge already failed Smoke\n')[1]
  .split('      # One rule: build only when no pr-merge tag exists.')[0];
const script = step.split('          script: |\n')[1];
const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;
const runStep = new AsyncFunction('context', 'github', 'core', 'process', script);

const head = 'a'.repeat(40);
const base = 'b'.repeat(40);
const merge = 'c'.repeat(40);
const title = `Build Runtime Images pr-17 base-${base} head-${head} merge-${merge} mode-required`;
const required = 'PR Full-Stack Smoke (runtime-required=true)';
// GitHub keeps this unevaluated name when the Smoke job is skipped.
const unevaluated = 'PR Full-Stack Smoke (runtime-required=${{ needs.image-meta.outputs.runtime_smoke_required }})';

const run = (id, conclusion) => ({
  id, run_attempt: 1, conclusion, status: 'completed', display_title: title,
  path: '.github/workflows/runtime-images.yml', repository: { full_name: 'example/game' },
});
const smoke = (id, conclusion, at, step = conclusion) => ({
  id: id * 10, run_id: id, name: required, status: 'completed', conclusion,
  steps: [{ name: 'Run credential-free full-stack smoke', status: 'completed', conclusion: step, completed_at: at }],
});
const failedSmoke = (id, at) => [smoke(id, 'failure', at)];
const passedSmoke = (id, at) => [smoke(id, 'success', at)];
const skippedSmoke = (id) => [{ id: id * 10, run_id: id, name: unevaluated, status: 'completed', conclusion: 'skipped', steps: [] }];

async function evaluate(runs, jobs) {
  const outputs = {};
  const info = [];
  const github = {
    rest: {
      actions: {
        listWorkflowRuns: async ({ event }) => ({ data: { workflow_runs: event === 'repository_dispatch' ? runs : [] } }),
        listJobsForWorkflowRunAttempt: async ({ run_id }) => {
          const list = jobs[run_id];
          return { data: { total_count: list.length, jobs: list } };
        },
      },
    },
  };
  const core = {
    setOutput: (key, value) => { outputs[key] = value; },
    notice: () => {},
    info: (line) => info.push(line),
    warning: (line) => { throw new Error(line); },
  };
  const env = { PR_NUMBER: '17', BASE_SHA: base, HEAD_SHA: head, MERGE_SHA: merge };
  await runStep({ repo: { owner: 'example', repo: 'game' }, runId: 99 }, github, core, { env });
  return { failedRun: outputs.failed_run, info };
}

test('two Smoke jobs cannot supply the one required verdict', async () => {
  const at = '2026-12-23T01:19:00Z';
  const got = await evaluate([run(1, 'failure')], { 1: [...failedSmoke(1, at), ...passedSmoke(1, at)] });
  assert.equal(got.failedRun, undefined);
  assert.match(got.info.join('\n'), /run 1 has 2 Smoke jobs/);
});

test('an earlier skipped Smoke does not hide a failed one on the same merge', async () => {
  const got = await evaluate([run(1, 'failure'), run(2, 'success')], { 1: failedSmoke(1, '2026-12-23T01:19:00Z'), 2: skippedSmoke(2) });
  assert.equal(got.failedRun, '1');
});

test('only skipped Smoke runs give no verdict', async () => {
  const got = await evaluate([run(2, 'success')], { 2: skippedSmoke(2) });
  assert.equal(got.failedRun, undefined);
});

test('a later pass wins over an earlier failure', async () => {
  const got = await evaluate([run(1, 'failure'), run(3, 'success')], {
    1: failedSmoke(1, '2026-12-23T01:19:00Z'), 3: passedSmoke(3, '2026-12-23T01:30:00Z'),
  });
  assert.equal(got.failedRun, undefined);
});

test('a job that failed outside its Smoke step is not a verdict', async () => {
  const at = '2026-12-23T01:30:00Z';
  for (const step of ['success', 'skipped']) {
    const got = await evaluate([run(1, 'failure'), run(5, 'failure')], {
      1: failedSmoke(1, '2026-12-23T01:19:00Z'), 5: [smoke(5, 'failure', at, step)],
    });
    assert.equal(got.failedRun, undefined);
    assert.match(got.info.join('\n'), /Not reusing an earlier Smoke verdict \(run 5 /);
  }
});

test('a Smoke that ran under another name gives up and says why', async () => {
  const other = [{ ...smoke(4, 'success', '2026-12-23T01:30:00Z'), name: 'PR Full-Stack Smoke (runtime-required=false)' }];
  const got = await evaluate([run(1, 'failure'), run(4, 'success')], { 1: failedSmoke(1, '2026-12-23T01:19:00Z'), 4: other });
  assert.equal(got.failedRun, undefined);
  assert.match(got.info.join('\n'), /Not reusing an earlier Smoke verdict \(run 4 ran PR Full-Stack Smoke \(runtime-required=false\)\)/);
});
