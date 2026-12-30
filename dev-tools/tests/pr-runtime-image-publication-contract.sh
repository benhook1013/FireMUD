#!/usr/bin/env bash
# shellcheck disable=SC2016 # Literal GitHub and shell expressions are contract fixtures.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
WORKFLOW="$ROOT_DIR/.github/workflows/publish-pr-runtime-images.yml"
RUNTIME_WORKFLOW="$ROOT_DIR/.github/workflows/runtime-images.yml"

require_contains() {
  local expected="$1"
  grep -Fq -- "$expected" "$WORKFLOW" || {
    echo "publisher workflow must contain: $expected" >&2
    exit 1
  }
}

require_contains 'run-name: Publish PR Runtime Images ${{ github.event.workflow_run.display_title ||'
require_contains 'pr-merge-'
require_contains 'pr-runtime-provenance.json'
require_contains 'source run title does not contain exact PR/base/head/merge/mode metadata'
require_contains 'source workflow API path is not the trusted runtime-images workflow'
require_contains 'source workflow API event differs from the event'
require_contains 'typed refresh source run is not on the repository default branch'
require_contains 'current pull request merge SHA differs from source metadata'
require_contains 'current base branch ref SHA differs from the verified merge base parent'
require_contains 'merge commit must have two ordered parents with the exact source head second'
require_contains 'runtime service manifest is not the exact allowed service list'
require_contains 'runtime provenance JSON schema contains missing or extra keys'
require_contains 'registry remains untouched'
require_contains 'docker manifest inspect "$image"'
require_contains '--head'
require_contains '--connect-timeout 10 --max-time 30'
if grep -Fq -- '--request HEAD' "$WORKFLOW"; then
  echo "publisher manifest probe must use curl --head" >&2
  exit 1
fi
require_contains 'refusing to infer absence'
require_contains 'https://ghcr.io/token'
require_contains 'Authorization: Bearer'
require_contains 'GHCR_TOKEN'
require_contains 'source_image_ids=()'
require_contains 'docker pull "$image"'
require_contains 'does not match the validated source artifact'
require_contains 'uses: ./.github/actions/setup-gh'
require_contains 'group: publish-pr-merge-images-${{ needs.source.outputs.merge_sha }}'
require_contains 'merge_sha: ${{ steps.resolve.outputs.merge_sha }}'
require_contains 'queue: max'
require_contains 'cancel-in-progress: false'
if grep -Fq -- 'pr-runtime-images-${{ github.event.workflow_run.head_sha }}' "$WORKFLOW"; then
  echo "publisher must not fall back to a PR head-SHA artifact name" >&2
  exit 1
fi
if grep -Fq -- 'IMAGE_TAG: ${{ github.event.workflow_run.head_sha }}' "$WORKFLOW"; then
  echo "publisher must not derive its image tag from the PR head SHA" >&2
  exit 1
fi

RUNTIME_REGISTRY="$ROOT_DIR/dev-tools/hosted/shared/protected-runtime-image-registry.sh"
runtime_require_contains() {
  local expected="$1"
  grep -Fq -- "$expected" "$RUNTIME_WORKFLOW" "$RUNTIME_REGISTRY" || {
    echo "runtime publisher workflow must contain: $expected" >&2
    exit 1
  }
}

runtime_require_contains 'registry_manifest_state()'
runtime_require_contains '--head'
runtime_require_contains '--connect-timeout 10 --max-time 30'
if grep -Fq -- '--request HEAD' "$RUNTIME_WORKFLOW" "$RUNTIME_REGISTRY"; then
  echo "runtime manifest probe must use curl --head" >&2
  exit 1
fi
runtime_require_contains 'refusing to infer absence'
runtime_require_contains 'GHCR_TOKEN'
runtime_require_contains 'registry_tokens=()'
runtime_require_contains 'existing_digest="$(registry_digest "$target")"'
runtime_require_contains 'Refusing to overwrite fixed runtime tag'

fixture_dir="$(mktemp -d)"
trap 'rm -rf -- "$fixture_dir"' EXIT
validation_script="$fixture_dir/publisher-validation.py"
publisher_script="$fixture_dir/publisher.sh"
runtime_script="$fixture_dir/runtime.sh"
resolver_script="$fixture_dir/resolver.js"
dispatch_script="$fixture_dir/dispatch.js"
smoke_scope_script="$fixture_dir/runtime-smoke-scope.js"
refresh_selector_script="$fixture_dir/runtime-refresh-selector.js"

python3 - "$WORKFLOW" "$RUNTIME_WORKFLOW" "$validation_script" "$publisher_script" "$runtime_script" "$resolver_script" "$dispatch_script" "$smoke_scope_script" "$refresh_selector_script" <<'PY'
import re
import sys
from pathlib import Path

import yaml

workflow_path = Path(sys.argv[1])
runtime_workflow_path = Path(sys.argv[2])
validation_path = Path(sys.argv[3])
publisher_path = Path(sys.argv[4])
runtime_path = Path(sys.argv[5])
workflow = workflow_path.read_text(encoding="utf-8")
download = workflow.index("- name: Download successful PR image artifacts")
validate = workflow.index("- name: Validate exact PR source and artifact before registry login")
login = workflow.index("- name: Login to GHCR")
publish = workflow.index("- name: Publish fixed PR image tags")
if not download < validate < login < publish:
    raise SystemExit("source/artifact validation must precede registry login and publication")
if "github.event.workflow_run.head_repository.full_name == github.repository" not in workflow:
    raise SystemExit("publisher must reject fork-owned source runs")
validation_section = workflow[validate:login]
match = re.search(r"(?ms)^          python3 - <<'PY'\n(?P<script>.*?)^          PY$", validation_section)
if match is None:
    raise SystemExit("publisher validation script was not found")
script = match.group("script")
validation_path.write_text(
    "\n".join(line[10:] if line.startswith("          ") else line for line in script.splitlines()) + "\n",
    encoding="utf-8",
)
publish_start = workflow.index("      - name: Publish fixed PR image tags")
publish_run = workflow.index("        run: |\n", publish_start) + len("        run: |\n")
publish_end = len(workflow)
publish_script = workflow[publish_run:publish_end]
publisher_path.write_text(
    "\n".join(line[10:] if line.startswith("          ") else line for line in publish_script.splitlines()) + "\n",
    encoding="utf-8",
)
def javascript_step(text, name):
    section = text.split("      - name: " + name + "\n", 1)[1]
    section = section.split("          script: |\n", 1)[1]
    lines = []
    for line in section.splitlines():
        if line and not line.startswith("            "):
            break
        lines.append(line[12:] if line.startswith("            ") else line)
    return "\n".join(lines)

Path(sys.argv[6]).write_text(javascript_step(workflow, "Resolve successful exact source run"))
runtime_workflow = runtime_workflow_path.read_text(encoding="utf-8")
Path(sys.argv[7]).write_text(javascript_step(runtime_workflow, "Dispatch exact runtime publication source"))
runtime_definition = yaml.load(runtime_workflow, Loader=yaml.BaseLoader)
image_meta = runtime_definition["jobs"]["image-meta"]
smoke_scope = next(step for step in image_meta["steps"] if step.get("name") == "Detect PR smoke scopes")
Path(sys.argv[8]).write_text(smoke_scope["with"]["script"], encoding="utf-8")
refresh_job = runtime_definition["jobs"]["dispatch-pr-base-refreshes"]
refresh_script = next(step["with"]["script"] for step in refresh_job["steps"] if "with" in step and "script" in step["with"])
selector_start = refresh_script.index("const runtimePrefixes = [")
selector_end = refresh_script.index("const dependencyBotAuthors = new Set([", selector_start)
Path(sys.argv[9]).write_text(refresh_script[selector_start:selector_end], encoding="utf-8")
handoff = runtime_workflow.split("  dispatch-pr-runtime-publication:\n", 1)[1].split("  pin-protected-runtime-digests:\n", 1)[0]
for required in ["needs: [image-meta, pr-local-smoke, pr-controller-smoke]", "github.event_name == 'repository_dispatch'", "github.event.action == 'pr-runtime-base-refresh'", "github.ref == format('refs/heads/{0}', github.event.repository.default_branch)", "needs.image-meta.result == 'success'", "needs.pr-local-smoke.result == 'success'", "needs.pr-controller-smoke.result == 'success'", "needs.image-meta.outputs.controller_smoke_required == 'false'", "needs.pr-controller-smoke.result == 'skipped'", "contents: write"]:
    if required not in handoff:
        raise SystemExit("trusted handoff prerequisite missing: " + required)
if any(forbidden in handoff for forbidden in ["actions/checkout", "packages: write", "actions: write", "secrets:"]):
    raise SystemExit("trusted handoff must not consume source or other write credentials")
resolver = workflow.split("  source:\n", 1)[1].split("  publish:\n", 1)[0]
if "actions: read" not in resolver or any(value in resolver for value in ["actions/checkout", "contents: write", "packages: write"]):
    raise SystemExit("source resolver must be no-checkout and read-only")
if "workflow_dispatch:" in workflow or "types: [pr-runtime-image-publication]" not in workflow:
    raise SystemExit("publisher handoff must retain default-branch repository dispatch")
for job in ["pr-smoke-images", "pr-local-smoke", "pr-controller-smoke"]:
    section = re.split(r"\n  [a-z][a-z-]*:", runtime_workflow.split("  " + job + ":\n", 1)[1], maxsplit=1)[0]
    if "contents: read" not in section or "contents: write" in section or "packages: write" in section:
        raise SystemExit("PR source jobs must remain read-only")
runtime_script, = (step["run"] for step in runtime_definition["jobs"]["publish-runtime-images"]["steps"]
                   if step["name"] == "Promote smoke-tested service digests")
runtime_path.write_text(runtime_script, encoding="utf-8")
# Requalifying a superseded commit republishes its service images only.
for job in ["build-backup-verifier", "publish-backup-verifier", "build-hosted-identity-controller", "publish-hosted-identity-controller"]:
    if "&& needs.image-meta.outputs.head_current == 'true' &&" not in runtime_definition["jobs"][job]["if"]:
        raise SystemExit(job + " must not run for a superseded commit")
PY

node - "$resolver_script" "$dispatch_script" "$RUNTIME_WORKFLOW" "$WORKFLOW" "$fixture_dir/download-inputs.json" "$smoke_scope_script" "$refresh_selector_script" <<'JS'
const fs = require("fs");
const assert = require("assert/strict");
const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;
const resolver = new AsyncFunction("github", "context", "core", "Date", "setTimeout", fs.readFileSync(process.argv[2], "utf8"));
const dispatch = new AsyncFunction("github", "context", fs.readFileSync(process.argv[3], "utf8"));
const smokeScope = new AsyncFunction("github", "context", "core", fs.readFileSync(process.argv[7], "utf8"));
const refreshSelector = new AsyncFunction("github", "context", "core", `${fs.readFileSync(process.argv[8], "utf8")}\nreturn hasRuntimeChange;`);
const sha = character => character.repeat(40);
const title = `Build Runtime Images pr-42 base-${sha("b")} head-${sha("a")} merge-${sha("c")} mode-required`;
const repository = { full_name: "benhook1013/FireMUD", default_branch: "develop" };
const source = { id: 4242, workflow_id: 777, path: ".github/workflows/runtime-images.yml", name: title, display_title: title, event: "repository_dispatch", repository, head_repository: repository, head_branch: "develop", head_sha: sha("b"), status: "completed", conclusion: "success" };
const baseContext = { eventName: "repository_dispatch", ref: "refs/heads/develop", repo: {owner: "benhook1013", repo: "FireMUD"}, runId: 4242, payload: { repository, action: "pr-runtime-image-publication", client_payload: { source_run_id: "4242" } } };
const archive = {name: `pr-runtime-images-pr-merge-${sha("c")}`, expired: false};
async function resolve({ context = baseContext, runs = [source], workflow = { id: 777, name: "Build Runtime Images", path: source.path }, error = false, jobs, artifacts = [archive], artifactError = false, expectedArchiveName = archive.name } = {}) {
  let reads = 0, clock = 0;
  const output = {};
  const github = { paginate: async (method, request) => {
    assert.equal(request.run_id, 4242, "lookups must use the admitted source run");
    if (method === "jobs") return jobs ?? [];
    assert.equal(method, "artifacts");
    assert.equal(request.name, expectedArchiveName);
    if (artifactError) throw Error("artifact lookup unavailable");
    return artifacts;
  }, rest: { actions: {
    listWorkflowRunArtifacts: "artifacts",
    listJobsForWorkflowRun: "jobs",
    getWorkflow: async () => ({data: workflow}),
    getWorkflowRun: async request => { assert.equal(request.run_id, 4242); reads++; if (error) throw Error("API unavailable"); return {data: runs[Math.min(reads - 1, runs.length - 1)]}; },
  } } };
  await resolver(github, context, {notice: () => {}, setOutput: (key, value) => {output[key] = value;}}, {now: () => {clock += 60000; return clock;}}, fn => fn());
  if (jobs || artifacts[0] !== archive) return {reads, output};
  assert.equal(output.title, title);
  assert.equal(output.artifact_name, `pr-runtime-images-pr-merge-${sha("c")}`);
  assert.equal(output.merge_sha, sha("c"));
  assert.equal(JSON.parse(output.source).status, "completed");
  return {reads, output};
}
const runtimeWorkflow = fs.readFileSync(process.argv[4], "utf8");
const diagnosticPaths = [
  "dev-tools/validation/collect-gradle-compile-failure.py",
  "dev-tools/validation/compile-failure-facts.init.gradle",
];
async function smokeScopes(paths, earlier = "false") {
  const entries = paths.map(filename => ({filename}));
  const outputs = {};
  const base = "a".repeat(40);
  process.env.VERIFIED_BASE_SHA = base;
  process.env.EARLIER_TEST_MERGE = earlier;
  process.env.VERIFIED_MERGE_SHA = "c".repeat(40);
  let comparisons = 0;
  await smokeScope(
    {request: async (route, args) => {
      comparisons++;
      assert.ok(route.includes("/compare/{basehead}") && args.basehead === `${base}...${"c".repeat(40)}`, "scope must compare the verified base and merge");
      return {data: {base_commit: {sha: base}, merge_base_commit: {sha: base}, status: "ahead", files: entries}};
    }},
    {eventName: "pull_request", repo: {}, payload: {pull_request: {number: 42}}},
    {warning: () => {}, notice: () => {}, setOutput: (key, value) => {outputs[key] = value;}},
  );
  assert.equal(comparisons, earlier === "false" ? 1 : 0, "earlier merge must not classify the old parent comparison");
  return outputs;
}
async function smokeDecision(paths) {
  return (await smokeScopes(paths)).runtime_smoke_required;
}
const refreshEntries = [];
const runtimeSelector = refreshSelector(
  {rest: {pulls: {listFiles: "listFiles"}}, paginate: async () => refreshEntries},
  {repo: {}, payload: {}},
  {warning: () => {}},
);
async function refreshDecision(paths, baseRef = "develop") {
  refreshEntries.splice(0, refreshEntries.length, ...paths.map(filename => ({filename})));
  const hasRuntimeChange = await runtimeSelector;
  return hasRuntimeChange({number: 42, changed_files: refreshEntries.length, base: {ref: baseRef}});
}
const handoffCondition = runtimeWorkflow.split("  dispatch-pr-runtime-publication:\n")[1].match(/^    if: \$\{\{ (.*) \}\}$/m)[1]
  .replace(/needs\.([a-z-]+)/g, (_, key) => `needs[${JSON.stringify(key)}]`);
const admitted = new Function("github", "needs", "always", "cancelled", "format", `return ${handoffCondition};`);
const trigger = {event_name: "repository_dispatch", event: {action: "pr-runtime-base-refresh", repository}, ref: "refs/heads/develop"};
const success = {"image-meta": {result: "success", outputs: {controller_smoke_required: "false"}}, "pr-local-smoke": {result: "success"}, "pr-controller-smoke": {result: "skipped"}};
function admits(event = trigger, results = success, cancelled = false) {
  return admitted(event, results, () => true, () => cancelled, (pattern, value) => pattern.replace("{0}", value));
}
assert.equal(admits(), true);
assert.equal(admits(trigger, {...success, "image-meta": {result: "success", outputs: {controller_smoke_required: "true"}}, "pr-controller-smoke": {result: "success"}}), true);
for (const event of [{...trigger, event_name: "pull_request"}, {...trigger, ref: "refs/heads/feature"}, {...trigger, event: {...trigger.event, action: "other"}}]) assert.equal(admits(event), false);
for (const job of ["image-meta", "pr-local-smoke", "pr-controller-smoke"]) {
  for (const result of ["failure", "cancelled"]) assert.equal(admits(trigger, {...success, [job]: {...success[job], result}}), false);
}
assert.equal(admits(trigger, {...success, "image-meta": {result: "success", outputs: {controller_smoke_required: "true"}}}), false);
assert.equal(admits(trigger, {...success, "image-meta": {result: "success", outputs: {}}}), false);
assert.equal(admits(trigger, success, true), false);
(async () => {
  for (const path of diagnosticPaths) {
    assert.equal(await smokeDecision([path]), "false", `${path} must not require runtime smoke`);
    assert.equal(await refreshDecision([path]), false, `${path} must not select a runtime refresh`);
  }
  assert.equal(await smokeDecision(diagnosticPaths), "false", "diagnostics-only changes must not require runtime smoke");
  assert.equal(await refreshDecision(diagnosticPaths), false, "diagnostics-only changes must not select a runtime refresh");
  assert.deepEqual(await smokeScopes(["README.md"]), {
    runtime_smoke_required: "false", controller_smoke_required: "false",
  });
  // The earlier parent can already contain a runtime and controller change
  // absent from the event base. Tree equality is not proof of scope equality.
  assert.deepEqual(await smokeScopes(["README.md"], "true"), {
    runtime_smoke_required: "true", controller_smoke_required: "true",
  });
  assert.deepEqual(await smokeScopes(["README.md"], ""), {
    runtime_smoke_required: "true", controller_smoke_required: "true",
  });
  // Unpackaged Markdown on main/develop deploys base images; stacked PRs still refresh.
  assert.equal(await refreshDecision(["services/account-service/README.md"]), false);
  assert.equal(await refreshDecision(["services/account-service/README.md"], "feature/stack"), true);
  assert.equal(await refreshDecision(["services/account-service/src/main/resources/runtime.md"]), true);
  for (const path of ["services/game-session-service/Dockerfile", "dev-tools/build-local-smoke-images.sh"]) {
    assert.equal(await smokeDecision([path]), "true", `${path} must continue to require runtime smoke`);
    assert.equal(await refreshDecision([path]), true, `${path} must continue to select a runtime refresh`);
  }
  let dispatched;
  await dispatch({rest: {repos: {createDispatchEvent: async payload => {dispatched = payload;}}}}, baseContext);
  assert.deepEqual(dispatched, {...baseContext.repo, event_type: "pr-runtime-image-publication", client_payload: {source_run_id: "4242"}});
  const direct = await resolve();
  assert.deepEqual((await resolve({artifacts: []})).output, {}, "a run without the titled archive has nothing to publish");
  await assert.rejects(resolve({artifacts: [{...archive, expired: true}]}), /has expired/);
  await assert.rejects(resolve({artifacts: [], jobs: [{name: "PR Full-Stack Smoke (runtime-required=true)", steps: [
    {name: "Upload preview image artifact", status: "completed", conclusion: "success"}]}]}), /uploaded but is gone/);
  await assert.rejects(resolve({artifactError: true}), /artifact lookup unavailable/);
  const pending = {...source, status: "in_progress", conclusion: null};
  assert.equal((await resolve({runs: [pending, source]})).reads, 2);
  const callbackContext = {...baseContext, eventName: "workflow_run", payload: {repository, workflow_run: source}};
  const smoke = {name: "PR Full-Stack Smoke (runtime-required=true)", status: "completed", conclusion: "success"};
  for (const context of [baseContext, callbackContext]) {
    const single = await resolve({context, jobs: [smoke]});
    assert.equal(single.output.artifact_name, direct.output.artifact_name);
    const failed = {...source, conclusion: "failure"};
    const event = context === baseContext ? context : {...context, payload: {repository, workflow_run: failed}};
    await assert.rejects(resolve({context: event, runs: [failed], jobs: [{...smoke, conclusion: "failure"}]}),
      /source run did not succeed/);
  }
  const callback = await resolve({context: callbackContext});
  assert.equal(callback.output.title, direct.output.title);
  assert.equal(callback.output.artifact_name, direct.output.artifact_name);
  const metadataSource = {...source, display_title: title.replace(/ mode-required$/, " mode-metadata")};
  assert.deepEqual((await resolve({runs: [metadataSource], context: {...callbackContext, payload: {repository, workflow_run: metadataSource}}, jobs: []})).output, {},
    "a metadata-only callback publishes nothing");
  const prSource = {...source, event: "pull_request", head_sha: sha("a"), head_branch: "feature/ci"};
  const prCallback = {...callbackContext, payload: {repository, workflow_run: prSource}};
  assert.equal((await resolve({runs: [prSource]})).output.artifact_name, direct.output.artifact_name);
  assert.equal((await resolve({runs: [prSource], context: prCallback})).output.artifact_name, direct.output.artifact_name);
  // Native titles may encode an older event base; they still write the same merge tags.
  const olderTitle = title.replace(`base-${sha("b")}`, `base-${sha("d")}`);
  const older = {...prSource, name: olderTitle, display_title: olderTitle};
  const olderOutput = (await resolve({runs: [older], jobs: []})).output;
  assert.equal(olderOutput.title, olderTitle);
  assert.equal(olderOutput.merge_sha, direct.output.merge_sha);
  assert.equal(olderOutput.artifact_name, direct.output.artifact_name);
  // Different PR numbers must not split a lock over the same globally named tag set.
  const otherPrTitle = title.replace("pr-42 ", "pr-43 ");
  const otherPr = {...prSource, name: otherPrTitle, display_title: otherPrTitle};
  assert.equal((await resolve({runs: [otherPr], jobs: []})).output.merge_sha, direct.output.merge_sha);
  const otherMergeTitle = title.replace(`merge-${sha("c")}`, `merge-${sha("e")}`);
  const otherMerge = {...source, name: otherMergeTitle, display_title: otherMergeTitle};
  const otherArchive = {...archive, name: `pr-runtime-images-pr-merge-${sha("e")}`};
  const otherOutput = (await resolve({runs: [otherMerge], artifacts: [otherArchive], expectedArchiveName: otherArchive.name})).output;
  assert.equal(otherOutput.merge_sha, sha("e"));
  assert.notEqual(otherOutput.merge_sha, direct.output.merge_sha);
  const publisherWorkflow = fs.readFileSync(process.argv[5], "utf8");
  assert.ok(publisherWorkflow.includes("if: ${{ needs.source.outputs.source != '' }}"), "no source must skip privileged publication");
  const download = publisherWorkflow.split("      - name: Download successful PR image artifacts\n")[1]
    .split("      - name: Validate exact PR source and artifact before registry login\n")[0];
  const inputs = Object.fromEntries([...download.matchAll(/^          (name|path|run-id): (.+)$/gm)]
    .map(match => [match[1], match[2]]));
  assert.equal(inputs.name, "${{ needs.source.outputs.artifact_name }}");
  assert.equal(inputs.path, "/tmp/pr-runtime-artifacts/${{ needs.source.outputs.artifact_name }}");
  assert.equal(inputs["run-id"], "${{ fromJSON(needs.source.outputs.source).id }}");
  assert.ok(publisherWorkflow.includes("artifact_name: ${{ steps.resolve.outputs.artifact_name }}"));
  const publishJob = publisherWorkflow.split("  publish:\n")[1];
  assert.match(publishJob, /^    concurrency:\n      #[^\n]+\n      group: publish-pr-merge-images-\$\{\{ needs\.source\.outputs\.merge_sha \}\}\n      cancel-in-progress: false\n      queue: max$/m);
  const upload = runtimeWorkflow.split("      - name: Upload preview image artifact\n")[1]
    .split("      - name: Summarize secure PR runtime artifact\n")[0];
  assert.match(upload, /^        uses: actions\/upload-artifact@[0-9a-f]{40}(?:[ \t]+#.*)?[ \t]*$/m);
  assert.equal(upload.includes("overwrite: true"), false);
  fs.writeFileSync(process.argv[6], JSON.stringify({inputs, output: direct.output}));
  for (const suffix of ["refs/heads/develop", "refs/pull/42/merge", sha("b")]) {
    const suffixed = {...source, path: `${source.path}@${suffix}`};
    assert.equal((await resolve({runs: [suffixed]})).output.title, direct.output.title);
    assert.equal((await resolve({runs: [suffixed], context: {...callbackContext, payload: {repository, workflow_run: suffixed}}})).output.title, direct.output.title);
  }
  for (const path of ["other.yml@refs/heads/develop", `${source.path}.bak@refs/heads/develop`,
      `${source.path}@`, `${source.path}@@`, `${source.path}@refs//heads/develop`,
      `${source.path}@refs/heads/.hidden`, `${source.path}@refs/heads/foo.lock`,
      `${source.path}@refs/heads/foo.`, `${source.path}@refs/heads/a..b`,
      `${source.path}@refs/heads/a@{b}`, `${source.path}@refs/heads/a b`,
      `${source.path}@refs/heads/a\\b`, `${source.path}@refs/heads/a?b`]) {
    const malformed = {...source, path};
    await assert.rejects(resolve({runs: [malformed]}), /provenance/);
    await assert.rejects(resolve({runs: [malformed], context: {...callbackContext, payload: {repository, workflow_run: malformed}}}), /provenance/);
  }
  for (const change of [{status: "completed", conclusion: "failure"}, {head_repository: {full_name: "fork/FireMUD"}}, {repository: {full_name: "fork/FireMUD"}}, {workflow_id: 778}, {path: "other.yml"}, {event: "push"}, {head_branch: "feature"}, {display_title: "unbound"}, {head_sha: "bad"}]) {
    await assert.rejects(resolve({runs: [{...source, ...change}]}));
  }
  await assert.rejects(resolve({runs: [pending]}), /bounded wait/);
  await assert.rejects(resolve({error: true}), /API unavailable/);
  await assert.rejects(resolve({context: {...baseContext, ref: "refs/heads/feature"}}));
  await assert.rejects(resolve({context: {...baseContext, payload: {...baseContext.payload, client_payload: {source_run_id: "4242", extra: true}}}}));
  await assert.rejects(resolve({context: {...baseContext, payload: {...baseContext.payload, client_payload: {source_run_id: "../4242"}}}}));
  await assert.rejects(resolve({context: {...callbackContext, payload: {repository, workflow_run: {...source, head_sha: sha("d")}}}}), /differs from callback/);
  console.log("Exact source handoff and terminal-resolution fixtures passed.");
})().catch(error => { console.error(error); process.exitCode = 1; });
JS

artifact_root="$fixture_dir/artifacts"
fake_bin="$fixture_dir/bin"
mkdir -p "$fake_bin"

repository='benhook1013/FireMUD'
source_run_id='4242'
workflow_id='777'
pr_number='42'
base_sha='bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb'
head_sha='aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa'
merge_sha='cccccccccccccccccccccccccccccccccccccccc'
source_title="Build Runtime Images pr-${pr_number} base-${base_sha} head-${head_sha} merge-${merge_sha} mode-required"
artifact_dir="$(python3 - "$fixture_dir/download-inputs.json" "$artifact_root" <<'PY'
import json
import sys
from pathlib import Path

fixture = json.loads(Path(sys.argv[1]).read_text())
name = fixture["output"]["artifact_name"]
destination = fixture["inputs"]["path"].replace("${{ needs.source.outputs.artifact_name }}", name)
destination = Path(sys.argv[2]) / Path(destination).relative_to("/tmp/pr-runtime-artifacts")
# download-artifact@9000827 extracts a single selected artifact directly into path,
# without adding a directory for its name. Populate that actual destination below.
destination.mkdir(parents=True)
print(destination)
PY
)"

cat > "$artifact_dir/pr-runtime-services.txt" <<'EOF'
account-service
automation-scripting-service
entity-management-service
game-design-service
game-logic-service
game-session-service
logging-admin-service
social-groups-service
spring-cloud-gateway
tcp-proxy-service
world-management-service
backup-verifier
EOF
printf 'placeholder archive\n' > "$artifact_dir/pr-runtime-images.tar.gz"
cat > "$artifact_dir/pr-runtime-provenance.json" <<EOF
{"repository":"${repository}","prNumber":${pr_number},"baseSha":"${base_sha}","headSha":"${head_sha}","mergeSha":"${merge_sha}","imageTag":"pr-merge-${merge_sha}","sourceRunId":${source_run_id},"services":["account-service","automation-scripting-service","entity-management-service","game-design-service","game-logic-service","game-session-service","logging-admin-service","social-groups-service","spring-cloud-gateway","tcp-proxy-service","world-management-service","backup-verifier"]}
EOF

cat > "$fixture_dir/source-run.json" <<EOF
{"id":${source_run_id},"workflow_id":${workflow_id},"name":"Build Runtime Images","path":".github/workflows/runtime-images.yml","event":"pull_request","status":"completed","conclusion":"success","display_title":"${source_title}","head_sha":"${head_sha}","head_branch":"feature/ci","repository":{"full_name":"${repository}"},"head_repository":{"full_name":"${repository}"}}
EOF
cat > "$fixture_dir/pull-request.json" <<EOF
{"number":${pr_number},"state":"open","user":{"login":"human"},"labels":[],"mergeable":true,"mergeable_state":"clean","head":{"sha":"${head_sha}","ref":"feature/ci","repo":{"full_name":"${repository}"}},"base":{"sha":"${base_sha}","ref":"develop","repo":{"full_name":"${repository}"}},"merge_commit_sha":"${merge_sha}"}
EOF
cat > "$fixture_dir/merge-commit.json" <<EOF
{"sha":"${merge_sha}","parents":[{"sha":"${base_sha}"},{"sha":"${head_sha}"}]}
EOF
cat > "$fixture_dir/base-ref.json" <<EOF
{"ref":"refs/heads/develop","object":{"sha":"${base_sha}"}}
EOF

cat > "$fake_bin/gh" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
[[ "${1:-}" == api ]] || exit 2
case "${2:-}" in
  repos/benhook1013/FireMUD/actions/runs/4242) cat "$FIXTURE_DIR/source-run.json" ;;
  repos/benhook1013/FireMUD/pulls/42)
    if [[ -n "${PULL_REQUEST_SEQUENCE_DIR:-}" ]]; then
      count_file="$PULL_REQUEST_SEQUENCE_DIR/count"
      count=0
      if [[ -f "$count_file" ]]; then
        count="$(<"$count_file")"
      fi
      count=$((count + 1))
      printf '%s' "$count" > "$count_file"
      sequence_file="$PULL_REQUEST_SEQUENCE_DIR/${count}.json"
      if [[ -f "$sequence_file" ]]; then
        cat "$sequence_file"
      else
        cat "$PULL_REQUEST_SEQUENCE_DIR/last.json"
      fi
    else
      cat "$FIXTURE_DIR/pull-request.json"
    fi
    ;;
  repos/benhook1013/FireMUD/git/ref/heads/*)
    if [[ -n "${BASE_REF_CALLS:-}" ]]; then
      printf '%s\n' "$2" >> "$BASE_REF_CALLS"
      [[ "$2" == "$EXPECTED_BASE_REF_ENDPOINT" ]] || exit 2
      [[ "${MOCK_BASE_REF_MISSING:-}" != true ]] || exit 1
    fi
    cat "$FIXTURE_DIR/base-ref.json"
    ;;
  repos/benhook1013/FireMUD/commits/*)
    if [[ -n "${SYNTHETIC_GIT_DIR:-}" ]]; then
      sha="${2##*/}"
      parents="$(git -C "$SYNTHETIC_GIT_DIR" show -s --format=%P "$sha")"
      jq -n --arg sha "$sha" --arg parents "$parents" \
        '{sha:$sha, parents:($parents | split(" ") | map({sha:.}))}'
    else
      jq -e --arg sha "${2##*/}" 'select(.sha == $sha)' "$FIXTURE_DIR/merge-commit.json"
    fi
    ;;
  repos/benhook1013/FireMUD/compare/*)
    if [[ -n "${SYNTHETIC_GIT_DIR:-}" ]]; then
      pair="${2##*/}"
      pair="${pair%%\?*}"
      base="${pair%%...*}"
      head="${pair##*...}"
      common="$(git -C "$SYNTHETIC_GIT_DIR" merge-base "$base" "$head")"
      status=diverged
      if [[ "$common" == "$base" ]]; then
        status=ahead
      fi
      tree="$(git -C "$SYNTHETIC_GIT_DIR" rev-parse "$base^{tree}")"
      jq -n --arg base "$base" --arg tree "$tree" --arg common "$common" --arg status "$status" \
        '{status:$status,base_commit:{sha:$base,commit:{tree:{sha:$tree}}},merge_base_commit:{sha:$common}}'
    else
      cat "$FIXTURE_DIR/compare.json"
    fi
    ;;
  *) echo "unexpected endpoint: ${2:-}" >&2; exit 2 ;;
esac
EOF
chmod +x "$fake_bin/gh"
cat > "$fake_bin/docker" <<'EOF'
#!/usr/bin/env bash
printf 'registry operation unexpectedly reached validation: %s\n' "$*" >> "$REGISTRY_MARKER"
exit 99
EOF
chmod +x "$fake_bin/docker"

# Record the exact retry budget without real waits in this offline contract.
cat > "$fake_bin/sleep" <<'EOF'
#!/usr/bin/env bash
printf '%s\n' "$*" >> "${META_SLEEP_CALLS:?}"
EOF
chmod +x "$fake_bin/sleep"

# Execute the real credential-free metadata admission for a feature-base bot PR.
# Preview admission is a separate privileged boundary; exact tuple checks remain.
PATH="$fake_bin:$PATH" FIXTURE_DIR="$fixture_dir" python3 - "$RUNTIME_WORKFLOW" <<'PY'
import json
import os
from pathlib import Path
import subprocess
import sys
from urllib.parse import quote

fixture = Path(os.environ["FIXTURE_DIR"])
workflow = Path(sys.argv[1]).read_text()
section = workflow.split("      - name: Derive image tags\n", 1)[1].split("      - name: Log in to GHCR for the publication check\n", 1)[0]
script = section.split("        run: |\n", 1)[1]
script = "\n".join(line[10:] if line.startswith("          ") else line for line in script.splitlines())
script_template = script
paths = [fixture / name for name in ("pull-request.json", "merge-commit.json", "base-ref.json")]
originals = [path.read_text() for path in paths]
request, merge, branch = map(json.loads, originals)
request["base"]["ref"] = "feature/stack-parent"
request["user"]["login"] = "renovate[bot]"
request["labels"] = []
branch["ref"] = "refs/heads/feature/stack-parent"
env = {
    **os.environ,
    "GITHUB_REPOSITORY": "benhook1013/FireMUD",
    "GITHUB_REF": "refs/heads/develop",
    "DEFAULT_BRANCH": "develop",
    "EVENT_ACTION": "pr-runtime-base-refresh",
    "EVENT_PR_NUMBER": str(request["number"]),
    "EVENT_BASE_REF": request["base"]["ref"],
    "EVENT_BASE_SHA": branch["object"]["sha"],
    "EVENT_HEAD_SHA": request["head"]["sha"],
    "EVENT_MERGE_SHA": merge["sha"],
    "GITHUB_RUN_ID": "4242",
    "GITHUB_RUN_ATTEMPT": "1",
    "GITHUB_SHA": merge["sha"],
    "GITHUB_OUTPUT": str(fixture / "runtime-meta-output"),
}

def admit(current_request, current_merge, current_branch, overrides=None, event_name="repository_dispatch"):
    for path, payload in zip(paths, (current_request, current_merge, current_branch)):
        path.write_text(json.dumps(payload))
    Path(env["GITHUB_OUTPUT"]).write_text("")
    calls = fixture / "runtime-meta-ref-calls"
    calls.write_text("")
    sleep_calls = fixture / "runtime-meta-sleep-calls"
    sleep_calls.write_text("")
    current_env = {**env, "META_SLEEP_CALLS": str(sleep_calls), **(overrides or {})}
    current_env.update({
        "BASE_REF_CALLS": str(calls),
        "EXPECTED_BASE_REF_ENDPOINT": "repos/benhook1013/FireMUD/git/ref/heads/" + quote(current_env["EVENT_BASE_REF"], safe="/"),
    })
    script = script_template.replace("${{ github.event_name }}", event_name)
    return subprocess.run(["bash", "-c", script], env=current_env, text=True, capture_output=True)

try:
    accepted = admit(request, merge, branch)
    assert accepted.returncode == 0, accepted.stderr
    output = Path(env["GITHUB_OUTPUT"]).read_text()
    assert f"merge_sha={merge['sha']}\n" in output
    assert f"base_ref={request['base']['ref']}\n" in output
    assert f"image_tag=pr-merge-{merge['sha']}\n" in output
    assert f"base_image=ghcr.io/benhook1013/firemud-base:{merge['sha']}\n" in output
    # Unrelated PR labels cannot alter the admitted immutable comparison.
    labeled_request = json.loads(json.dumps(request))
    labeled_request["labels"] = [{"name": "unrelated-label"}]
    labeled = admit(labeled_request, merge, branch)
    assert labeled.returncode == 0, labeled.stderr
    assert Path(env["GITHUB_OUTPUT"]).read_text() == output
    assert admit(labeled_request, merge, branch, {"EVENT_ACTION": "other"}).returncode != 0
    assert branch["object"]["sha"] not in dict(line.split("=", 1) for line in output.splitlines())["base_image"]
    literal_marker = fixture / "must-not-execute"
    valid_refs = ("feature/topic+fix", "feature/@/parent", "feature/世界", "feature/#fragment", "feature/%encoded",
                  f"feature/$(touch${{IFS}}{literal_marker})")
    for base_ref in valid_refs:
        ref_request, ref_branch = json.loads(json.dumps(request)), json.loads(json.dumps(branch))
        ref_request["base"]["ref"] = base_ref
        ref_branch["ref"] = "refs/heads/" + base_ref
        accepted_ref = admit(ref_request, merge, ref_branch, {"EVENT_BASE_REF": base_ref})
        assert accepted_ref.returncode == 0, (base_ref, accepted_ref.stderr)
        assert f"base_ref={base_ref}\n" in Path(env["GITHUB_OUTPUT"]).read_text()
        direct_pr = admit(ref_request, merge, ref_branch, {"EVENT_BASE_REF": base_ref}, event_name="pull_request")
        assert direct_pr.returncode == 0, (base_ref, direct_pr.stderr)
        assert f"base_ref={base_ref}\n" in Path(env["GITHUB_OUTPUT"]).read_text()
        assert not literal_marker.exists(), "base ref shell metacharacters executed instead of remaining literal env data"
        stale_ref = {**ref_branch, "object": {"sha": "d" * 40}}
        assert admit(ref_request, merge, stale_ref, {"EVENT_BASE_REF": base_ref}).returncode != 0
        assert admit(ref_request, merge, ref_branch,
                     {"EVENT_BASE_REF": base_ref, "MOCK_BASE_REF_MISSING": "true"}).returncode != 0
    for base_ref in ("", "feature/../bad", "feature/bad ref", "feature/ref.lock", "feature/@{bad", "feature/ref?query", "feature/line\nbreak"):
        rejected_ref = admit(request, merge, branch, {"EVENT_BASE_REF": base_ref})
        assert rejected_ref.returncode != 0, f"runtime metadata admitted invalid ref {base_ref!r}"
        assert not (fixture / "runtime-meta-ref-calls").read_text(), "invalid ref reached GitHub lookup"
    assert admit(request, merge, {**branch, "ref": "refs/heads/feature/other"}).returncode != 0
    for mutation in ("stale-base", "stale-head", "wrong-parents", "fork", "closed", "retarget", "missing-merge", "wrong-default-ref"):
        mutated_request, mutated_merge, mutated_branch = [json.loads(json.dumps(payload)) for payload in (labeled_request, merge, branch)]
        overrides = {}
        if mutation == "stale-base":
            mutated_branch["object"]["sha"] = "d" * 40
        elif mutation == "stale-head":
            mutated_request["head"]["sha"] = "d" * 40
        elif mutation == "wrong-parents":
            mutated_merge["parents"].reverse()
        elif mutation == "fork":
            mutated_request["head"]["repo"]["full_name"] = "outsider/FireMUD"
        elif mutation == "closed":
            mutated_request["state"] = "closed"
        elif mutation == "retarget":
            mutated_request["base"]["ref"] = "feature/other-parent"
        elif mutation == "missing-merge":
            overrides["EVENT_MERGE_SHA"] = ""
        elif mutation == "wrong-default-ref":
            overrides["GITHUB_REF"] = "refs/heads/feature/untrusted"
        rejected = admit(mutated_request, mutated_merge, mutated_branch, overrides)
        assert rejected.returncode != 0, f"runtime metadata admitted {mutation}"

    graph = fixture / "merge-graph"
    subprocess.run(["git", "init", "-q", str(graph)], check=True)
    git_env = {
        **os.environ,
        "GIT_AUTHOR_NAME": "Fixture",
        "GIT_AUTHOR_EMAIL": "fixture@example.invalid",
        "GIT_COMMITTER_NAME": "Fixture",
        "GIT_COMMITTER_EMAIL": "fixture@example.invalid",
    }

    def git(*args, content=""):
        return subprocess.check_output(
            ["git", "-C", str(graph), *args], input=content, env=git_env, text=True
        ).strip()

    def commit(message, *parents, content=None, files=None):
        # Each commit has its own tree unless it names another commit's content
        # or gives its files.
        files = files or {"file": content or message}
        entries = "".join(
            f"100644 blob {git('hash-object', '-w', '--stdin', content=text)}\t{name}\n"
            for name, text in sorted(files.items())
        )
        tree = git("mktree", content=entries)
        args = [argument for parent in parents for argument in ("-p", parent)]
        return git("commit-tree", tree, *args, content=message)

    # The workflow fetches commits from the server URL; serve the graph there.
    git("config", "uploadpack.allowFilter", "true")
    git("config", "uploadpack.allowAnySHA1InWant", "true")
    server = fixture / "git-server"
    (server / "benhook1013").mkdir(parents=True)
    (server / "benhook1013" / "FireMUD.git").symlink_to(graph / ".git")
    # Every synthetic admission and retry must use this local-only fixture.
    # Do not allow a fallback to a remote Git transport.
    env["GITHUB_SERVER_URL"] = server.as_uri()
    env["GIT_ALLOW_PROTOCOL"] = "file"

    earlier = commit("earlier base")
    event_base = commit("event base", earlier)
    advanced = commit("advanced base", event_base)
    tip = commit("current tip", advanced)
    sibling = commit("other branch", event_base)
    pr_head = commit("PR head", earlier)
    other_head = commit("different head", earlier)
    # GitHub can keep a test merge on an earlier base after a retarget. It is
    # the right build only when a fresh merge onto the event base gives the
    # same files. This head changes its own file, so those merges are clean.
    clean_head = commit("clean PR head", earlier, files={"file": "earlier base", "head": "head change"})
    merged_files = {"file": "event base", "head": "head change"}
    same_content = commit("parent merged elsewhere", earlier, content="event base")
    # Same tree as the event base, but it already took and dropped the head's
    # change, so its merge with the head differs from a fresh one.
    dropped_head = commit("head change dropped", clean_head, content="event base")
    graph_request = {
        **request,
        "base": {**request["base"], "sha": event_base},
        "head": {**request["head"], "sha": pr_head},
        "mergeable": True,
    }
    graph_branch = {**branch, "object": {"sha": tip}}
    for label, parents, accepted in (
        ("event base", (event_base, pr_head), True),
        ("advanced base", (advanced, pr_head), True),
        ("older retarget merge", (earlier, pr_head), False),
        ("base on another branch", (sibling, pr_head), False),
        ("different head", (advanced, other_head), False),
        ("reversed parents", (pr_head, advanced), False),
    ):
        merge_sha = commit(label, *parents)
        result = admit(
            {**graph_request, "merge_commit_sha": merge_sha},
            {"sha": merge_sha, "parents": [{"sha": sha} for sha in parents]},
            graph_branch,
            {
                "EVENT_BASE_SHA": event_base,
                "EVENT_HEAD_SHA": pr_head,
                "GITHUB_SHA": merge_sha,
                "SYNTHETIC_GIT_DIR": str(graph),
            },
            event_name="pull_request",
        )
        assert (result.returncode == 0) == accepted, (label, result.stderr)
        outputs = Path(env["GITHUB_OUTPUT"]).read_text().splitlines()
        if accepted:
            assert f"base_sha={parents[0]}" in outputs, (label, outputs)
            assert "earlier_test_merge=false" in outputs, (label, outputs)
            assert f"checkout_ref={merge_sha}" in outputs, (label, outputs)
        else:
            assert not outputs, (label, outputs)

    # A full re-run may requalify a commit its branch has moved past, but only for
    # that commit's own images. Automatic runs and rewritten commits still stop.
    for label, attempt, head, live, event, conclusion, current in (
        ("current head", "1", tip, tip, "workflow_run", "success", "true"),
        ("first run of a superseded commit", "1", event_base, tip, "workflow_run", "success", None),
        ("re-run of a superseded commit", "2", event_base, tip, "workflow_run", "success", "false"),
        ("re-run of a commit outside the branch", "2", sibling, tip, "workflow_run", "success", None),
        ("re-run of a commit ahead of the branch", "2", tip, event_base, "workflow_run", "success", None),
        ("re-run without successful CI", "2", event_base, tip, "workflow_run", "failure", None),
        ("manual dispatch re-run", "2", event_base, tip, "workflow_dispatch", "success", None),
    ):
        paths[2].write_text(live + "\n")
        Path(env["GITHUB_OUTPUT"]).write_text("")
        branch_script = script_template
        for expression, value in {
            "github.event_name": event,
            "github.event.workflow_run.event": "push",
            "github.event.workflow_run.conclusion": conclusion,
            "github.event.workflow_run.head_sha": head,
        }.items():
            branch_script = branch_script.replace("${{ " + expression + " }}", value)
        result = subprocess.run(["bash", "-c", branch_script], text=True, capture_output=True, env={
            **env, "EVENT_HEAD_SHA": "", "EVENT_HEAD_BRANCH": "develop", "GITHUB_REF_NAME": "develop",
            "GITHUB_SHA": head, "GITHUB_RUN_ATTEMPT": attempt, "SYNTHETIC_GIT_DIR": str(graph),
        })
        outputs = Path(env["GITHUB_OUTPUT"]).read_text().splitlines()
        assert (result.returncode == 0) == (conclusion == "success"), (label, result.stderr)
        if current is None:
            assert not outputs, (label, outputs)
        else:
            assert {f"head_current={current}", f"head_sha={head}", f"checkout_ref={head}", f"image_tag={head}"} <= set(outputs), (label, outputs)

    merge_tree_supported = subprocess.run(
        ["git", "merge-tree", "--write-tree", earlier, earlier], cwd=graph, capture_output=True
    ).returncode == 0
    if not merge_tree_supported:
        assert os.environ.get("CI") != "true", "CI git must support merge-tree --write-tree"
        print("Skipping fresh-merge cases: this git has no merge-tree --write-tree (needs 2.38+).", file=sys.stderr)
    for label, parents, files, accepted in (() if not merge_tree_supported else (
        ("same-content earlier base", (same_content, clean_head), merged_files, True),
        ("earlier base, other files", (same_content, clean_head), {**merged_files, "extra": "x"}, False),
        ("same tree, head change dropped", (dropped_head, clean_head), {"file": "event base"}, False),
        ("conflicting fresh merge", (same_content, pr_head), {"file": "PR head"}, False),
    )):
        merge_sha = commit(label, *parents, files=files)
        result = admit(
            {**graph_request, "head": {**request["head"], "sha": parents[1]}, "merge_commit_sha": merge_sha},
            {"sha": merge_sha, "parents": [{"sha": sha} for sha in parents]},
            graph_branch,
            {
                "EVENT_BASE_SHA": event_base,
                "EVENT_HEAD_SHA": parents[1],
                "GITHUB_SHA": merge_sha,
                "SYNTHETIC_GIT_DIR": str(graph),
            },
            event_name="pull_request",
        )
        outputs = Path(env["GITHUB_OUTPUT"]).read_text().splitlines()
        if accepted:
            assert result.returncode == 0, (label, result.stderr)
            assert f"base_sha={parents[0]}" in outputs, (label, outputs)
            assert f"checkout_ref={merge_sha}" in outputs, (label, outputs)
            assert "earlier_test_merge=true" in outputs, (label, outputs)
            assert "Earlier test merge accepted" in result.stderr, (label, result.stderr)
        else:
            # A refused earlier merge falls back to waiting for GitHub's fresh one.
            assert result.returncode != 0 and not outputs, (label, result.stderr)

    if merge_tree_supported:
        # The old parent already includes a runtime/controller change which
        # the new event base does not. Both actual merge trees are identical,
        # but the old first-parent diff would incorrectly classify docs-only.
        runtime_parent = commit(
            "earlier parent has runtime change", earlier,
            files={"file": "event base", "build.gradle.kts": "runtime change"},
        )
        runtime_head = commit(
            "head runtime and docs", earlier,
            files={"file": "earlier base", "build.gradle.kts": "runtime change", "README.md": "docs"},
        )
        runtime_merge = commit(
            "same-tree earlier runtime merge", runtime_parent, runtime_head,
            files={"file": "event base", "build.gradle.kts": "runtime change", "README.md": "docs"},
        )
        assert git("diff", "--name-only", runtime_parent, runtime_merge) == "README.md"
        assert set(git("diff", "--name-only", event_base, runtime_merge).splitlines()) == {
            "README.md", "build.gradle.kts"
        }
        result = admit(
            {**graph_request, "head": {**request["head"], "sha": runtime_head}, "merge_commit_sha": runtime_merge},
            {"sha": runtime_merge, "parents": [{"sha": runtime_parent}, {"sha": runtime_head}]},
            graph_branch,
            {
                "EVENT_BASE_SHA": event_base,
                "EVENT_HEAD_SHA": runtime_head,
                "GITHUB_SHA": runtime_merge,
                "SYNTHETIC_GIT_DIR": str(graph),
            },
            event_name="pull_request",
        )
        assert result.returncode == 0, result.stderr
        outputs = Path(env["GITHUB_OUTPUT"]).read_text().splitlines()
        assert f"base_sha={runtime_parent}" in outputs, outputs
        assert f"checkout_ref={runtime_merge}" in outputs, outputs
        assert "earlier_test_merge=true" in outputs, outputs

    stale_merge = commit("previous retarget merge", earlier, pr_head)
    new_merge = commit("recomputed retarget merge", advanced, pr_head)
    ready = {**graph_request, "merge_commit_sha": new_merge}
    not_ready = {**ready, "mergeable": None, "merge_commit_sha": None}
    stale = {**ready, "merge_commit_sha": stale_merge}
    def resolve_sequence(name, sequence, last):
        merge_sequence = fixture / name
        merge_sequence.mkdir()
        for index, payload in enumerate(sequence, 1):
            (merge_sequence / f"{index}.json").write_text(json.dumps(payload))
        (merge_sequence / "last.json").write_text(json.dumps(last))
        result = admit(
            ready,
            {"sha": new_merge, "parents": [{"sha": advanced}, {"sha": pr_head}]},
            graph_branch,
            {
                "EVENT_BASE_SHA": event_base,
                "EVENT_HEAD_SHA": pr_head,
                "GITHUB_SHA": stale_merge,
                "PULL_REQUEST_SEQUENCE_DIR": str(merge_sequence),
                "SYNTHETIC_GIT_DIR": str(graph),
            },
            event_name="pull_request",
        )
        return result, (fixture / "runtime-meta-sleep-calls").read_text().splitlines(), int(
            (merge_sequence / "count").read_text()
        )

    resolved, sleeps, reads = resolve_sequence(
        "merge-sequence", [not_ready, stale, not_ready, stale, stale], ready
    )
    assert resolved.returncode == 0, resolved.stderr
    output = Path(env["GITHUB_OUTPUT"]).read_text()
    assert f"checkout_ref={new_merge}\n" in output
    assert f"base_sha={advanced}\n" in output
    assert "earlier_test_merge=false\n" in output
    assert sleeps == ["10"] * 5 and reads >= 6, (sleeps, reads)

    exhausted, sleeps, reads = resolve_sequence("exhausted", [], stale)
    assert exhausted.returncode != 0 and reads == 6 and sleeps == ["10"] * 5
    assert not Path(env["GITHUB_OUTPUT"]).read_text()
    for name, changed in (
        ("changed-head", {**ready, "head": {**ready["head"], "sha": other_head}}),
        ("changed-base", {**ready, "base": {**ready["base"], "ref": "feature/other-parent"}}),
        ("closed", {**ready, "state": "closed"}),
    ):
        refused, sleeps, reads = resolve_sequence(name, [not_ready], changed)
        assert refused.returncode != 0 and reads == 2 and sleeps == ["10"], name
        assert "no longer has the event's open head/base comparison" in refused.stderr
        assert not Path(env["GITHUB_OUTPUT"]).read_text()
finally:
    for path, original in zip(paths, originals):
        path.write_text(original)
PY

rm -f "$fake_bin/sleep"

# A stacked grandchild has no published feature-base image, JARs, or cache.
# Execute both real source-build scripts; only their Gradle and Docker sinks
# are simulated. No actual Gradle process, Docker command, or registry is used.
python3 - "$ROOT_DIR" "$fixture_dir" "$merge_sha" "$base_sha" <<'PY'
import json
import os
from pathlib import Path
import re
import shutil
import subprocess
import sys

import yaml

root, fixture = map(Path, sys.argv[1:3])
merge_sha, feature_base_sha = sys.argv[3:5]
workflow = yaml.load((root / ".github/workflows/runtime-images.yml").read_text(), Loader=yaml.BaseLoader)
job = workflow["jobs"]["pr-smoke-images"]
assert job["permissions"] == {"contents": "read"}
gradle_setup = [step for step in job["steps"] if step.get("uses", "").startswith("gradle/actions/setup-gradle@")]
assert len(gradle_setup) == 1 and gradle_setup[0]["with"]["cache-read-only"] == "true"
build_step = next(step for step in job["steps"] if step.get("name") == "Build local PR runtime images")
assert build_step["env"]["MERGE_SHA"] == "${{ needs.image-meta.outputs.merge_sha }}"
assert 'bash ./dev-tools/build-local-smoke-images.sh "$MERGE_SHA"' in build_step["run"]
assert build_step["id"] == "runtime-images-build"
evidence = next(step for step in job["steps"] if step.get("name") == "Retain runtime bootJar compile-failure evidence")
assert evidence["if"] == "${{ failure() && steps.runtime-images-build.outcome == 'failure' }}"
assert evidence["continue-on-error"] == "true"
assert re.fullmatch(r"actions/upload-artifact@[0-9a-f]{40}", evidence["uses"])
assert evidence["with"]["name"] == "runtime-bootjar-compile-failure-${{ github.run_id }}-attempt-${{ github.run_attempt }}"
assert "steps.runtime-images-build.outputs.runtime_compile_failure_path" in evidence["with"]["path"]
assert evidence["with"]["if-no-files-found"] == "warn"
assert evidence["with"]["retention-days"] == "3"
# Every PR runs the workflow; the changes job selects whether images build.
assert not {"paths", "paths-ignore"} & set(workflow["on"]["pull_request"]), "the native run must start for every PR"

source_tree = fixture / "stacked-source"
(source_tree / "dev-tools/validation").mkdir(parents=True)
(source_tree / "fake-bin").mkdir()
for name in ("build-local-smoke-images.sh", "build-compose-service-jars.sh"):
    shutil.copyfile(root / "dev-tools" / name, source_tree / "dev-tools" / name)
for name in ("collect-gradle-compile-failure.py", "compile-failure-facts.init.gradle", "heavy-job-runner.sh", "source-images.sh"):
    shutil.copyfile(root / "dev-tools/validation" / name, source_tree / "dev-tools/validation" / name)
services = [
    "account-service", "automation-scripting-service", "entity-management-service",
    "game-design-service", "game-logic-service", "game-session-service",
    "logging-admin-service", "social-groups-service", "spring-cloud-gateway",
    "tcp-proxy-service", "world-management-service",
]
# Begin with neither generated artifacts nor any local image/dependency cache.
assert not (source_tree / "services").exists()
assert not (source_tree / "images.json").exists()
(source_tree / "empty-gradle-home").mkdir()
assert not list((source_tree / "empty-gradle-home").iterdir())
(source_tree / "services.json").write_text(json.dumps(services))
(source_tree / "command-sink.py").write_text(r'''
import json
import os
from pathlib import Path
import sys

root = Path(os.environ["STACKED_SOURCE_TREE"])
services = json.loads((root / "services.json").read_text())
kind, *args = sys.argv[1:]
merge = os.environ["STACKED_MERGE_SHA"]
base_image = f"ghcr.io/benhook1013/firemud-base:{merge}"
assert os.environ["STACKED_FEATURE_BASE_SHA"] not in " ".join(args), "feature-base publication must not be assumed"
assert not any("cache-from" in arg for arg in args), "source build must work without a published cache"
log = root / "commands.jsonl"
if kind == "gradle":
    assert not log.exists(), "current bootJar tasks must precede every image build"
    assert args == [
        "--no-configuration-cache", "--max-workers=2", "--parallel",
        "-Dorg.gradle.jvmargs=-Xmx2560m -Dfile.encoding=UTF-8", "-PincludeLoadTesting=false",
        *[f":{service}:bootJar" for service in services],
        "--info", "--console=plain",
    ], args
    for service in services:
        libs = root / "services" / service / "build/libs"
        libs.mkdir(parents=True)
        (libs / "current-boot.jar").write_text("fresh bootJar fixture")
elif kind == "docker" and args[0] == "build":
    events = [json.loads(line) for line in log.read_text().splitlines()]
    assert events[0]["kind"] == "gradle"
    assert all((root / "services" / service / "build/libs/current-boot.jar").is_file() for service in services)
    images_path = root / "images.json"
    images = json.loads(images_path.read_text()) if images_path.exists() else []
    if not images:
        assert args == ["build", "--file", str(root / "docker/base.Dockerfile"), "--tag", base_image, str(root)]
        image = base_image
    else:
        assert images[0] == base_image, "merge-local base must be built before service images"
        service = services[len(images) - 1]
        image = args[2]
        assert image.startswith("firemud-local-build:") and image not in images
        assert args == [
            "build", "--tag", image, "--label", f"net.firedevops.firemud.play.source={merge}",
            "--build-context", f"repo_root={root}", "--build-arg", f"BASE_IMAGE={base_image}",
            "--file", str(root / "services" / service / "Dockerfile"),
            str(root / "services" / service / "build/libs"),
        ], args
    images.append(image)
    images_path.write_text(json.dumps(images))
elif kind == "docker":
    assert args[:2] in (["image", "tag"], ["image", "rm"]), "only local tag and cleanup are allowed"
else:
    raise AssertionError(f"unexpected command sink {kind}")
with log.open("a") as output:
    output.write(json.dumps({"kind": kind, "args": args}) + "\n")
''')
(source_tree / "dev-tools/validation/run-gradle-with-dependency-recovery.sh").write_text('''#!/usr/bin/env bash
set -euo pipefail
[[ $# -ge 4 && "$1" == --runner && "$2" == "$STACKED_SOURCE_TREE/dev-tools/validation/run-locked-gradle.sh" && "$3" == -- ]]
runner="$2"
shift 3
exec bash "$runner" "$@"
''')
(source_tree / "dev-tools/validation/run-locked-gradle.sh").write_text('''#!/usr/bin/env bash
set -euo pipefail
exec python3 "$STACKED_SOURCE_TREE/command-sink.py" gradle "$@"
''')
docker = source_tree / "fake-bin/docker"
docker.write_text('''#!/usr/bin/env bash
set -euo pipefail
exec python3 "$STACKED_SOURCE_TREE/command-sink.py" docker "$@"
''')
docker.chmod(0o755)
# Build from a real, clean checkout. Generated jars and the command sink stay outside its inputs.
(source_tree / ".gitignore").write_text("**/build/\n/images.json\n/commands.jsonl\n")
git = ["git", "-C", str(source_tree)]
subprocess.run([*git, "init", "-q"], check=True)
subprocess.run([*git, "add", "."], check=True)
subprocess.run([*git, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid",
                "commit", "--no-gpg-sign", "-qm", "stacked source"], check=True)
merge_sha = subprocess.check_output([*git, "rev-parse", "HEAD"], text=True).strip()
env = {
    **os.environ,
    "PATH": str(source_tree / "fake-bin") + os.pathsep + os.environ["PATH"],
    "STACKED_SOURCE_TREE": str(source_tree), "STACKED_MERGE_SHA": merge_sha,
    "STACKED_FEATURE_BASE_SHA": feature_base_sha,
    "GRADLE_USER_HOME": str(source_tree / "empty-gradle-home"),
    "HEAVY_JOB_RUNNER": "",
}
completed = subprocess.run(["bash", str(source_tree / "dev-tools/build-local-smoke-images.sh"), merge_sha],
                           env=env, text=True, capture_output=True)
assert completed.returncode == 0, completed.stdout + completed.stderr
images = json.loads((source_tree / "images.json").read_text())
assert images[0] == f"ghcr.io/benhook1013/firemud-base:{merge_sha}"
assert len(images) == len(services) + 1
commands = [json.loads(line) for line in (source_tree / "commands.jsonl").read_text().splitlines()]
assert [command["kind"] for command in commands] == ["gradle", *(["docker"] * 24)]
assert [command["args"] for command in commands[13:]] == [
    *[["image", "tag", stage, f"ghcr.io/benhook1013/{service}:{merge_sha}"]
      for service, stage in zip(services, images[1:], strict=True)],
    ["image", "rm", *images[1:]],
]
assert not list((source_tree / "empty-gradle-home").iterdir()), "simulation must not populate a real Gradle cache"
PY

run_validation() {
  local source_event="${1:-pull_request}"
  local source_branch="${2:-feature/ci}"
  local source_sha="${3:-$head_sha}"
  local environment_file="$fixture_dir/github-env"
  : > "$environment_file"
  if [[ -n "${PULL_REQUEST_SEQUENCE_DIR:-}" ]]; then
    rm -f "$PULL_REQUEST_SEQUENCE_DIR/count"
  fi
  PATH="$fake_bin:$PATH" \
  FIXTURE_DIR="$fixture_dir" \
  PULL_REQUEST_SEQUENCE_DIR="${PULL_REQUEST_SEQUENCE_DIR:-}" \
  REGISTRY_MARKER="$fixture_dir/registry-marker" \
  PR_RUNTIME_ARTIFACT_ROOT="$artifact_root" \
  CURRENT_REPOSITORY="$repository" \
  SOURCE_RUN_ID="$source_run_id" \
  SOURCE_RUN_URL="https://example.test/runs/$source_run_id" \
  SOURCE_RUN_TITLE="$source_title" \
  SOURCE_RUN_EVENT="$source_event" \
  SOURCE_RUN_CONCLUSION='success' \
  SOURCE_HEAD_BRANCH="$source_branch" \
  SOURCE_HEAD_SHA="$source_sha" \
  SOURCE_HEAD_REPOSITORY="$repository" \
  SOURCE_RUN_REPOSITORY="$repository" \
  SOURCE_WORKFLOW_ID="$workflow_id" \
  DEFAULT_BRANCH='develop' \
  GITHUB_ENV="$environment_file" \
  GH_TOKEN='test-token' \
  python3 "$validation_script"
}

set_source_run_path() {
  python3 - "$fixture_dir/source-run.json" "$1" <<'PY'
import json
import sys
from pathlib import Path

path = Path(sys.argv[1])
payload = json.loads(path.read_text(encoding="utf-8"))
payload["path"] = sys.argv[2]
path.write_text(json.dumps(payload), encoding="utf-8")
PY
}

run_validation
current_title="$source_title"
cp "$fixture_dir/source-run.json" "$fixture_dir/source-run.original.json"
event_base_sha='eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee'
source_title="Build Runtime Images pr-${pr_number} base-${event_base_sha} head-${head_sha} merge-${merge_sha} mode-required"
jq --arg title "$source_title" '.display_title = $title' \
  "$fixture_dir/source-run.original.json" > "$fixture_dir/source-run.json"
jq -n --arg base "$event_base_sha" \
  '{status:"ahead",base_commit:{sha:$base},merge_base_commit:{sha:$base}}' > "$fixture_dir/compare.json"
run_validation
grep -Fxq "BASE_SHA=${base_sha}" "$fixture_dir/github-env"

cp "$fixture_dir/compare.json" "$fixture_dir/compare.ahead.json"
for comparison_status in behind diverged; do
  jq --arg status "$comparison_status" '.status = $status' \
    "$fixture_dir/compare.ahead.json" > "$fixture_dir/compare.json"
  if run_validation > /dev/null 2> "$fixture_dir/base-error"; then
    echo "publisher accepted an actual merge base with comparison status $comparison_status" >&2
    exit 1
  fi
  grep -Fq 'PR event base is not an ancestor of the verified merge base parent' "$fixture_dir/base-error"
  test ! -s "$fixture_dir/github-env"
done
mv "$fixture_dir/compare.ahead.json" "$fixture_dir/compare.json"

provenance_file="$artifact_dir/pr-runtime-provenance.json"
cp "$provenance_file" "$fixture_dir/provenance.original.json"
jq --arg base "$event_base_sha" '.baseSha = $base' \
  "$fixture_dir/provenance.original.json" > "$provenance_file"
if run_validation > /dev/null 2> "$fixture_dir/base-error"; then
  echo "publisher accepted stale artifact base provenance" >&2
  exit 1
fi
grep -Fq 'runtime provenance does not exactly match the trusted source run and PR' "$fixture_dir/base-error"
test ! -s "$fixture_dir/github-env"
mv "$fixture_dir/provenance.original.json" "$provenance_file"

jq --arg title "$source_title" --arg sha "$base_sha" \
  '.display_title = $title | .event = "repository_dispatch" | .head_branch = "develop" | .head_sha = $sha' \
  "$fixture_dir/source-run.original.json" > "$fixture_dir/source-run.json"
if run_validation repository_dispatch develop "$base_sha" > /dev/null 2> "$fixture_dir/base-error"; then
  echo "publisher accepted a typed refresh with stale base metadata" >&2
  exit 1
fi
grep -Fq 'typed refresh source base must exactly match the merge base parent' "$fixture_dir/base-error"
test ! -s "$fixture_dir/github-env"

source_title="$current_title"
mv "$fixture_dir/source-run.original.json" "$fixture_dir/source-run.json"

for valid_ref in \
  "main" \
  "feature+metadata" \
  "refs/heads/develop" \
  "refs/heads/feature]/test" \
  "refs/heads/feature/@/test" \
  "refs/heads/feature./test" \
  "$head_sha"; do
  set_source_run_path ".github/workflows/runtime-images.yml@$valid_ref"
  run_validation || {
    echo "publisher rejected valid workflow path ref suffix: $valid_ref" >&2
    exit 1
  }
done
for invalid_path in \
  '.github/workflows/other.yml@main' \
  '.github/workflows/runtime-images.yml@' \
  '.github/workflows/runtime-images.yml@feature bad' \
  '.github/workflows/runtime-images.yml@feature..bad' \
  '.github/workflows/runtime-images.yml@@' \
  '.github/workflows/runtime-images.yml@refs/heads/trailing.' \
  '.github/workflows/runtime-images.yml@refs/heads/feature[/test' \
  '.github/workflows/runtime-images.yml@.hidden' \
  '.github/workflows/runtime-images.yml@feature/.lock'; do
  set_source_run_path "$invalid_path"
  if run_validation >/dev/null 2>"$fixture_dir/path-error"; then
    echo "publisher accepted unrelated or malformed workflow path: $invalid_path" >&2
    exit 1
  fi
  grep -Fq 'source workflow API path is not the trusted runtime-images workflow' "$fixture_dir/path-error"
done
set_source_run_path '.github/workflows/runtime-images.yml'
run_validation
# Both API name representations are valid; display_title remains the exact identity.
python3 - "$fixture_dir/source-run.json" "$source_title" <<'PY'
import json
import sys
from pathlib import Path
p = Path(sys.argv[1]); data = json.loads(p.read_text()); data["name"] = sys.argv[2]; p.write_text(json.dumps(data))
PY
run_validation
for mutation in name display_title; do
  python3 - "$fixture_dir/source-run.json" "$mutation" <<'PY'
import json
import sys
from pathlib import Path
p = Path(sys.argv[1]); data = json.loads(p.read_text()); data[sys.argv[2]] = "forged"; p.write_text(json.dumps(data))
PY
  if run_validation; then
    echo "publisher accepted forged source $mutation" >&2
    exit 1
  fi
  python3 - "$fixture_dir/source-run.json" "$source_title" <<'PY'
import json
import sys
from pathlib import Path
p = Path(sys.argv[1]); data = json.loads(p.read_text()); data["name"] = "Build Runtime Images"; data["display_title"] = sys.argv[2]; p.write_text(json.dumps(data))
PY
done
run_validation
grep -Fxq "IMAGE_TAG=pr-merge-$merge_sha" "$fixture_dir/github-env"
grep -Fxq "PR_RUNTIME_ARTIFACT_DIR=$artifact_dir" "$fixture_dir/github-env"
artifact_name="${artifact_dir##*/}"
mv "$artifact_dir" "$artifact_root/pr-runtime-images-pr-merge-dddddddddddddddddddddddddddddddddddddddd"
if run_validation; then
  echo "wrong merge artifact directory was accepted" >&2
  exit 1
fi
mv "$artifact_root/pr-runtime-images-pr-merge-dddddddddddddddddddddddddddddddddddddddd" "$artifact_dir"
mkdir "$artifact_root/nested"
mv "$artifact_dir" "$artifact_root/nested/$artifact_name"
if run_validation; then
  echo "nested artifact directory was accepted" >&2
  exit 1
fi
mv "$artifact_root/nested/$artifact_name" "$artifact_dir"
mv "$artifact_dir"/* "$artifact_root/"
rmdir "$artifact_dir"
if run_validation; then
  echo "flat download root was accepted" >&2
  exit 1
fi
mkdir "$artifact_dir"
mv "$artifact_root/pr-runtime-services.txt" "$artifact_root/pr-runtime-provenance.json" "$artifact_root/pr-runtime-images.tar.gz" "$artifact_dir/"
if [[ -e "$fixture_dir/registry-marker" ]]; then
  echo "valid source validation reached a registry operation" >&2
  exit 1
fi

sequence_dir="$fixture_dir/pull-request-sequence"
mkdir -p "$sequence_dir"
python3 - "$fixture_dir/pull-request.json" "$sequence_dir" <<'PY'
import json
import sys
from pathlib import Path

source = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
directory = Path(sys.argv[2])
pending = dict(source, mergeable=None, mergeable_state="unknown")
Path(directory / "1.json").write_text(json.dumps(pending), encoding="utf-8")
Path(directory / "2.json").write_text(json.dumps(source), encoding="utf-8")
Path(directory / "last.json").write_text(json.dumps(pending), encoding="utf-8")
PY
PULL_REQUEST_SEQUENCE_DIR="$sequence_dir" run_validation
test "$(<"$sequence_dir/count")" -eq 2

python3 - "$sequence_dir" <<'PY'
import json
import sys
from pathlib import Path

directory = Path(sys.argv[1])
pending = json.loads((directory / "1.json").read_text(encoding="utf-8"))
for number in (1, 2, 3):
    (directory / f"{number}.json").write_text(json.dumps(pending), encoding="utf-8")
(directory / "last.json").write_text(json.dumps(pending), encoding="utf-8")
PY
if PULL_REQUEST_SEQUENCE_DIR="$sequence_dir" run_validation; then
  echo "publisher accepted a pull request whose transient mergeability never resolved" >&2
  exit 1
fi
test "$(<"$sequence_dir/count")" -eq 3
unset PULL_REQUEST_SEQUENCE_DIR

python3 - "$fixture_dir/pull-request.json" <<'PY'
import json
import sys
from pathlib import Path

path = Path(sys.argv[1])
payload = json.loads(path.read_text(encoding="utf-8"))
payload["base"]["ref"] = "feature/stack"
payload["labels"] = [{"name": "preview:priority"}]
path.write_text(json.dumps(payload), encoding="utf-8")
PY
run_validation
python3 - "$fixture_dir/pull-request.json" <<'PY'
import json
import sys
from pathlib import Path

path = Path(sys.argv[1])
payload = json.loads(path.read_text(encoding="utf-8"))
payload["labels"] = []
path.write_text(json.dumps(payload), encoding="utf-8")
PY
if run_validation; then
  echo "publisher accepted an unlabelled stacked pull request" >&2
  exit 1
fi

python3 - "$fixture_dir/pull-request.json" <<'PY'
import json
import sys
from pathlib import Path

path = Path(sys.argv[1])
payload = json.loads(path.read_text(encoding="utf-8"))
payload["labels"] = [{"name": "preview:priority"}]
path.write_text(json.dumps(payload), encoding="utf-8")
PY

default_branch_sha='eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee'
python3 - "$fixture_dir/pull-request.json" <<'PY'
import json
import sys
from pathlib import Path

path = Path(sys.argv[1])
payload = json.loads(path.read_text(encoding="utf-8"))
payload["base"]["ref"] = "develop"
payload["labels"] = [{"name": "preview:priority"}]
payload["base"]["sha"] = "d" * 40
path.write_text(json.dumps(payload), encoding="utf-8")
PY
python3 - "$fixture_dir/source-run.json" "$default_branch_sha" <<'PY'
import json
import sys
from pathlib import Path

path = Path(sys.argv[1])
payload = json.loads(path.read_text(encoding="utf-8"))
payload.update({"event": "repository_dispatch", "head_sha": sys.argv[2], "head_branch": "develop"})
path.write_text(json.dumps(payload), encoding="utf-8")
PY
run_validation repository_dispatch develop "$default_branch_sha"
grep -Fxq "IMAGE_TAG=pr-merge-$merge_sha" "$fixture_dir/github-env"
if [[ -e "$fixture_dir/registry-marker" ]]; then
  echo "typed refresh source validation reached a registry operation" >&2
  exit 1
fi

python3 - "$fixture_dir/source-run.json" <<'PY'
import json
import sys
from pathlib import Path

path = Path(sys.argv[1])
payload = json.loads(path.read_text(encoding="utf-8"))
payload["event"] = "workflow_dispatch"
path.write_text(json.dumps(payload), encoding="utf-8")
PY
if run_validation repository_dispatch develop "$default_branch_sha"; then
  echo "typed refresh validation accepted a source run with the wrong API event" >&2
  exit 1
fi

python3 - "$fixture_dir/source-run.json" <<'PY'
import json
import sys
from pathlib import Path

path = Path(sys.argv[1])
payload = json.loads(path.read_text(encoding="utf-8"))
payload.update({"event": "pull_request", "head_sha": "a" * 40, "head_branch": "feature/ci"})
path.write_text(json.dumps(payload), encoding="utf-8")
PY
python3 - "$fixture_dir/pull-request.json" <<'PY'
import json
import sys
from pathlib import Path

path = Path(sys.argv[1])
payload = json.loads(path.read_text(encoding="utf-8"))
payload["base"]["sha"] = "b" * 40
path.write_text(json.dumps(payload), encoding="utf-8")
PY

python3 - "$fixture_dir/pull-request.json" <<'PY'
import json
import sys
from pathlib import Path

path = Path(sys.argv[1])
payload = json.loads(path.read_text(encoding="utf-8"))
payload["merge_commit_sha"] = "d" * 40
path.write_text(json.dumps(payload), encoding="utf-8")
PY
if run_validation; then
  echo "stale PR merge was accepted" >&2
  exit 1
fi
python3 - "$fixture_dir/pull-request.json" <<'PY'
import json
import sys
from pathlib import Path

path = Path(sys.argv[1])
payload = json.loads(path.read_text(encoding="utf-8"))
payload["merge_commit_sha"] = "c" * 40
path.write_text(json.dumps(payload), encoding="utf-8")
PY

python3 - "$artifact_dir/pr-runtime-provenance.json" <<'PY'
import json
import sys
from pathlib import Path

Path(sys.argv[1]).write_text(json.dumps({
    "repository": "benhook1013/FireMUD",
    "prNumber": 42,
    "baseSha": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
    "headSha": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
    "mergeSha": "cccccccccccccccccccccccccccccccccccccccc",
    "imageTag": "pr-merge-cccccccccccccccccccccccccccccccccccccccc",
    "sourceRunId": 4242,
    "services": ["account-service", "backup-verifier"],
}), encoding="utf-8")
PY
if run_validation; then
  echo "malformed service provenance was accepted" >&2
  exit 1
fi
if [[ -e "$fixture_dir/registry-marker" ]]; then
  echo "rejected source reached a registry operation" >&2
  exit 1
fi

cat > "$fake_bin/docker" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
case "${1:-}" in
  image)
    [[ "${2:-}" == inspect && "${3:-}" == --format ]] || exit 2
    image="${5:-}"
    service="${image##*/}"
    service="${service%%:*}"
    if [[ "${PUBLISH_TARGET_MODE:-}" != later-existing && "$service" == account-service && -f "$PULL_STATE" ]]; then
      printf 'sha256:target-account-service\n'
    else
      printf 'sha256:source-%s\n' "$service"
    fi
    ;;
  manifest)
    [[ "${2:-}" == inspect ]] || exit 2
    image="${3:-}"
    service="${image##*/}"
    service="${service%%:*}"
    [[ "$service" == account-service ]]
    ;;
  pull)
    image="${2:-}"
    service="${image##*/}"
    service="${service%%:*}"
    if [[ "${PUBLISH_TARGET_MODE:-}" == later-existing && "$service" == social-groups-service ]]; then
      : > "$PULL_STATE"
    elif [[ "$service" == account-service ]]; then
      : > "$PULL_STATE"
    else
      exit 2
    fi
    ;;
  push)
    if [[ "${PUBLISH_TARGET_MODE:-}" == later-existing && "$*" == *"automation-scripting-service"* ]]; then
      exit 1
    fi
    printf '%s\n' "$*" >> "$REGISTRY_MARKER"
    exit 0
    ;;
  *)
    echo "unexpected docker command: $*" >&2
    exit 2
    ;;
esac
EOF
chmod +x "$fake_bin/docker"
cat > "$fake_bin/curl" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
if [[ "$*" == *"https://ghcr.io/token"* ]]; then
  printf '{"token":"mock-registry-token"}\n'
  exit 0
fi
if [[ -n "${CURL_STATUS:-}" ]]; then
  printf '%s\n' "$CURL_STATUS"
  exit 0
fi
image_url="${*: -1}"
if [[ "${PUBLISH_TARGET_MODE:-}" == later-existing && "$image_url" == *"/social-groups-service/manifests/"* ]]; then
  printf '200\n'
elif [[ "${PUBLISH_TARGET_MODE:-}" != later-existing && "$image_url" == *"/account-service/manifests/"* ]]; then
  printf '200\n'
else
  printf '404\n'
fi
EOF
chmod +x "$fake_bin/curl"
cat > "$fake_bin/sleep" <<'EOF'
#!/usr/bin/env bash
exit 0
EOF
chmod +x "$fake_bin/sleep"
rm -f "$fixture_dir/registry-marker" "$fixture_dir/pull-state"
if PR_RUNTIME_ARTIFACT_DIR="$artifact_dir" IMAGE_TAG="pr-merge-$merge_sha" \
   GHCR_USERNAME='test-user' GHCR_TOKEN='test-token' GITHUB_STEP_SUMMARY="$fixture_dir/summary" \
   PULL_STATE="$fixture_dir/pull-state" REGISTRY_MARKER="$fixture_dir/registry-marker" \
   PATH="$fake_bin:$PATH" bash "$publisher_script"; then
  echo "publisher accepted a mismatched pre-existing image tag" >&2
  exit 1
fi
if [[ -e "$fixture_dir/registry-marker" ]]; then
  echo "publisher pushed a missing tag before rejecting a mismatched existing tag" >&2
  exit 1
fi

rm -f "$fixture_dir/registry-marker" "$fixture_dir/pull-state"
if CURL_STATUS=503 PR_RUNTIME_ARTIFACT_DIR="$artifact_dir" IMAGE_TAG="pr-merge-$merge_sha" \
   GHCR_USERNAME='test-user' GHCR_TOKEN='test-token' GITHUB_STEP_SUMMARY="$fixture_dir/summary" \
   PULL_STATE="$fixture_dir/pull-state" REGISTRY_MARKER="$fixture_dir/registry-marker" \
   PATH="$fake_bin:$PATH" bash "$publisher_script"; then
  echo "publisher treated a registry 5xx as an absent immutable tag" >&2
  exit 1
fi
if [[ -e "$fixture_dir/registry-marker" ]]; then
  echo "publisher attempted a push after an unknown registry preflight failure" >&2
  exit 1
fi

rm -f "$fixture_dir/registry-marker" "$fixture_dir/pull-state" "$fixture_dir/summary"
if PUBLISH_TARGET_MODE=later-existing PR_RUNTIME_ARTIFACT_DIR="$artifact_dir" IMAGE_TAG="pr-merge-$merge_sha" \
   GHCR_USERNAME='test-user' GHCR_TOKEN='test-token' GITHUB_STEP_SUMMARY="$fixture_dir/summary" \
   PULL_STATE="$fixture_dir/pull-state" REGISTRY_MARKER="$fixture_dir/registry-marker" \
   PATH="$fake_bin:$PATH" bash "$publisher_script"; then
  echo "publisher accepted a failed push in the later-existing-service fixture" >&2
  exit 1
fi
python3 - "$fixture_dir/summary" <<'PY'
import sys
from pathlib import Path

summary = Path(sys.argv[1]).read_text(encoding="utf-8")
unpublished = summary.split("Unpublished fixed tags (not rechecked after the failed push):", 1)[1]
if "`social-groups-service`" in unpublished:
    raise SystemExit("already-available later service was incorrectly reported unpublished")
PY

cat > "$fixture_dir/gh" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
moved_sha='bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb'
if [[ "$*" == "api repos/benhook1013/FireMUD/compare/$HEAD_SHA...$moved_sha --jq .status" ]]; then
  case "$RUNTIME_HEAD_MODE" in
    rewritten) echo diverged ;;
    behind) echo behind ;;
    compare-failure) exit 1 ;;
    *) echo ahead ;;
  esac
  exit 0
fi
[[ "$*" == "api repos/benhook1013/FireMUD/git/ref/heads/$HEAD_BRANCH --jq .object.sha" ]] || exit 2
current_sha="$HEAD_SHA"
prior_reads="$(wc -l < "$RUNTIME_HEAD_READ_LOG")"
# One read per SHA tag (11), one before the first service's branch tags, then one
# right before each branch tag write.
if [[ "$RUNTIME_HEAD_MODE" == advance && "$prior_reads" -ge 12 ]] ||
   [[ "$RUNTIME_HEAD_MODE" == advance-before-latest && "$prior_reads" -ge 13 ]]; then
  alias_name=develop
  [[ "$RUNTIME_HEAD_MODE" != advance-before-latest ]] || alias_name=latest
  grep -Fxq "benhook1013/account-service/manifests/$alias_name" "$RUNTIME_MANIFEST_LOG"
  if [[ "$RUNTIME_TARGET_MODE" == alias-different ]]; then
    grep -Fxq "ghcr.io/benhook1013/account-service:$alias_name" "$RUNTIME_INSPECT_LOG"
  fi
  current_sha="$moved_sha"
fi
case "$RUNTIME_HEAD_MODE" in superseded|rewritten|behind|compare-failure) current_sha="$moved_sha" ;; esac
[[ "$current_sha" == "$HEAD_SHA" ]] || : > "$RUNTIME_HEAD_MOVED_MARKER"
printf '%s\n' "$current_sha" >> "$RUNTIME_HEAD_READ_LOG"
printf '%s\n' "$current_sha"
EOF
chmod +x "$fixture_dir/gh"
cat > "$fixture_dir/curl" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
if [[ "$*" == *"https://ghcr.io/token"* ]]; then
  for arg in "$@"; do
    if [[ "$arg" == scope=repository:*:pull ]]; then
      printf '%s\n' "$arg" >> "$RUNTIME_TOKEN_LOG"
    fi
  done
  printf '{"token":"mock-registry-token"}\n'
  exit 0
fi
if [[ "${*: -1}" == https://ghcr.io/v2/*/tags/list?n=1 ]]; then
  [[ "${RUNTIME_TARGET_MODE:-}" != denied-package ]] || exit 22
  repository="${*: -1}"
  repository="${repository#https://ghcr.io/v2/}"
  repository="${repository%/tags/list?n=1}"
  jq -n --arg name "$repository" '{name:$name,tags:[]}'
  exit 0
fi
[[ "$*" == *" --head "* ]]
image_url="${*: -1}"
printf '%s\n' "${image_url#https://ghcr.io/v2/}" >> "$RUNTIME_MANIFEST_LOG"
if [[ -n "${RUNTIME_CURL_STATUS:-}" ]]; then
  printf '%s\n' "$RUNTIME_CURL_STATUS"
  exit 0
fi
case "${RUNTIME_TARGET_MODE:-}" in
  missing|denied-package|candidate-moved|source-digest-mismatch|target-digest-mismatch|partial-retained-missing) printf '404\n' ;;
  matching|different|fixed-reuse|inspect-failure) printf '200\n' ;;
  alias-unreadable)
    if [[ "$image_url" == */manifests/"$HEAD_SHA" ]]; then
      printf '404\n'
    else
      printf '503\n'
    fi
    ;;
  alias-different)
    if [[ "$image_url" == */manifests/develop ]]; then
      printf '200\n'
    else
      printf '404\n'
    fi
    ;;
  preflight-retained-lost)
    target="benhook1013/account-service/manifests/$HEAD_SHA"
    if [[ "$image_url" == */"$target" && "$(grep -Fxc -- "$target" "$RUNTIME_MANIFEST_LOG")" == 1 ]]; then
      printf '200\n'
    else
      printf '404\n'
    fi
    ;;
  late-fixed-conflict)
    if [[ "$*" == *world-management-service/manifests/"$HEAD_SHA" ]]; then
      printf '200\n'
    else
      printf '404\n'
    fi
    ;;
  partial|partial-retained-drift)
    if [[ "$image_url" == */account-service/manifests/"$HEAD_SHA" ]]; then
      printf '200\n'
    else
      printf '404\n'
    fi
    ;;
  non404) printf '503\n' ;;
  *) echo "unexpected runtime target mode" >&2; exit 2 ;;
esac
EOF
chmod +x "$fixture_dir/curl"
cat > "$fixture_dir/docker" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
if [[ "${1:-}" == buildx && "${2:-}" == imagetools && "${3:-}" == inspect ]]; then
  image="${4:-}"
  service="${image##*/}"
  service="${service%%[@:]*}"
  tag="${image##*:}"
  printf '%s\n' "$image" >> "$RUNTIME_INSPECT_LOG"
  candidate="$(jq -er --arg service "$service" '.[$service]' "$RUNTIME_CANDIDATE_DIGESTS")"
  fixed="$(jq -er --arg service "$service" '.[$service]' "$RUNTIME_FIXED_DIGESTS")"
  mode="${RUNTIME_TARGET_MODE:-}"
  digest="$candidate"
  if [[ "$image" == *@sha256:* ]]; then
    digest="${image##*@}"
    [[ "$digest" == "$candidate" || "$digest" == "$fixed" ]] || exit 90
    if [[ "$mode" == source-digest-mismatch ]]; then digest="$fixed"; fi
  elif [[ "$tag" == candidate-* ]]; then
    if [[ "$mode" == fixed-reuse || "$mode" == partial && "$service" == account-service ]]; then
      echo "unexpected staged lookup for retained $service" >&2
      exit 91
    fi
    if [[ "$mode" == candidate-moved ]]; then digest="$fixed"; fi
  else
    if [[ "$mode" == alias-different && "$tag" == develop ]]; then digest="$fixed"; fi
    if [[ -f "$RUNTIME_REGISTRY_MARKER" ]]; then
      written="$(awk -v target="$image" '$6 == target { print $7 }' "$RUNTIME_REGISTRY_MARKER" | tail -n 1)"
      if [[ -n "$written" ]]; then digest="${written##*@}"; fi
    fi
    if [[ "$tag" == "$HEAD_SHA" ]]; then
      case "$mode" in
        different|late-fixed-conflict|target-digest-mismatch|fixed-reuse) digest="$fixed" ;;
        partial)
          if [[ "$service" == account-service ]]; then digest="$fixed"; fi
          ;;
      esac
    fi
  fi
  python3 - "$digest" "$mode" <<'PY_DIGEST'
import sys

digest, mode = sys.argv[1:]
print(f"Digest: {digest[:-1] if mode == 'inspect-short' else digest}")
if mode == "inspect-ambiguous":
    print(f"Digest: {digest}")
if mode == "inspect-nested":
    print(f"  Digest: {digest}")
print("manifest detail " * 8192)
PY_DIGEST
  if [[ "$mode" == inspect-failure ]]; then
    exit 42
  fi
  exit 0
fi
if [[ "${1:-}" == buildx && "${2:-}" == imagetools && "${3:-}" == create ]]; then
  [[ $# -eq 7 && "$4" == --prefer-index=false && "$5" == --tag && "$7" == *@sha256:* ]] || exit 2
  if [[ -f "$RUNTIME_HEAD_MOVED_MARKER" && ( "$6" == *:develop || "$6" == *:latest ) ]]; then
    echo "runtime fixture refused a mutable alias write after observed branch movement" >&2
    exit 99
  fi
  printf '%s\n' "$*" >> "$RUNTIME_REGISTRY_MARKER"
  exit 0
fi
echo "unexpected runtime docker command: $*" >&2
exit 2
EOF
chmod +x "$fixture_dir/docker"

python3 - "$artifact_dir/pr-runtime-services.txt" "$fixture_dir" <<'PY_RUNTIME_DIGESTS'
import hashlib
import json
from pathlib import Path
import sys

# The PR publication manifest also carries the independently published backup verifier.
services = [service for service in Path(sys.argv[1]).read_text().splitlines() if service != "backup-verifier"]
root = Path(sys.argv[2])
for mode in ("candidate", "fixed"):
    inventory = {service: "sha256:" + hashlib.sha256(f"{mode}:{service}".encode()).hexdigest() for service in services}
    if not len(set(inventory.values())) == len(services) == 11:
        raise SystemExit("runtime digest fixture must cover 11 distinct services")
    (root / f"{mode}-digests.json").write_text(json.dumps(inventory, separators=(",", ":"), sort_keys=True))
PY_RUNTIME_DIGESTS

runtime_common_env=(
  HEAD_SHA='aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa'
  HEAD_BRANCH='develop'
  CANDIDATE_TAG="candidate-${head_sha}-101-1"
  GITHUB_REPOSITORY='benhook1013/FireMUD'
  GH_TOKEN='test-token'
  GHCR_USERNAME='test-user'
  GHCR_TOKEN='test-token'
  RUNTIME_REGISTRY_MARKER="$fixture_dir/runtime-registry-marker"
  RUNTIME_HEAD_READ_LOG="$fixture_dir/runtime-head-reads"
  RUNTIME_HEAD_MOVED_MARKER="$fixture_dir/runtime-head-moved"
  RUNTIME_CANDIDATE_DIGESTS="$fixture_dir/candidate-digests.json"
  RUNTIME_FIXED_DIGESTS="$fixture_dir/fixed-digests.json"
  RUNTIME_TOKEN_LOG="$fixture_dir/runtime-token-log"
  RUNTIME_MANIFEST_LOG="$fixture_dir/runtime-manifest-log"
  RUNTIME_INSPECT_LOG="$fixture_dir/runtime-inspect-log"
  PATH="$fixture_dir:$PATH"
)
empty_fixed_map='{}'
run_runtime() {
  : > "$fixture_dir/runtime-head-reads"
  : > "$fixture_dir/runtime-token-log"
  : > "$fixture_dir/runtime-manifest-log"
  : > "$fixture_dir/runtime-inspect-log"
  rm -f "$fixture_dir/runtime-head-moved"
  (cd "$ROOT_DIR" && env "${runtime_common_env[@]}" RUNTIME_TARGET_MODE="$1" \
    RUNTIME_HEAD_MODE="${2:-unchanged}" RUNTIME_DIGESTS="${3:-$candidate_map}" \
    FIXED_RUNTIME_DIGESTS="${4-$empty_fixed_map}" HEAD_BRANCH="${5:-develop}" bash "$runtime_script")
}
pin_runtime() {
  : > "$fixture_dir/runtime-pin"
  : > "$fixture_dir/runtime-inspect-log"
  env "${runtime_common_env[@]}" RUNTIME_TARGET_MODE="$1" GITHUB_OUTPUT="$fixture_dir/runtime-pin" \
    FIXED_RUNTIME_DIGESTS="${2-$empty_fixed_map}" bash -euo pipefail -c 'source "$1"; pin_runtime_digests' bash "$RUNTIME_REGISTRY"
}
pin_runtime missing
candidate_map=$(sed -n 's/^runtime_digests=//p' "$fixture_dir/runtime-pin")
[[ "$candidate_map" == "$(<"$fixture_dir/candidate-digests.json")" ]]
candidate_digest="$(jq -er '."account-service"' <<<"$candidate_map")"

assert_runtime_aliases() {
  local digest_map="$1" retained="$2" branch="${3:-develop}"
  python3 - "$fixture_dir/runtime-registry-marker" "$head_sha" "$digest_map" "$retained" "$branch" <<'PY_ALIASES'
import json
from pathlib import Path
import sys

writes, head, digests, retained, branch = sys.argv[1:]
retained = json.loads(retained)
digests = json.loads(digests)
targets = [(service, head) for service in digests if service not in retained]
targets += [(service, tag) for service in digests for tag in ([branch, "latest"] if branch == "develop" else [branch])]
expected = [
    f"buildx imagetools create --prefer-index=false --tag ghcr.io/benhook1013/{service}:{tag} ghcr.io/benhook1013/{service}@{digests[service]}"
    for service, tag in targets
]
if Path(writes).read_text().splitlines() != expected:
    raise SystemExit("promotion write trace differs from the expected alias writes")
PY_ALIASES
}
expected_account='ghcr.io/benhook1013/account-service'

# A manifest 404 with no positive package read must leave immutable tags untouched.
rm -f "$fixture_dir/runtime-registry-marker"
if run_runtime denied-package; then
  echo "Protected publication treated unreadable package evidence as tag absence." >&2
  exit 1
fi
[[ ! -e "$fixture_dir/runtime-registry-marker" ]]

# A promotion-only retry can first discover a matching fixed tag during
# preflight even though the previous selection did not retain that service.
# A disappearance after that proof never authorizes reconstructing the tag.
if run_runtime preflight-retained-lost >"$fixture_dir/preflight-retained-lost.log" 2>&1; then
  echo "Protected promotion recreated a fixed tag first observed in preflight." >&2
  exit 1
fi
grep -Fq 'disappeared after smoke qualification' "$fixture_dir/preflight-retained-lost.log"
[[ "$(grep -Fxc -- "benhook1013/account-service/manifests/$head_sha" "$fixture_dir/runtime-manifest-log")" == 2 ]]
[[ ! -e "$fixture_dir/runtime-registry-marker" ]]

# Unchanged A remains eligible for immutable A, develop and latest publication.
rm -f "$fixture_dir/runtime-registry-marker"
run_runtime missing
assert_runtime_aliases "$candidate_map" '{}'
python3 - "$fixture_dir" "$head_sha" "$candidate_map" <<'PY_TOKEN_CACHE'
from collections import Counter
import json
from pathlib import Path
import sys

root, head, digest_map = sys.argv[1:]
paths = [f"benhook1013/{service}" for service in json.loads(digest_map)]
root = Path(root)
if Counter((root / "runtime-token-log").read_text().splitlines()) != Counter(
    f"scope=repository:{path}:pull" for path in paths
):
    raise SystemExit("registry token exchange must happen once per repository")
if Counter((root / "runtime-manifest-log").read_text().splitlines()) != Counter(
    f"{path}/manifests/{tag}" for path in paths for tag in [head, head, "develop", "latest"]
):
    raise SystemExit("registry manifest reads differ from the expected trace")
PY_TOKEN_CACHE
if grep -Fvxq "$head_sha" "$fixture_dir/runtime-head-reads"; then
  echo "unchanged-A publication observed an unexpected branch head" >&2
  exit 1
fi

# A staging tag that moves after pinning cannot change the tested or promoted bytes.
rm -f "$fixture_dir/runtime-registry-marker"
run_runtime candidate-moved
assert_runtime_aliases "$candidate_map" '{}'
if grep -Fq ':candidate-' "$fixture_dir/runtime-registry-marker"; then
  echo "runtime publisher wrote aliases from a mutable staging tag" >&2
  exit 1
fi

# Once develop moves past A, A still publishes its own SHA tags, but no branch
# tag is written after the move, whether it was missing or held other bytes. The
# sink logs every attempted write, so a missing production fence cannot hide.
assert_superseded_publication() {
  local target_mode="$1" head_mode="$2" expected_tags="$3" expected_reads="$4"
  rm -f "$fixture_dir/runtime-registry-marker"
  run_runtime "$target_mode" "$head_mode" >"$fixture_dir/runtime-head-movement.output"
  [[ -f "$fixture_dir/runtime-head-moved" ]]
  python3 - "$fixture_dir" "$head_sha" "$base_sha" "$candidate_map" "$expected_tags" "$expected_reads" <<'PY_SUPERSEDED'
import json
from pathlib import Path
import sys

root, head, moved, digests, first_tags, reads_at_head = sys.argv[1:]
root = Path(root)
digests = json.loads(digests)
targets = [(service, head) for service in digests] + [("account-service", tag) for tag in first_tags.split()]
expected = [
    f"buildx imagetools create --prefer-index=false --tag ghcr.io/benhook1013/{service}:{tag} ghcr.io/benhook1013/{service}@{digests[service]}"
    for service, tag in targets
]
if (root / "runtime-registry-marker").read_text().splitlines() != expected:
    raise SystemExit("superseded promotion must write every SHA tag and no branch tag after the move")
reads = (root / "runtime-head-reads").read_text().splitlines()
at_head = int(reads_at_head)
if reads[:at_head] != [head] * at_head or set(reads[at_head:]) != {moved}:
    raise SystemExit("branch movement fixture did not move the branch at the expected read")
PY_SUPERSEDED
}
assert_superseded_publication missing superseded '' 0
# A run that is already superseded doesn't depend on the branch tags at all.
assert_superseded_publication alias-unreadable superseded '' 0
assert_superseded_publication missing advance '' 12
assert_superseded_publication alias-different advance '' 12
# A later move must independently fence the latest tag.
assert_superseded_publication missing advance-before-latest develop 13

# An unreadable branch tag fails a current run, but only after its SHA set is complete.
rm -f "$fixture_dir/runtime-registry-marker"
if run_runtime alias-unreadable 2>"$fixture_dir/alias-unreadable.error"; then
  echo "runtime publisher accepted an unreadable branch tag" >&2
  exit 1
fi
grep -Fq 'Immutable target preflight failed for ghcr.io/benhook1013/account-service:develop' "$fixture_dir/alias-unreadable.error"
[[ "$(grep -Fc -- ":$head_sha ghcr.io/" "$fixture_dir/runtime-registry-marker")" == 11 ]]
[[ "$(wc -l < "$fixture_dir/runtime-registry-marker")" == 11 ]]

# A commit that is not in the branch's history, or whose position cannot be read,
# publishes nothing at all.
for head_mode in rewritten behind compare-failure; do
  rm -f "$fixture_dir/runtime-registry-marker"
  if run_runtime missing "$head_mode" >"$fixture_dir/runtime-head-movement.output" \
    2>"$fixture_dir/runtime-head-movement.error"; then
    echo "runtime publisher accepted a commit outside the branch history ($head_mode)" >&2
    exit 1
  fi
  [[ ! -e "$fixture_dir/runtime-registry-marker" ]]
  [[ "$head_mode" == compare-failure ]] ||
    grep -Fq "Refusing canonical runtime publication: ${head_sha} is not in the history of develop at ${base_sha}." \
      "$fixture_dir/runtime-head-movement.error"
done

rm -f "$fixture_dir/runtime-registry-marker"
run_runtime matching
if [[ -e "$fixture_dir/runtime-registry-marker" ]]; then
  echo "runtime publisher overwrote matching existing aliases" >&2
  exit 1
fi

rm -f "$fixture_dir/runtime-registry-marker"
if run_runtime different; then
  echo "runtime publisher accepted a differing immutable SHA tag" >&2
  exit 1
fi
if [[ -e "$fixture_dir/runtime-registry-marker" ]]; then
  echo "runtime publisher overwrote a differing immutable SHA tag" >&2
  exit 1
fi

rm -f "$fixture_dir/runtime-registry-marker"
if run_runtime late-fixed-conflict; then
  echo "runtime publisher accepted a differing fixed tag on the last service" >&2
  exit 1
fi
[[ ! -e "$fixture_dir/runtime-registry-marker" ]]

# The branch must smoke a complete fixed digest set and keep using exactly those
# bytes even when the branch's own staging tag points to a different candidate.
select_runtime() {
  : > "$fixture_dir/runtime-selection"
  env "${runtime_common_env[@]}" RUNTIME_TARGET_MODE="$1" GITHUB_OUTPUT="$fixture_dir/runtime-selection" \
    bash -euo pipefail -c 'source "$1"; select_existing_fixed_digests' bash "$RUNTIME_REGISTRY"
}
select_runtime late-fixed-conflict
expected_late_fixed="$(jq -cS 'with_entries(select(.key == "world-management-service"))' "$fixture_dir/fixed-digests.json")"
[[ "$(sed -n 's/^fixed_digests=//p' "$fixture_dir/runtime-selection")" == "$expected_late_fixed" ]]

# A main failed-jobs rerun retains its original selection/pin outputs,
# even if develop published the fixed SHA in the meantime.
select_runtime missing
[[ "$(sed -n 's/^fixed_digests=//p' "$fixture_dir/runtime-selection")" == "$empty_fixed_map" ]]
rm -f "$fixture_dir/runtime-registry-marker"
if run_runtime fixed-reuse unchanged "$candidate_map" "$empty_fixed_map" main 2>"$fixture_dir/stale-fixed.error"; then
  echo "Protected main promotion accepted a fixed set different from the smoke-tested set." >&2
  exit 1
fi
grep -Fq 'existing digest' "$fixture_dir/stale-fixed.error"
grep -Fq 'use Re-run all jobs to reselect and smoke-test the entire set before promotion' "$fixture_dir/stale-fixed.error"
[[ ! -e "$fixture_dir/runtime-registry-marker" ]]

# A fresh full rerun reselects and qualifies the retained digest set.
select_runtime fixed-reuse
fixed_map="$(sed -n 's/^fixed_digests=//p' "$fixture_dir/runtime-selection")"
[[ "$fixed_map" == "$(<"$fixture_dir/fixed-digests.json")" ]]
[[ "$(sed -n 's/^missing_services=//p' "$fixture_dir/runtime-selection")" == '[]' ]]
pin_runtime fixed-reuse "$fixed_map"
[[ $(< "$fixture_dir/runtime-pin") == "runtime_digests=$fixed_map" ]]
[[ ! -s "$fixture_dir/runtime-inspect-log" ]]
run_runtime fixed-reuse unchanged "$fixed_map" "$fixed_map"
assert_runtime_aliases "$fixed_map" "$fixed_map"
rm -f "$fixture_dir/runtime-registry-marker"
run_runtime fixed-reuse unchanged "$fixed_map" "$fixed_map" main
assert_runtime_aliases "$fixed_map" "$fixed_map" main
rm -f "$fixture_dir/runtime-registry-marker"
if run_runtime fixed-reuse unchanged "$(jq -c --arg digest "$candidate_digest" '."account-service" = $digest' <<<"$fixed_map")" "$fixed_map"; then
  echo "runtime publisher accepted a smoke set differing from a retained fixed digest" >&2
  exit 1
fi
[[ ! -e "$fixture_dir/runtime-registry-marker" ]]

# Continue a partial set with one fixed member and only its missing staged members.
select_runtime partial
partial_map="$(sed -n 's/^fixed_digests=//p' "$fixture_dir/runtime-selection")"
[[ "$partial_map" == "$(jq -cS 'with_entries(select(.key == "account-service"))' <<<"$fixed_map")" ]]
missing_services="$(sed -n 's/^missing_services=//p' "$fixture_dir/runtime-selection")"
[[ "$missing_services" == "$(jq -c 'keys - ["account-service"]' <<<"$candidate_map")" ]]
pin_runtime partial "$partial_map"
mixed_map="$(sed -n 's/^runtime_digests=//p' "$fixture_dir/runtime-pin")"
[[ "$mixed_map" == "$(jq -cS --argjson fixed "$partial_map" '. + $fixed' <<<"$candidate_map")" ]]
mapfile -t staged_lookups < "$fixture_dir/runtime-inspect-log"
mapfile -t expected_lookups < <(jq -r --arg tag "candidate-${head_sha}-101-1" '.[] | "ghcr.io/benhook1013/\(.):\($tag)"' <<<"$missing_services")
diff -u <(printf '%s\n' "${expected_lookups[@]}") <(printf '%s\n' "${staged_lookups[@]}")
run_runtime partial unchanged "$mixed_map" "$partial_map"
assert_runtime_aliases "$mixed_map" "$partial_map"
rm -f "$fixture_dir/runtime-registry-marker"
for mode in partial-retained-missing partial-retained-drift; do
  if run_runtime "$mode" unchanged "$mixed_map" "$partial_map" 2>"$fixture_dir/runtime-retained-error"; then
    echo "runtime publisher accepted missing or changed retained fixed evidence ($mode)" >&2
    exit 1
  fi
  [[ ! -e "$fixture_dir/runtime-registry-marker" ]]
  if [[ "$mode" == partial-retained-missing ]]; then
    grep -Fq 'disappeared after smoke qualification' "$fixture_dir/runtime-retained-error"
  else
    grep -Fq 'Refusing to overwrite fixed runtime tag' "$fixture_dir/runtime-retained-error"
  fi
done

for mode in inspect-short inspect-ambiguous; do
  if pin_runtime "$mode" '{}' 2>"$fixture_dir/runtime-digest-error"; then
    echo "runtime digest reader accepted malformed top-level digest metadata ($mode)" >&2
    exit 1
  fi
  [[ ! -s "$fixture_dir/runtime-pin" ]]
  grep -Fq 'malformed or ambiguous digest metadata' "$fixture_dir/runtime-digest-error"
done
pin_runtime inspect-nested '{}'
[[ $(< "$fixture_dir/runtime-pin") == "runtime_digests=$candidate_map" ]]

if run_runtime source-digest-mismatch; then
  echo "runtime publisher accepted a source digest mismatch before writing tags" >&2
  exit 1
fi
[[ ! -e "$fixture_dir/runtime-registry-marker" ]]

if run_runtime target-digest-mismatch 2>"$fixture_dir/runtime-target-digest-error"; then
  echo "runtime publisher accepted a stored digest mismatch after the alias write" >&2
  exit 1
fi
fixed_account_digest="$(jq -er '."account-service"' "$fixture_dir/fixed-digests.json")"
expected_mismatch="Promoted runtime tag ${expected_account}:${head_sha} does not match candidate digest ${candidate_digest} (got ${fixed_account_digest})."
if ! grep -Fxq "$expected_mismatch" "$fixture_dir/runtime-target-digest-error"; then
  echo "runtime post-write mismatch diagnostic did not match: $expected_mismatch" >&2
  cat "$fixture_dir/runtime-target-digest-error" >&2
  exit 1
fi
expected_fixed_write="buildx imagetools create --prefer-index=false --tag ${expected_account}:${head_sha} ${expected_account}@${candidate_digest}"
if [[ "$(<"$fixture_dir/runtime-registry-marker")" != "$expected_fixed_write" ]]; then
  echo "runtime fixture did not record the exact validated fixed-tag write: $expected_fixed_write" >&2
  cat "$fixture_dir/runtime-registry-marker" >&2
  exit 1
fi
fixed_target="${expected_account}:${head_sha}"
if ! grep -Fxq "benhook1013/account-service/manifests/${head_sha}" "$fixture_dir/runtime-manifest-log"; then
  echo "runtime publisher did not preflight the fixed target: $fixed_target" >&2
  cat "$fixture_dir/runtime-manifest-log" >&2
  exit 1
fi
if [[ "$(tail -n 1 "$fixture_dir/runtime-inspect-log")" != "$fixed_target" ]]; then
  echo "runtime publisher did not reread the exact fixed target after writing: $fixed_target" >&2
  cat "$fixture_dir/runtime-inspect-log" >&2
  exit 1
fi

rm -f "$fixture_dir/runtime-registry-marker"
inspect_status=0
if run_runtime inspect-failure >"$fixture_dir/inspect-failure-output" 2>"$fixture_dir/inspect-failure-error"; then
  echo "runtime publisher accepted an imagetools inspection with a nonzero exit" >&2
  exit 1
else
  inspect_status=$?
fi
if [[ "$inspect_status" -ne 42 ]]; then
  echo "runtime publisher changed the imagetools inspection exit status (expected 42, got $inspect_status)" >&2
  exit 1
fi
grep -Fq 'imagetools exit 42' "$fixture_dir/inspect-failure-error"
if [[ -e "$fixture_dir/runtime-registry-marker" ]]; then
  echo "runtime publisher created an alias after imagetools inspection failed" >&2
  exit 1
fi

rm -f "$fixture_dir/runtime-registry-marker"
if run_runtime non404; then
  echo "runtime publisher treated a registry failure as an absent tag" >&2
  exit 1
fi
if [[ -e "$fixture_dir/runtime-registry-marker" ]]; then
  echo "runtime publisher published after an unknown registry preflight failure" >&2
  exit 1
fi

# Docs-only scope may skip smoke only for a merge whose ordered parents are the
# event base and head, read from the exact base...merge comparison.
python3 -c 'import json, sys, yaml
steps = yaml.safe_load(open(sys.argv[1]))["jobs"]["changes"]["steps"]
print(json.dumps(next(s for s in steps if s.get("id") == "compute")["with"]["script"]))' \
  "$RUNTIME_WORKFLOW" >"$fixture_dir/changes-compute.json"
node - "$fixture_dir/changes-compute.json" <<'NODE'
const assert = require("node:assert/strict");
const fs = require("node:fs");
const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;
const compute = new AsyncFunction("github", "context", "core", JSON.parse(fs.readFileSync(process.argv[2], "utf8")));
const [base, head, merge] = ["b", "c", "d"].map(c => c.repeat(40));
async function smokeFull(parents, baseRef = "develop", labels = []) {
  const outputs = {};
  const github = {request: async (route, args) => {
    if (route.includes("/compare/")) {
      assert.equal(args.basehead, `${base}...${merge}`);
      return {data: {status: "ahead", base_commit: {sha: base}, merge_base_commit: {sha: base}, files: [{filename: "docs/notes.md"}]}};
    }
    assert.equal(args.ref, merge);
    return {data: {parents: parents.map(sha => ({sha}))}};
  }};
  await compute(github, {eventName: "pull_request", repo: {owner: "o", repo: "r"}, sha: merge,
    payload: {pull_request: {number: 7, base: {sha: base, ref: baseRef}, head: {sha: head}, labels}}},
    {setOutput: (k, v) => { outputs[k] = v; }, warning() {}});
  return outputs.run_smoke_full;
}
(async () => {
  assert.equal(await smokeFull([base, head]), "false", "an exact docs-only merge skips smoke");
  assert.equal(await smokeFull(["e".repeat(40), head]), "held", "a stale event merge still needs smoke at review close");
  assert.equal(await smokeFull(["e".repeat(40), head], "main"), "true", "a stale event merge into main runs smoke");
  assert.equal(await smokeFull(["e".repeat(40), head], "feature/parent"), "false", "a stacked PR needs no smoke");
  assert.equal(await smokeFull(["e".repeat(40), head], "feature/parent", [{name: "preview:priority"}]), "true",
    "a preview:priority stacked PR keeps smoke for its preview");
  // Non-PR events report full scope so later jobs are never skipped by a skipped detector.
  const pushOutputs = {};
  await compute({}, {eventName: "workflow_run", repo: {owner: "o", repo: "r"}, payload: {}},
    {setOutput: (k, v) => { pushOutputs[k] = v; }, warning() {}});
  assert.equal(pushOutputs.run_smoke_full, "true");
})().catch(error => { console.error(error); process.exitCode = 1; });
NODE

node --test "$ROOT_DIR/dev-tools/tests/runtime-image-cancel.test.cjs" "$ROOT_DIR/dev-tools/tests/runtime-image-prior-smoke.test.cjs"

echo 'PR runtime image publication contract checks passed (live GitHub and registry operations are not run)'
