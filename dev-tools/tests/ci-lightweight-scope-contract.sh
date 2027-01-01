#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
CI_WORKFLOW="$ROOT_DIR/.github/workflows/ci.yml"
SECURITY_WORKFLOW="$ROOT_DIR/.github/workflows/security.yml"
PREVIEW_WORKFLOW="$ROOT_DIR/.github/workflows/preview.yml"
ZAP_WORKFLOW="$ROOT_DIR/.github/workflows/zap-baseline.yml"
CLASSIFIER="$ROOT_DIR/.github/scripts/classify-change-scope.cjs"
MODULE_CHECK_WRAPPER="$ROOT_DIR/.github/scripts/run-gradle-module-checks.sh"

node --test "$ROOT_DIR/.github/scripts/classify-change-scope.test.cjs" "$ROOT_DIR/.github/scripts/develop-push-reuse.test.cjs"

GITHUB_WORKSPACE="$ROOT_DIR" node - "$CI_WORKFLOW" "$CLASSIFIER" <<'JS_SCOPE'
const assert = require("node:assert/strict");
const {execFileSync} = require("node:child_process");
const workflow = JSON.parse(execFileSync("python3", ["-c",
  "import json,sys,yaml; print(json.dumps(yaml.safe_load(open(sys.argv[1]))))",
  process.argv[2]], {encoding: "utf8"}));
const compute = workflow.jobs.changes.steps.find(step => step.id === "compute").with.script;
const classifier = require(process.argv[3]);
const {ALL_MODULES, BOOTABLE_MODULES, classifyChangeScope} = classifier;
const expectedClassifierPath = `${process.env.GITHUB_WORKSPACE}/.github/scripts/classify-change-scope.cjs`;
assert.equal(process.argv[3], expectedClassifierPath, "test classifier must be the exact required workflow import");
const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;
const execute = new AsyncFunction("require", "github", "context", "core", compute);
(async () => {
  for (const [available, modules, compatible, classifierRunsAll = false] of [
    [false, undefined, false],
    [true, undefined, false],
    [true, ALL_MODULES.filter(module => module !== "recovery-controller-service"), false],
    [true, ALL_MODULES.filter(module => module !== "common-redis-contracts"), false],
    [true, ALL_MODULES, true],
    [true, ALL_MODULES, true, true],
  ]) {
    const outputs = {};
    const githubClient = {};
    const eventContext = {};
    await execute(name => {
      if (name === "node:fs") return {existsSync: () => available};
      assert.equal(name, expectedClassifierPath, "workflow must not import an unexpected module");
      return {
        ALL_MODULES: modules,
        classifyGithubChangeScope: async (githubArgument, contextArgument) => {
          assert.equal(githubArgument, githubClient);
          assert.equal(contextArgument, eventContext);
          return {
            runAll: classifierRunsAll,
            affectedModules: classifierRunsAll ? ALL_MODULES : [],
            bootableModules: classifierRunsAll ? [...BOOTABLE_MODULES] : [],
            affectedServices: [], lightweightOnly: true,
          };
        },
      };
    }, githubClient, eventContext, {setOutput: (name, value) => outputs[name] = value, warning() {}});
    const fullValidation = !compatible || classifierRunsAll;
    assert.equal(outputs.run_all, String(fullValidation));
    assert.equal(outputs.lightweight_only, String(!fullValidation));
    assert.deepEqual(JSON.parse(outputs.affected_modules), fullValidation ? ALL_MODULES : []);
    assert.deepEqual(JSON.parse(outputs.bootable_modules),
      fullValidation ? [...BOOTABLE_MODULES] : []);
    if (fullValidation) {
      const otherModuleRows = JSON.parse(outputs.other_module_check_matrix);
      for (const module of ["recovery-controller-service", "common-redis-contracts"]) {
        assert.equal(otherModuleRows.filter(row => row.module === module && row.partition === "full").length, 1,
          `fallback matrix must schedule exactly one full check for ${module}`);
      }
    }
  }
  const repo = {owner: "example", repo: "FireMUD"};
  const base = "b".repeat(40);
  const head = "a".repeat(40);
  const otherCommit = "c".repeat(40);
  const merge = "d".repeat(40);
  async function runPullRequest({entries, scopeClassifier = classifier, count = entries.length,
    response = {}, eventHead = head, eventBase = base, compareError = false,
    checkout = {sha: merge, parents: [{sha: base}, {sha: head}]},
    expectCheckout = true, expectCompare = expectCheckout,
    baseRef = undefined, headRepo = undefined, labels = [], liveBaseRef = baseRef, pullError = false,
    pullCalls = []}) {
    const outputs = {};
    const calls = [];
    const githubClient = {
      rest: {pulls: {
        async get(options) {
          pullCalls.push(options.pull_number);
          if (pullError) throw new Error("pull lookup refused");
          return {data: {base: {ref: liveBaseRef}, labels: labels.map(name => ({name}))}};
        },
      }, repos: {
        async getCommit(options) {
          calls.push(options);
          return {data: checkout};
        },
        async compareCommitsWithBasehead(options) {
          calls.push(options);
          if (compareError) throw new Error("immutable comparison temporarily unavailable");
          return {data: {
            status: "ahead", base_commit: {sha: base}, merge_base_commit: {sha: base},
            files: entries.map(entry => ({status: "modified", ...entry})),
            ...response,
          }};
        },
      }},
    };
    const eventContext = {eventName: "pull_request", repo, sha: merge,
      payload: {repository: {full_name: "example/FireMUD"}, pull_request: {number: 42, changed_files: count,
        head: {sha: eventHead, ...(headRepo ? {repo: {full_name: headRepo}} : {})},
        base: {sha: eventBase, ...(baseRef ? {ref: baseRef} : {})}}}};
    await execute(name => {
      if (name === "node:fs") return {existsSync: () => true};
      assert.equal(name, expectedClassifierPath);
      return scopeClassifier;
    }, githubClient, eventContext,
    {setOutput: (name, value) => outputs[name] = value, warning() {}, notice() {}});
    assert.deepEqual(calls, [
      ...(expectCheckout ? [{...repo, ref: merge}] : []),
      ...(expectCompare ? [{...repo, basehead: base + "..." + head, per_page: 100}] : []),
    ], "classification must prove the exact checkout before reading the event comparison");
    return outputs;
  }
  function assertModuleScope(outputs, runAll, lightweightOnly, modules, bootableModules) {
    assert.equal(outputs.run_all, String(runAll));
    assert.equal(outputs.lightweight_only, String(lightweightOnly));
    assert.deepEqual(JSON.parse(outputs.affected_modules), modules);
    assert.deepEqual(JSON.parse(outputs.bootable_modules), bootableModules);
  }
  for (const [filename, runAll, lightweightOnly, expectedModules, expectedBootableModules] of [
    ["services/account-service/README.md", false, true, [], []],
    ["services/account-service/src/main/java/Example.java", false, false, ["account-service"], ["account-service"]],
    ["services/new-service/README.md", true, false, ALL_MODULES, [...BOOTABLE_MODULES]],
  ]) {
    const outputs = await runPullRequest({entries: [{filename}]});
    assertModuleScope(outputs, runAll, lightweightOnly, expectedModules, expectedBootableModules);
  }
  // Stacked PRs: quick checks (compile only) unless full-ci is on the live PR,
  // the live base moved, the lookup fails, or nothing compiles.
  const javaFile = [{filename: "services/account-service/src/main/java/Example.java"}];
  const stacked = {entries: javaFile, baseRef: "claude/parent", headRepo: "example/FireMUD"};
  {
    const pullCalls = [];
    const outputs = await runPullRequest({...stacked, pullCalls});
    assert.deepEqual(pullCalls, [42]);
    assert.equal(outputs.quick_checks, "true");
    assert.deepEqual(JSON.parse(outputs.quick_compile_modules), ["account-service"]);
    assert.deepEqual(JSON.parse(outputs.affected_modules), []);
    for (const name of ["module_check_matrix", "other_module_check_matrix", "account_module_check_matrix",
      "game_session_module_check_matrix", "world_module_check_matrix"]) {
      assert.deepEqual(JSON.parse(outputs[name]), [], `${name} must be empty on quick checks`);
    }
  }
  for (const variant of [
    {labels: ["full-ci"]},
    {liveBaseRef: "develop"},
    {pullError: true},
    {headRepo: "fork/FireMUD"},
    {baseRef: "develop"},
    {baseRef: "main"},
  ]) {
    const outputs = await runPullRequest({...stacked, ...variant});
    assert.equal(outputs.quick_checks, "false", JSON.stringify(variant));
    assert.deepEqual(JSON.parse(outputs.quick_compile_modules), []);
    assert.deepEqual(JSON.parse(outputs.affected_modules), ["account-service"], JSON.stringify(variant));
    assert.equal(JSON.parse(outputs.account_module_check_matrix).length, 4);
  }
  {
    const pullCalls = [];
    await runPullRequest({...stacked, baseRef: "develop", pullCalls});
    assert.deepEqual(pullCalls, [], "PRs into develop must not read the live PR for quick checks");
    // A failed comparison falls back to the complete scope, which keeps every module test.
    const fallback = await runPullRequest({...stacked, compareError: true});
    assert.equal(fallback.quick_checks, "false", "a stacked PR without a verified scope must not get quick checks");
    assert.deepEqual(JSON.parse(fallback.quick_compile_modules), []);
    assert.deepEqual(JSON.parse(fallback.affected_modules), ALL_MODULES);
    const docs = await runPullRequest({...stacked, entries: [{filename: "services/account-service/README.md"}]});
    assert.equal(docs.quick_checks, "false");
    assert.equal(docs.lightweight_only, "true");
  }
  const legacyClassifier = {
    ALL_MODULES: ALL_MODULES.filter(module => module !== "recovery-controller-service"),
    classifyChangeScope() {
      return {runAll: false, affectedServices: [], lightweightOnly: true,
        docsChanged: true, frontendChanged: false, pythonChanged: false,
        validationPythonChanged: false, designDocsChanged: false, postgresRuntimeProofChanged: false};
    },
  };
  for (const [entries, qualified, expectsPython = false, expectsDesignDocs = false,
    expectsPostgresProof = !qualified] of [
    [[{filename: "design/README.md"}], true, false, true],
    [[{filename: "README.md"}], true],
    [[{filename: "services/account-service/README.md"}], true],
    [[{filename: "AGENTS.md"}], true],
    [[{filename: "DEVELOPER_SETUP.md"}], true],
    [[{filename: "NOTICE.template.md"}], true],
    [[{filename: "services/account-service/src/main/resources/runtime.md"}], false],
    [[{filename: "DEVELOPER_SETUP.md", status: "renamed",
      previous_filename: "services/account-service/src/main/resources/guide.md"}], false],
    [[{filename: "README.md", status: "renamed", previous_filename: "design/guide.md"}], true, false, true],
    [[{filename: "dev-tools/validation/check-flyway-versions.py"}], true, true],
    [[{filename: "dev-tools/validation/test_validate_preview_artifact.py"}], true, true, false, true],
    [[{filename: "dev-tools/validation/another_test.py", status: "renamed",
      previous_filename: "dev-tools/validation/test_validate_preview_artifact.py"}], true, true, false, true],
    [[{filename: "dev-tools/validation/gradle-run-supervisor.py"}], false],
    [[{filename: "dev-tools/validation/heavy-job-runner.sh"}], false],
    [[{filename: "services/account-service/src/main/java/Example.java"}], false],
    [[{filename: "services/recovery-controller-service/src/main/java/Example.java"}], false],
    [[{filename: "README.md", status: "renamed", previous_filename: "services/new-service/Main.java"}], false],
    [[{filename: "services/new-service/README.md"}], false],
    [[{filename: "design/README.md", previous_filename: "services/new-service/Main.java"}], false],
    [[{filename: "design/../services/Main.md"}], false],
    [[{filename: "design/README.md", previous_filename: "docs/old.md"}], true, false, true],
  ]) {
    const outputs = await runPullRequest({entries, scopeClassifier: legacyClassifier});
    assertModuleScope(outputs, !qualified, qualified, qualified ? [] : ALL_MODULES,
      qualified ? [] : [...BOOTABLE_MODULES]);
    assert.equal(outputs.validation_python_changed, String(!qualified || expectsPython));
    assert.equal(outputs.python_changed, String(!qualified || expectsPython));
    assert.equal(outputs.design_docs_changed, String(!qualified || expectsDesignDocs));
    assert.equal(outputs.postgres_runtime_proof_changed, String(expectsPostgresProof),
      "PostgreSQL proof must follow the exact path set and default to on without verified scope");
  }
  const legacyMarkdown = await runPullRequest({entries: [{filename: "README.md"}], scopeClassifier: legacyClassifier});
  assert.equal(legacyMarkdown.docs_changed, "true",
    "legacy lightweight Markdown classification must preserve docs_changed");
  for (const scopeClassifier of [classifier, legacyClassifier]) {
    const docs = [{filename: "design/README.md"}];
    const diverged = await runPullRequest({entries: docs, scopeClassifier,
      response: {status: "diverged", merge_base_commit: {sha: otherCommit}}});
    assertModuleScope(diverged, true, false, ALL_MODULES, [...BOOTABLE_MODULES]);
    assert.equal(diverged.postgres_runtime_proof_changed, "true",
      "a diverged PR's old source path does not establish the merge checkout's scope");
    for (const changes of [
      {compareError: true},
      {eventHead: null, eventBase: base, expectCheckout: false},
      {eventHead: undefined, eventBase: "invalid", expectCheckout: false},
      {count: 300, expectCheckout: false},
      {checkout: {sha: merge, parents: [{sha: otherCommit}, {sha: head}]}, expectCompare: false},
      {checkout: {sha: merge, parents: [{sha: head}, {sha: base}]}, expectCompare: false},
      {checkout: {sha: otherCommit, parents: [{sha: base}, {sha: head}]}, expectCompare: false},
      {count: 2},
      {entries: [...docs, ...docs]},
      {entries: [{...docs[0], status: "renamed"}]},
      {response: {status: "behind"}},
      {response: {base_commit: {sha: otherCommit}}},
      {response: {merge_base_commit: {sha: otherCommit}}},
      {response: {status: "diverged", merge_base_commit: {sha: head}}},
      {response: {merge_base_commit: null}},
    ]) {
      const outputs = await runPullRequest({entries: docs, scopeClassifier, ...changes});
      assertModuleScope(outputs, true, false, ALL_MODULES, [...BOOTABLE_MODULES]);
      for (const gate of ["docs_changed", "frontend_changed", "python_changed", "design_docs_changed",
        "validation_python_changed", "postgres_runtime_proof_changed"]) {
        assert.equal(outputs[gate], "true", gate + " must run without verified scope");
      }
    }
  }
  const shared = classifyChangeScope(["services/common-redis-contracts/src/main/java/Example.java"]);
  assert.deepEqual(shared.affectedModules, ALL_MODULES);
  assert.ok(!shared.bootableModules.includes("common-redis-contracts"));
})().catch(error => { console.error(error); process.exitCode = 1; });
JS_SCOPE

require_contains() {
  local path="$1"
  local expected="$2"
  if ! grep -Fq -- "$expected" "$path"; then
    echo "$path: missing lightweight-scope contract: $expected" >&2
    exit 1
  fi
}

for expected in \
  'function isDocumentation(file)' \
  'function isValidationPython(file)' \
  'function isValidationTooling(file)' \
  'function isRuntimeAuthority(file)' \
  '.node-version' \
  '.python-version'; do
  require_contains "$CLASSIFIER" "$expected"
done

# shellcheck disable=SC2016 # These expected strings intentionally match literal shell source.
for expected in \
  'declare -a PREPARE_TASKS=(":${MODULE}:testClasses")' \
  'PREPARE_TASKS+=(":${MODULE}:${task_name}Classes")' \
  'CHECK_ARGS+=("-PslowServiceCiPartitionModule=$MODULE" "-PslowServiceCiPartition=$PARTITION")' \
  'Account: 1-4; Game Session: 1-4; World: 1-2' \
  'bash "$ROOT_DIR/dev-tools/validation/run-gradle-with-dependency-recovery.sh"'; do
  require_contains "$MODULE_CHECK_WRAPPER" "$expected"
done

python3 - "$MODULE_CHECK_WRAPPER" "$ROOT_DIR" <<'PY'
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile

runner = Path(sys.argv[1])
root = Path(sys.argv[2])
real_python = sys.executable

with tempfile.TemporaryDirectory(prefix="module-check-entrypoint-") as temporary:
    temporary_path = Path(temporary)
    fake_bin = temporary_path / "bin"
    fake_bin.mkdir()
    log_path = temporary_path / "invocations.jsonl"
    stub = f"""#!{real_python}
import json
import os
from pathlib import Path
import sys
with open(os.environ["MODULE_CHECK_STUB_LOG"], "a", encoding="utf-8") as log:
    log.write(json.dumps({{"tool": Path(sys.argv[0]).name, "args": sys.argv[1:]}}) + "\\n")
raise SystemExit(0)
"""
    for tool in ("bash", "python3"):
        path = fake_bin / tool
        path.write_text(stub, encoding="utf-8")
        path.chmod(0o755)

    environment = os.environ.copy()
    environment["PATH"] = f"{fake_bin}{os.pathsep}{environment.get('PATH', '')}"
    environment["MODULE_CHECK_STUB_LOG"] = str(log_path)
    environment["RUNNER_TEMP"] = temporary
    environment["TMPDIR"] = temporary
    environment["GITHUB_SHA"] = "a" * 40
    environment["GITHUB_RUN_ID"] = "70"
    environment["GITHUB_RUN_ATTEMPT"] = "1"

    def invoke(module, partition):
        log_path.write_text("", encoding="utf-8")
        result = subprocess.run(
            ["/bin/bash", str(runner), module, partition],
            cwd=root,
            env=environment,
            capture_output=True,
            text=True,
            check=False,
        )
        entries = [
            json.loads(line)
            for line in log_path.read_text(encoding="utf-8").splitlines()
        ]
        return result, entries

    partitioned_cases = [
        ("account-service", str(partition)) for partition in range(1, 5)
    ] + [
        ("game-session-service", str(partition)) for partition in range(1, 5)
    ] + [("world-management-service", str(partition)) for partition in range(1, 3)]
    for module, partition in partitioned_cases:
        result, entries = invoke(module, partition)
        if result.returncode != 0:
            raise SystemExit(
                f"module check entrypoint rejected {module}/{partition}: {result.stderr}"
            )
        bash_calls = [entry["args"] for entry in entries if entry["tool"] == "bash"]
        python_calls = [entry["args"] for entry in entries if entry["tool"] == "python3"]
        if len(bash_calls) != 2:
            raise SystemExit(f"{module}/{partition} did not reach prepare and full-check wrappers")
        prepare, check = bash_calls
        wrapper = str(root / "dev-tools/validation/run-gradle-with-dependency-recovery.sh")
        if prepare[0] != wrapper or ":" + module + ":testClasses" not in prepare:
            raise SystemExit(f"{module}/{partition} did not prepare the module test classes")
        if "--max-workers=2" not in prepare:
            raise SystemExit(f"{module}/{partition} changed the two-worker preparation setting")
        if prepare.count("--profile") != 1:
            raise SystemExit(f"{module}/{partition} did not profile test-class preparation")
        expected_selector = [
            str(root / "dev-tools/validation/slow_service_ci_test_partition.py"),
            "plan", "--module", module, "--partition", partition,
        ]
        selectors = [call for call in python_calls if call[:2] == expected_selector[:2]]
        if len(selectors) != 1 or selectors[0][:6] != expected_selector:
            raise SystemExit(f"{module}/{partition} did not create its matching whole-class selector")
        expected_check_properties = [
            f"-PslowServiceCiPartitionModule={module}",
            f"-PslowServiceCiPartition={partition}",
        ]
        if check[0] != wrapper or f":{module}:check" not in check:
            raise SystemExit(f"{module}/{partition} did not reach the complete module check")
        if "-PfullCheck" not in check or any(value not in check for value in expected_check_properties):
            raise SystemExit(f"{module}/{partition} lost its full-check selector arguments")
        exclusions = [check[i + 1] for i, arg in enumerate(check) if arg == "-x"]
        expected_exclusions = set()
        if partition != "1":
            suffixes = {"Main", "Test", "IntegrationTest"}
            if module in ("account-service", "game-session-service"):
                suffixes.add("TestFixtures")
            if module in ("game-session-service", "world-management-service"):
                suffixes.add("CrossServiceTest")
            expected_exclusions = {
                f":{module}:{tool}{suffix}"
                for tool in ("checkstyle", "spotbugs")
                for suffix in suffixes
            } | {f":{module}:spotlessCheck"}
        if set(exclusions) != expected_exclusions or len(exclusions) != len(expected_exclusions):
            raise SystemExit(f"{module}/{partition} has unexpected static-check exclusions: {exclusions}")
        if "-x" in prepare:
            raise SystemExit(f"{module}/{partition} excluded tasks while preparing the source inventory")

    for module in ("account-service", "game-session-service", "world-management-service", "common-security"):
        result, entries = invoke(module, "full")
        if result.returncode != 0:
            raise SystemExit(f"full check entrypoint rejected {module}: {result.stderr}")
        bash_calls = [entry["args"] for entry in entries if entry["tool"] == "bash"]
        python_calls = [entry["args"] for entry in entries if entry["tool"] == "python3"]
        if len(bash_calls) != 1 or f":{module}:check" not in bash_calls[0]:
            raise SystemExit(f"full check entrypoint changed for {module}")
        if "-x" in bash_calls[0]:
            raise SystemExit(f"full check entrypoint skipped tasks for {module}")
        if "-PfullCheck" not in bash_calls[0] or any(
            call[0].endswith("slow_service_ci_test_partition.py") for call in python_calls
        ):
            raise SystemExit(f"full check entrypoint partitioned {module}")

    for module, partition in (
        ("account-service", "0"),
        ("account-service", "5"),
        ("game-session-service", "0"),
        ("game-session-service", "5"),
        ("world-management-service", "0"),
        ("world-management-service", "3"),
        ("common-security", "3"),
        ("bad_module", "full"),
    ):
        result, entries = invoke(module, partition)
        if result.returncode != 64 or entries:
            raise SystemExit(f"module check entrypoint accepted invalid input {module}/{partition}")

print("Module check entrypoint partition contract passed without running Gradle")
PY

python3 - "$CI_WORKFLOW" "$SECURITY_WORKFLOW" "$PREVIEW_WORKFLOW" "$ZAP_WORKFLOW" "$CLASSIFIER" "$ROOT_DIR/build.gradle.kts" <<'PY'
import copy
import json
import os
from pathlib import Path
import re
import subprocess
import sys

import yaml


def load_workflow(path_text):
    path = Path(path_text)
    try:
        workflow = yaml.load(path.read_text(encoding="utf-8"), Loader=yaml.BaseLoader)
    except yaml.YAMLError as exc:
        raise SystemExit(f"{path}: invalid YAML: {exc}") from exc
    if not isinstance(workflow, dict):
        raise SystemExit(f"{path}: workflow root must be a mapping")
    return workflow


def value_at(mapping, path, label):
    value = mapping
    for key in path:
        if not isinstance(value, dict) or key not in value:
            raise SystemExit(f"{label}: missing YAML field {'/'.join(path)}")
        value = value[key]
    return value


def require_equal(mapping, path, expected, label):
    actual = value_at(mapping, path, label)
    if actual != expected:
        raise SystemExit(
            f"{label}: {'/'.join(path)} must be {expected!r}, got {actual!r}"
        )


def evaluate_module_check_matrix(step, modules, output="module_check_matrix"):
    script = value_at(step, ("with", "script"), "ci workflow")
    match = re.search(
        r"(?ms)^[ \t]*outputs\.module_check_matrix = .*?^[ \t]*\);",
        script,
    )
    if match is None:
        raise SystemExit("ci workflow: module check matrix builder is missing")
    partition_set = re.search(
        r'(?m)^[ \t]*const slowServicePartitionCounts = \{[^\n]+\};',
        script[:match.start()],
    )
    if partition_set is None:
        raise SystemExit("ci workflow: slow-service partition allowlist is missing")
    block_end = script.index("for (const [name, value] of Object.entries(outputs))", match.end())
    node_script = """
const fs = require("node:fs");
const input = JSON.parse(fs.readFileSync(0, "utf8"));
const outputs = { affected_modules: input.modules };
const rows = new Function("outputs", `${input.matrix_builder}\nreturn outputs[${JSON.stringify(input.output)}];`)(outputs);
process.stdout.write(JSON.stringify(rows));
"""
    try:
        result = subprocess.run(
            ["node", "-e", node_script],
            check=True,
            capture_output=True,
            text=True,
            input=json.dumps({
                "modules": modules,
                "matrix_builder": script[partition_set.start():block_end],
                "output": output,
            }),
        )
        rows = json.loads(result.stdout)
    except (OSError, subprocess.CalledProcessError, json.JSONDecodeError) as exc:
        raise SystemExit(f"ci workflow: module check matrix fixture failed: {exc}") from exc
    if not isinstance(rows, list) or any(not isinstance(row, dict) for row in rows):
        raise SystemExit("ci workflow: module check matrix builder must return job records")
    return rows


def require_contains(mapping, path, expected, label):
    actual = value_at(mapping, path, label)
    if not isinstance(actual, str) or expected not in actual:
        raise SystemExit(
            f"{label}: {'/'.join(path)} must contain {expected!r}, got {actual!r}"
        )


def require_list_item(mapping, path, expected, label):
    actual = value_at(mapping, path, label)
    if not isinstance(actual, list) or expected not in actual:
        raise SystemExit(
            f"{label}: {'/'.join(path)} must contain {expected!r}, got {actual!r}"
        )


def find_step(workflow, job_id, name_suffix, label):
    steps = value_at(workflow, ("jobs", job_id, "steps"), label)
    matches = [
        step
        for step in steps
        if isinstance(step, dict)
        and isinstance(step.get("name"), str)
        and step["name"].endswith(name_suffix)
    ]
    if len(matches) != 1:
        raise SystemExit(
            f"{label}: expected one {name_suffix!r} step in jobs/{job_id}, found {len(matches)}"
        )
    return matches[0]


def require_no_step(workflow, job_id, name_suffix, label):
    steps = value_at(workflow, ("jobs", job_id, "steps"), label)
    matches = [
        step
        for step in steps
        if isinstance(step, dict)
        and isinstance(step.get("name"), str)
        and step["name"].endswith(name_suffix)
    ]
    if matches:
        raise SystemExit(
            f"{label}: unexpected {name_suffix!r} step in jobs/{job_id}"
        )


def load_classifier_module_inventories(path_text):
    node_script = """
const { ALL_MODULES, BOOTABLE_MODULES } = require(process.argv[1]);
process.stdout.write(JSON.stringify({
  allModules: ALL_MODULES,
  bootableModules: [...BOOTABLE_MODULES],
}));
"""
    try:
        result = subprocess.run(
            ["node", "-e", node_script, path_text],
            check=True,
            capture_output=True,
            text=True,
        )
        inventories = json.loads(result.stdout)
    except (OSError, subprocess.CalledProcessError, json.JSONDecodeError) as exc:
        raise SystemExit(
            f"classifier inventory export could not be loaded from {path_text}: {exc}"
        ) from exc
    if not isinstance(inventories, dict):
        raise SystemExit("classifier inventory export must be an object")
    return inventories


def parse_shared_array(script, name, label):
    matches = list(
        re.finditer(
            rf"(?ms)^[ \t]*const {re.escape(name)} = \[(.*?)\];",
            script,
        )
    )
    if len(matches) != 1:
        raise SystemExit(
            f"{label}: expected one shared {name} array, found {len(matches)}"
        )
    body = matches[0].group(1)
    string_pattern = re.compile(r'"(?:\\.|[^"\\])*"')
    values = []
    cursor = 0
    for match in string_pattern.finditer(body):
        if not re.fullmatch(r"[\s,]*", body[cursor : match.start()]):
            raise SystemExit(f"{label}: shared {name} array contains invalid syntax")
        values.append(json.loads(match.group(0)))
        cursor = match.end()
    if not re.fullmatch(r"[\s,]*", body[cursor:]):
        raise SystemExit(f"{label}: shared {name} array contains invalid syntax")
    return values


CI_GATING_STEPS = (
    (
        "helm-render-validation",
        "Validate hosted Telnet TLS contract",
        "bash ./dev-tools/tests/hosted-telnet-tls-contract.sh",
    ),
)

DEV_TOOL_CONTRACT_COMMANDS = (
    "bash ./dev-tools/tests/hosted-gateway-bridge-contract.sh",
    "bash ./dev-tools/tests/postgres-runtime-upgrade-contract.sh",
    "bash ./dev-tools/tests/minio-pr-smoke-bootstrap-contract.sh",
)
DISCOVERABLE_ARCHITECTURE_UNIT_TEST_MODULES = (
    "dev-tools/validation/test_design_capability_allocation.py",
    "dev-tools/validation/test_adr_review_status.py",
    "dev-tools/validation/test_check_metrics_cardinality.py",
    "dev-tools/validation/test_check_authz_route_matrix.py",
)
DEFERRED_ARCHITECTURE_COMMAND = (
    "bash ./dev-tools/tests/architecture-doc-contracts.sh --defer-unit-tests --defer-metrics-cardinality"
)
VALIDATION_DISCOVERY_COMMAND = (
    "python3 -m unittest discover -s dev-tools/validation "
    "-p 'test_*.py' --durations 0"
)
REQUIRED_GATE_COMMAND = "bash ./dev-tools/tests/pr-required-gate-context-contract.sh"
SPLIT_JOB = "dev-tool-validation-contracts"
SPLIT_STEP = "Validate dev tool validation contracts"
DEV_TOOLS_TEST_DISCOVERY_COMMAND = "python3 -m unittest discover -s dev-tools/tests -p 'test_*.py'"


# Frozen full-run ownership: splitting lanes must neither lose nor repeat work.
REMAINING_FULL_RUN_COMMANDS = (
    'bash ./dev-tools/tests/cloc-report-contract.sh',
    'bash ./dev-tools/tests/pre-v1-gate-waivers-contract.sh',
    'bash ./dev-tools/tests/ci-lightweight-scope-contract.sh',
    'bash ./dev-tools/tests/gradle-dependency-recovery-contract.sh',
    'bash ./dev-tools/tests/workflow-version-authority-contract.sh',
    'bash ./dev-tools/tests/workflow-tool-updater-contract.sh',
    'bash ./dev-tools/tests/publisher-checksum-contract.sh',
    'bash ./dev-tools/tests/jacoco-combined-report-contract.sh',
    'bash ./dev-tools/tests/gradle-proof-tooling-contract.sh',
    'bash ./dev-tools/tests/testcontainers-disabled-contract.sh',
    'bash ./dev-tools/tests/pr-retarget-workflow-contract.sh',
    'bash ./dev-tools/tests/ci-validation-summary-contract.sh',
    'bash ./dev-tools/tests/security-summary-contract.sh',
    'bash ./dev-tools/tests/pr-runtime-image-publication-contract.sh',
    'bash ./dev-tools/tests/runtime-base-image-apt-contract.sh',
    'bash ./dev-tools/tests/dev-demo-workflow-contract.sh',
    'bash ./dev-tools/tests/erd-workflow-contract.sh',
    'bash ./dev-tools/tests/smoke-transport-contract.sh',
    'bash ./dev-tools/tests/reset-service-db-contract.sh',
    'bash ./dev-tools/tests/preview-eligibility-contract.sh',
    'bash ./dev-tools/tests/preview-priority-contract.sh',
    'bash ./dev-tools/tests/gameplay-bridge-network-policy-contract.sh',
    'bash ./dev-tools/tests/hosted-gateway-bridge-contract.sh',
    'bash ./dev-tools/tests/postgres-runtime-upgrade-contract.sh',
    'bash ./dev-tools/tests/preview-runner-isolation-contract.sh',
    'bash ./dev-tools/tests/privileged-workflow-policy-contract.sh',
    'bash ./dev-tools/tests/required-gate-names-contract.sh',
    'bash ./dev-tools/tests/play-waiver-guard-contract.sh',
    'bash ./dev-tools/tests/preview-standalone-transport-certificates-contract.sh',
    'bash ./dev-tools/tests/preview-ca-recovery-contract.sh',
    'bash ./dev-tools/tests/trust-bootstrap-rbac-contract.sh',
    'bash ./dev-tools/tests/trust-bootstrap-issuance-contract.sh',
    'bash ./dev-tools/tests/trust-bootstrap-live-proof-contract.sh',
    'bash ./dev-tools/tests/trust-bootstrap-provision-contract.sh',
    'bash ./dev-tools/tests/account-jwt-bootstrap-fixture-contract.sh',
    'bash ./dev-tools/tests/game-session-factory-qualification-contract.sh',
    'bash ./dev-tools/tests/preview-cleanup-proof-contract.sh',
    'bash ./dev-tools/tests/hosted-identity-controller-manifest-contract.sh',
    'bash ./dev-tools/tests/hosted-identity-controller-workflow-contract.sh',
    'bash ./dev-tools/tests/worktree-topology-contract.sh',
    'bash ./dev-tools/tests/dev-tools-readme-contract.sh',
    'bash ./dev-tools/tests/preflight-contract.sh',
    'bash ./dev-tools/tests/verify-backups-velero-contract.sh',
    'bash ./dev-tools/tests/verify-backups-cronjob-contract.sh',
    'bash ./dev-tools/tests/backup-verifier-image-contract.sh',
    'bash ./dev-tools/tests/kubectl-version-skew-contract.sh',
    'bash ./dev-tools/tests/helm-transaction-proof-contract.sh',
    'bash ./dev-tools/tests/account-workload-namespace-contract.sh',
    'bash ./dev-tools/tests/preview-image-tag-contract.sh',
    'bash ./dev-tools/tests/preview-merge-image-tag-contract.sh',
    'bash ./dev-tools/tests/wait-for-runtime-images-contract.sh',
    'bash ./dev-tools/tests/publish-playtest-release-contract.sh',
    'bash ./dev-tools/tests/overlay-preflight-contract.sh',
    'bash ./dev-tools/tests/validate-external-credentials-contract.sh',
    'bash ./dev-tools/tests/observability-validator-contract.sh',
    'bash ./dev-tools/tests/secret-compliance-contract.sh',
    'bash ./dev-tools/tests/ensure-local-compose-env-contract.sh',
    'bash ./dev-tools/tests/local-compose-mtls-contract.sh',
    'bash ./dev-tools/tests/dev-certs-retention-contract.sh',
    'bash ./dev-tools/tests/compose-gateway-uri-san-positive.sh',
    'bash ./dev-tools/tests/smoke-image-env-contract.sh',
    'bash ./dev-tools/tests/minio-pr-smoke-bootstrap-contract.sh',
    'bash ./dev-tools/tests/architecture-doc-contracts.sh --defer-unit-tests --defer-metrics-cardinality',
    'bash ./dev-tools/tests/lint-yaml-contract.sh',
    "python3 -m unittest discover -s dev-tools/tests -p 'test_*.py'",
)

def require_gating_run_step(workflow, job_id, name_suffix, command):
    label = f"ci {name_suffix} contract"
    step = find_step(workflow, job_id, name_suffix, "ci workflow")
    if "if" in step:
        raise SystemExit(f"{label}: step must run whenever its job runs")
    if str(step.get("continue-on-error", "false")).strip().lower() != "false":
        raise SystemExit(f"{label}: step failure must fail its job")
    run = value_at(step, ("run",), label)
    if not isinstance(run, str) or run.strip() != command:
        raise SystemExit(
            f"{label}: run must be exactly the executable command {command!r}, got {run!r}"
        )


def validate_ci_script_execution(workflow):
    for job_id, name_suffix, command in CI_GATING_STEPS:
        require_gating_run_step(workflow, job_id, name_suffix, command)


def mutate_gating_step(workflow, job_id, name_suffix, changes):
    mutated = copy.deepcopy(workflow)
    step = find_step(mutated, job_id, name_suffix, "mutated ci workflow")
    step.update(changes)
    return mutated


def executable_command_line(line):
    # Bash's reserved-word time preserves the command's exit status and errexit.
    # Strip only that exact prefix; comments, echo/quoted decoys, and failure
    # suppression must still fail the exact executable-command comparisons.
    return line.strip().removeprefix("time ")


def contract_command_location(command):
    if command in (VALIDATION_DISCOVERY_COMMAND, REQUIRED_GATE_COMMAND):
        return SPLIT_JOB, SPLIT_STEP
    return "dev-tool-contract-checks", "Validate dev tool contracts"


def require_dev_tool_contract_command(workflow, command):
    label = f"ci dev-tool contract command {command!r}"
    step = find_step(
        workflow,
        *contract_command_location(command),
        "ci workflow",
    )
    run = value_at(step, ("run",), label)
    if not isinstance(run, str) or sum(
        executable_command_line(line) == command for line in run.splitlines()
    ) != 1:
        raise SystemExit(
            f"{label}: command must appear as an executable run-block line"
        )


def require_architecture_test_handoff(workflow):
    label = "ci architecture test handoff"
    step = find_step(
        workflow,
        "dev-tool-contract-checks",
        "Validate dev tool contracts",
        "ci workflow",
    )
    if step.get("if") != "${{ needs.changes.outputs.lightweight_only != 'true' }}":
        raise SystemExit(f"{label}: complete-path contract step must run on full validation")
    if str(step.get("continue-on-error", "false")).strip().lower() != "false":
        raise SystemExit(f"{label}: complete-path contract failures must fail the job")
    run = value_at(step, ("run",), label)
    if not isinstance(run, str):
        raise SystemExit(f"{label}: run block must be a string")
    lines = [executable_command_line(line) for line in run.splitlines()]
    if lines.count(DEFERRED_ARCHITECTURE_COMMAND) != 1:
        raise SystemExit(
            f"{label}: full contract path must defer discovery-covered architecture "
            "unit tests exactly once"
        )
    split_step = find_step(workflow, SPLIT_JOB, SPLIT_STEP, label)
    if "if" in split_step or str(split_step.get("continue-on-error", "false")).lower() != "false":
        raise SystemExit(f"{label}: split contracts must run and fail their job")
    expected_condition = "${{ (github.event_name != 'pull_request' || github.event.action != 'edited' || github.event.changes.base.ref != null) && needs.changes.outputs.lightweight_only != 'true' }}"
    require_equal(workflow, ("jobs", SPLIT_JOB, "if"), expected_condition, label)
    require_equal(workflow, ("jobs", SPLIT_JOB, "needs"), ["changes"], label)
    if str(workflow["jobs"][SPLIT_JOB].get("continue-on-error", "false")).lower() != "false":
        raise SystemExit(f"{label}: split job failures must fail validation")
    metrics_job = "metrics-cardinality-check"
    require_equal(workflow, ("jobs", metrics_job, "if"), expected_condition, label)
    require_equal(workflow, ("jobs", metrics_job, "needs"), ["changes"], label)
    require_equal(workflow, ("jobs", metrics_job, "name"), "Metrics Cardinality Policy Check", label)
    metrics_step = find_step(workflow, metrics_job, "Validate metric label policy", label)
    require_equal(metrics_step, ("run",), "python3 dev-tools/observability/check-metrics-cardinality.py", label)
    for entry in (workflow["jobs"][metrics_job], metrics_step):
        if entry.get("continue-on-error", False):
            raise SystemExit(f"{label}: metrics failures must fail their job")
    if "if" in metrics_step:
        raise SystemExit(f"{label}: metrics scan may not be conditional inside its job")
    if metrics_job not in workflow["jobs"]["validation-gate"]["needs"]:
        raise SystemExit(f"{label}: validation gate must wait for the metrics scan")
    gate = find_step(workflow, "validation-gate", "Enforce validation success", label)
    require_equal(gate, ("env", "METRICS_CARDINALITY_CHECK"), "${{ needs.metrics-cardinality-check.result }}", label)
    if '"Metrics Cardinality Policy Check:$METRICS_CARDINALITY_CHECK"' not in gate["run"]:
        raise SystemExit(f"{label}: validation gate must consume the metrics scan result")
    lightweight = find_step(workflow, "dev-tool-contract-checks", "Validate architecture document contracts", label)
    require_equal(lightweight, ("if",), "${{ needs.changes.outputs.lightweight_only == 'true' && needs.changes.outputs.design_docs_changed == 'true' }}", label)
    if "bash ./dev-tools/tests/architecture-doc-contracts.sh" not in [
        executable_command_line(line) for line in lightweight["run"].splitlines()
    ]:
        raise SystemExit(f"{label}: lightweight architecture must retain its own metrics scan")
    for job_id, step_suffix, commands in (
        ("dev-tool-contract-checks", "Validate dev tool contracts", REMAINING_FULL_RUN_COMMANDS),
        (SPLIT_JOB, SPLIT_STEP, (REQUIRED_GATE_COMMAND, VALIDATION_DISCOVERY_COMMAND)),
    ):
        contract = find_step(workflow, job_id, step_suffix, label)
        actual = [executable_command_line(line) for line in contract["run"].splitlines()
                  if executable_command_line(line).startswith(("bash ", "python3 "))]
        if actual != list(commands):
            raise SystemExit(f"{label}: {job_id} changed its exact full-run command ownership")
    for command in (VALIDATION_DISCOVERY_COMMAND, REQUIRED_GATE_COMMAND):
        require_dev_tool_contract_command(workflow, command)

    repository_root = Path(sys.argv[1]).resolve().parents[2]
    for module in DISCOVERABLE_ARCHITECTURE_UNIT_TEST_MODULES:
        module_path = repository_root / module
        if not module_path.is_file():
            raise SystemExit(
                f"{label}: discovered architecture test module is missing: {module}"
            )
        if (
            module_path.parent != repository_root / "dev-tools/validation"
            or not module_path.name.startswith("test_")
        ):
            raise SystemExit(
                f"{label}: architecture test module is outside validation discovery: {module}"
            )


def mutate_dev_tool_contract_command(workflow, command):
    mutated = copy.deepcopy(workflow)
    step = find_step(
        mutated,
        *contract_command_location(command),
        "mutated ci workflow",
    )
    run = value_at(step, ("run",), "mutated ci workflow")
    step["run"] = "\n".join(
        line for line in run.splitlines() if executable_command_line(line) != command
    )
    return mutated


ci = load_workflow(sys.argv[1])
security = load_workflow(sys.argv[2])
preview = load_workflow(sys.argv[3])
zap = load_workflow(sys.argv[4])
ci_compute_step = find_step(ci, "changes", "Compute affected jobs", "ci workflow")
module_action = load_workflow(str(Path(sys.argv[1]).parents[1] / "actions/check-gradle-module/action.yml"))
require_equal(module_action, ("runs", "using"), "composite", "module action")
if set(module_action["inputs"]) != {"module", "partition", "java-version", "bootable-modules", "prepare-environment"}:
    raise SystemExit("Module recipe must declare its complete explicit input boundary")
recipe_text = json.dumps(module_action["runs"]["steps"])
if "matrix." in recipe_text or "needs." in recipe_text:
    raise SystemExit("Composite must not depend on inaccessible caller context")
for step in module_action["runs"]["steps"]:
    if "run" in step and step.get("shell") != "bash":
        raise SystemExit("Composite run steps need explicit Bash")
# A shard runs PR code, so it never holds Actions write: GitHub grants it to
# the whole job, not one step. Nothing in the recipe cancels the run.
if "/actions/runs/" in recipe_text or "GH_TOKEN" in recipe_text:
    raise SystemExit("Module recipe must not control workflow runs")
# Compare the extracted recipe with the existing exact command/artifact contracts
# after substituting only its explicit caller-input boundary.
normalized_recipe = recipe_text.replace("inputs.java-version", "matrix.java-version").replace("inputs.module", "matrix.module").replace("inputs.partition", "matrix.partition").replace("inputs.bootable-modules", "needs.changes.outputs.bootable_modules")
module_ci = {"jobs": {"build-and-test": {"steps": json.loads(normalized_recipe)}}}
prepare_action_path = Path(sys.argv[1]).parents[1] / "actions/prepare-gradle-module/action.yml"
prepare_action = load_workflow(str(prepare_action_path))
require_equal(prepare_action, ("runs", "using"), "composite", "shared Gradle environment")
prepare_steps = json.dumps(prepare_action["runs"]["steps"]).replace("inputs.java-version", "matrix.java-version")
module_ci["jobs"]["build-and-test"]["steps"].extend(json.loads(prepare_steps))
codec_step = find_step(ci, "build-and-test", "Upload Coverage to Codecov", "ci workflow")
require_equal(codec_step, ("continue-on-error",), "true", "native Codecov")
require_equal(codec_step, ("timeout-minutes",), "2", "native Codecov")
primary_report = codec_step["with"]["files"][4:-3]
require_equal(
    codec_step, ("if",),
    "${{ !cancelled() && steps.validate-primary-module.outcome == 'success' && hashFiles("
    + primary_report + ") != '' }}", "native Codecov",
)
module_ci["jobs"]["build-and-test"]["steps"].append(codec_step)
groups = {
    "build-and-test": ("other_module_check_matrix", None),
    "build-and-test-account": ("account_module_check_matrix", "account-service"),
    "build-and-test-game-session": ("game_session_module_check_matrix", "game-session-service"),
    "build-and-test-world": ("world_module_check_matrix", "world-management-service"),
}
for job_id, (output, module) in groups.items():
    job = ci["jobs"][job_id]
    name_module = module or "${{ matrix.module }}"
    require_equal(job, ("name",), "Build and Test (" + name_module + " / ${{ matrix.partition }})", job_id)
    timeout = "60" if module == "world-management-service" else "90" if module in ("account-service", "game-session-service") else "${{ matrix.module == 'game-design-service' && 45 || 20 }}"
    require_equal(job, ("timeout-minutes",), timeout, job_id)
    require_equal(job, ("needs",), ["changes"], job_id)
    require_equal(job, ("strategy", "fail-fast"), "false", job_id)
    require_equal(job, ("strategy", "matrix"), {"include": "${{ fromJSON(needs.changes.outputs." + output + ") }}"}, job_id)
    require_contains(job, ("if",), "needs.changes.outputs." + output + " != '[]'", job_id)
    # A shard runs PR code: no Actions write.
    require_equal(job, ("permissions",), {"contents": "read", "id-token": "write"}, job_id)
    call = find_step(ci, job_id, "Validate module and retain proof", "ci workflow")
    require_equal(call, ("uses",), "./.github/actions/check-gradle-module", job_id)
    require_equal(call, ("id",), "validate-primary-module", job_id)
    # Enter after failures for proof retention, but never start Gradle after cancellation.
    # The composite's upload guards below retain their independent failure/cancellation policy.
    condition = "${{ !cancelled() }}"
    inputs = {
        "module": "${{ matrix.module }}", "partition": "${{ matrix.partition }}",
        "java-version": "${{ matrix.java-version }}",
        "bootable-modules": "${{ needs.changes.outputs.bootable_modules }}",
    }
    if module is None:
        condition = "${{ !cancelled() && (matrix.second == '' || steps.shared-gradle-environment.outcome == 'success') }}"
        inputs["prepare-environment"] = "${{ matrix.second == '' && 'true' || 'false' }}"
    require_equal(call, ("if",), condition, job_id)
    require_equal(call, ("with",), inputs, job_id)
    if find_step(ci, job_id, "Upload Coverage to Codecov", job_id) != codec_step:
        raise SystemExit("All callers must share the same bounded optional Codecov upload")
    checkout = find_step(ci, job_id, "Checkout Code", job_id)
    require_equal(checkout, ("with",), {"fetch-depth": "2", "persist-credentials": "false"}, job_id)

shared_prepare = find_step(ci, "build-and-test", "Prepare shared Gradle module environment", "ci workflow")
require_equal(shared_prepare, ("uses",), "./.github/actions/prepare-gradle-module", "shared Gradle environment")
require_equal(shared_prepare, ("if",), "${{ matrix.second != '' }}", "shared Gradle environment")
for member in ("second", "third"):
    selector = "${{ matrix." + member + " }}"
    companion = find_step(ci, "build-and-test", f"Validate {selector} and retain proof", "ci workflow")
    require_equal(companion, ("uses",), "./.github/actions/check-gradle-module", member)
    require_equal(companion, ("id",), f"validate-{member}-module", member)
    require_equal(companion, ("if",),
                  "${{ !cancelled() && matrix." + member + " != '' && steps.shared-gradle-environment.outcome == 'success' }}",
                  member)
    require_equal(companion, ("with",), {
        "module": selector, "partition": "full", "java-version": "${{ matrix.java-version }}",
        "bootable-modules": "${{ needs.changes.outputs.bootable_modules }}", "prepare-environment": "false",
    }, member)
    upload = find_step(ci, "build-and-test", f"Upload {selector} coverage to Codecov", "ci workflow")
    require_equal(
        upload, ("if",),
        "${{ !cancelled() && matrix." + member + " != '' && steps.validate-" + member
        + "-module.outcome == 'success' && hashFiles(format('services/{0}/build/reports/jacoco/test/jacocoTestReport.xml', matrix."
        + member + ")) != '' }}", member,
    )
    require_equal(upload, ("continue-on-error",), "true", member)
    require_equal(upload, ("timeout-minutes",), "2", member)
    require_equal(upload, ("continue-on-error",), "true", member)
    require_equal(upload, ("with", "flags"), selector, member)


module_checks_step = find_step(
    module_ci, "build-and-test", "Run Gradle Checks", "ci workflow"
)
require_equal(
    module_checks_step,
    ("env",),
    {"MODULE": "${{ matrix.module }}", "PARTITION": "${{ matrix.partition }}"},
    "ci workflow",
)
require_equal(
    module_checks_step,
    ("run",),
    "echo \"::group::Run Module Validation\"\n"
    "check_command=(bash ./.github/scripts/run-gradle-module-checks.sh \"$MODULE\" \"$PARTITION\")\n"
    "if [[ \"$MODULE\" == game-design-service ]]; then\n"
    "  check_command=(timeout --kill-after=10s 40m \"${check_command[@]}\")\n"
    "fi\n"
    "\"${check_command[@]}\"\n"
    "echo \"::endgroup::\"\n",
    "ci workflow",
)
require_equal(
    ci,
    ("jobs", "changes", "outputs", "module_check_matrix"),
    "${{ steps.compute.outputs.module_check_matrix }}",
    "ci workflow",
)
require_equal(
    ci,
    ("jobs", "build-and-test", "strategy", "matrix", "include"),
    "${{ fromJSON(needs.changes.outputs.other_module_check_matrix) }}",
    "ci workflow",
)
matrix_config = value_at(ci, ("jobs", "build-and-test", "strategy", "matrix"), "ci workflow")
if set(matrix_config) != {"include"}:
    raise SystemExit("ci workflow: module check matrix must use independent include-only records")
matrix_rows = evaluate_module_check_matrix(
    ci_compute_step, ["account-service", "game-session-service", "common-security"]
)
expected_matrix_rows = [
    {"module": "account-service", "partition": "1", "java-version": 25},
    {"module": "account-service", "partition": "2", "java-version": 25},
    {"module": "account-service", "partition": "3", "java-version": 25},
    {"module": "account-service", "partition": "4", "java-version": 25},
    {"module": "game-session-service", "partition": "1", "java-version": 25},
    {"module": "game-session-service", "partition": "2", "java-version": 25},
    {"module": "game-session-service", "partition": "3", "java-version": 25},
    {"module": "game-session-service", "partition": "4", "java-version": 25},
    {"module": "common-security", "partition": "full", "java-version": 25},
]
expanded_jobs = [dict(row) for row in matrix_rows]
if expanded_jobs != expected_matrix_rows or len({
    (row["module"], row["partition"]) for row in expanded_jobs
}) != 9:
    raise SystemExit(f"ci workflow: matrix expansion lost or duplicated a job: {expanded_jobs!r}")
require_contains(
    ci_compute_step,
    ("with", "script"),
    'outputs.module_check_matrix = outputs.affected_modules.flatMap((module) =>',
    "ci workflow",
)
require_contains(
    ci_compute_step,
    ("with", "script"),
    'const slowServicePartitionCounts = { "account-service": 4, "game-session-service": 4, "world-management-service": 2 };',
    "ci workflow",
)
for expected in (
    'Array.from({ length: slowServicePartitionCounts[module] }',
    'partition: String(index + 1)',
    'partition: "full"',
    '"java-version": 25',
):
    require_contains(ci_compute_step, ("with", "script"), expected, "ci workflow")
all_modules = [
    "common-data-runtime", "common-platform-core", "common-redis-contracts", "common-saga", "common-temporal", "common-security",
    "common-test-support", "common-web-support", "account-service", "automation-scripting-service",
    "entity-management-service", "game-design-service", "game-logic-service", "game-session-service",
    "logging-admin-service", "social-groups-service", "spring-cloud-gateway", "tcp-proxy-service",
    "world-management-service", "hosted-environment-identity-controller", "recovery-controller-service", "load-testing",
]
for selected in ([], ["account-service"], ["game-session-service"], ["world-management-service"],
                 ["account-service", "game-session-service", "common-security"],
                 ["common-web-support", "common-test-support"], ["common-test-support"], all_modules):
    complete = evaluate_module_check_matrix(ci_compute_step, selected)
    split = []
    jobs = 0
    for _, (output, module) in groups.items():
        require_equal(ci, ("jobs", "changes", "outputs", output),
                      "${{ steps.compute.outputs." + output + " }}", "ci workflow")
        rows = evaluate_module_check_matrix(ci_compute_step, selected, output)
        jobs += len(rows)
        if module is None:
            rows = [
                {"module": name, "partition": row["partition"], "java-version": row["java-version"]}
                for row in rows for name in (row["module"], row["second"], row["third"]) if name
            ]
        expected = [row for row in complete if (row["module"] == module if module else row["module"] not in {"account-service", "game-session-service", "world-management-service"})]
        if sorted(rows, key=lambda row: (row["module"], row["partition"])) != sorted(expected, key=lambda row: (row["module"], row["partition"])):
            raise SystemExit(f"Matrix group {output} changed existing partition identities")
        split.extend(rows)
    key = lambda row: (row["module"], row["partition"], row["java-version"])
    if sorted(map(key, split)) != sorted(map(key, complete)) or len(set(map(key, split))) != len(complete):
        raise SystemExit("Split matrices must preserve exactly the original disjoint work")
    if selected == all_modules and jobs != len(complete) - 3:
        raise SystemExit("Full selection must consolidate exactly three runner admissions")

java_setup_step = find_step(module_ci, "build-and-test", "Set Up Java", "ci workflow")
require_equal(
    java_setup_step,
    ("with", "java-version"),
    "${{ matrix.java-version }}",
    "ci workflow",
)

runtime_jar_step = find_step(
    module_ci, "build-and-test", "Build Runtime JAR", "ci workflow"
)
require_equal(
    runtime_jar_step,
    ("if",),
    "${{ contains(fromJSON(needs.changes.outputs.bootable_modules), matrix.module) && (matrix.module != 'account-service' && matrix.module != 'game-session-service' && matrix.module != 'world-management-service' || matrix.partition == '1') }}",
    "ci workflow",
)
require_equal(
    ci,
    ("jobs", "validation-gate", "env", "ACCOUNT_MODULE_AFFECTED"),
    "${{ contains(fromJSON(needs.changes.outputs.affected_modules || '[]'), 'account-service') }}",
    "ci workflow",
)
require_equal(
    runtime_jar_step,
    ("run",),
    "bash ./dev-tools/validation/run-gradle-with-dependency-recovery.sh --runner ./gradlew -- --max-workers=2 '-Dorg.gradle.jvmargs=-Xmx2500m -Dfile.encoding=UTF-8' :${{ matrix.module }}:bootJar -PfullCheck",
    "ci workflow",
)

test_logs_step = find_step(
    module_ci, "build-and-test", "Upload Test Logs if Failed", "ci workflow"
)
require_equal(
    test_logs_step,
    ("if",),
    "${{ failure() || cancelled() }}",
    "ci workflow",
)
require_equal(
    test_logs_step,
    ("with", "name"),
    "test-logs-${{ matrix.module }}-${{ matrix.partition }}-${{ github.sha }}-attempt-${{ github.run_attempt }}",
    "ci workflow",
)

upload_artifact = test_logs_step.get("uses", "")
if re.fullmatch(r"actions/upload-artifact@[0-9a-f]{40}", upload_artifact) is None:
    raise SystemExit("Module CI must use a commit-pinned actions/upload-artifact")

spotbugs_reports_step = find_step(
    module_ci, "build-and-test", "Upload SpotBugs Reports if Failed", "ci workflow"
)
gradle_checks_step = find_step(module_ci, "build-and-test", "Run Gradle Checks", "ci workflow")
module_steps = module_ci["jobs"]["build-and-test"]["steps"]
if module_steps.index(spotbugs_reports_step) <= module_steps.index(gradle_checks_step):
    raise AssertionError("ci workflow: SpotBugs reports upload must follow Run Gradle Checks")
require_equal(
    spotbugs_reports_step, ("if",), "${{ failure() || cancelled() }}", "ci workflow"
)
require_equal(
    spotbugs_reports_step,
    ("uses",),
    upload_artifact,
    "ci workflow",
)
require_equal(
    spotbugs_reports_step,
    ("with",),
    {
        "name": "spotbugs-${{ matrix.module }}-${{ matrix.partition }}-reports-${{ github.sha }}-attempt-${{ github.run_attempt }}",
        "path": "${{ matrix.module == 'load-testing' && 'dev-tools/load-testing/build/reports/spotbugs/' || format('services/{0}/build/reports/spotbugs/', matrix.module) }}",
        "if-no-files-found": "warn",
        "retention-days": "14",
    },
    "ci workflow",
)

junit_results_step = find_step(
    module_ci, "build-and-test", "Upload JUnit Test Results", "ci workflow"
)
require_equal(
    junit_results_step,
    ("if",),
    "${{ always() && matrix.module != 'account-service' && matrix.module != 'game-session-service' && matrix.module != 'world-management-service' }}",
    "ci workflow",
)
require_equal(
    junit_results_step,
    ("uses",),
    upload_artifact,
    "ci workflow",
)
require_equal(
    junit_results_step,
    ("with", "name"),
    "junit-${{ matrix.module }}-${{ matrix.partition }}-results-${{ github.sha }}-attempt-${{ github.run_attempt }}",
    "ci workflow",
)
require_equal(
    junit_results_step,
    ("with", "path"),
    "${{ matrix.module == 'load-testing' && 'dev-tools/load-testing/build/test-results/**/*.xml' || format('services/{0}/build/test-results/**/*.xml', matrix.module) }}",
    "ci workflow",
)

slow_partition_artifact_step = find_step(
    module_ci, "build-and-test",
    "Upload Slow-Service Partition Reports and Execution Data",
    "ci workflow",
)
require_equal(
    slow_partition_artifact_step, ("if",),
    "${{ always() && (matrix.module == 'account-service' || matrix.module == 'game-session-service' || matrix.module == 'world-management-service') }}",
    "ci workflow",
)
require_equal(
    slow_partition_artifact_step, ("with", "name"),
    "slow-service-ci-partition-${{ github.run_id }}-${{ github.sha }}-attempt-${{ github.run_attempt }}-${{ matrix.module }}-partition-${{ matrix.partition }}",
    "ci workflow",
)
for artifact_path in (
    "services/${{ matrix.module }}/build/classes/java/main/",
    "services/${{ matrix.module }}/build/slow-service-ci-partition/${{ matrix.module }}/partition-${{ matrix.partition }}/",
    "services/${{ matrix.module }}/build/jacoco/*.exec",
    "services/${{ matrix.module }}/build/reports/jacoco/test/",
    "services/${{ matrix.module }}/build/test-results/**/*.xml",
):
    require_contains(slow_partition_artifact_step, ("with", "path"), artifact_path, "ci workflow")

gradle_profile_step = find_step(
    module_ci, "build-and-test", "Upload Gradle Task Profile", "ci workflow"
)
require_equal(gradle_profile_step, ("if",), "always()", "ci workflow")
require_equal(
    gradle_profile_step,
    ("with", "name"),
    "gradle-profile-${{ matrix.module }}-${{ matrix.partition }}-${{ github.sha }}-attempt-${{ github.run_attempt }}",
    "ci workflow",
)
require_contains(gradle_profile_step, ("with", "path"), "build/reports/profile/", "ci workflow")
require_equal(gradle_profile_step, ("with", "retention-days"), "14", "ci workflow")

aggregate_action = load_workflow(str(Path(sys.argv[1]).parents[1] / "actions/aggregate-slow-service-coverage/action.yml"))
require_equal(aggregate_action, ("runs", "using"), "composite", "coverage action")
for key in ("module", "module-label"):
    require_equal(aggregate_action, ("inputs", key, "required"), "true", "coverage action")
aggregate_steps = aggregate_action["runs"]["steps"]
for step in aggregate_steps:
    if "run" in step:
        require_equal(step, ("shell",), "bash", "coverage action")
    if "checkout@" in step.get("uses", ""):
        raise SystemExit("coverage checkout must remain in the owning job")
aggregate_ci = copy.deepcopy(ci)

for module, job_id, display, prefix in (
    ("account-service", "account-coverage-aggregate", "Account", "ACCOUNT"),
    ("game-session-service", "game-session-coverage-aggregate", "Game Session", "GAME_SESSION"),
    ("world-management-service", "world-coverage-aggregate", "World", "WORLD"),
):
    aggregate_job = value_at(ci, ("jobs", job_id), "ci workflow")
    group_id = "build-and-test-" + ("account" if module == "account-service" else "world" if module == "world-management-service" else "game-session")
    require_equal(aggregate_job, ("needs",), ["changes", group_id], "ci workflow")
    require_contains(aggregate_job, ("if",), f"needs.{group_id}.result == 'success'", "ci workflow")
    require_contains(
        aggregate_job, ("if",),
        f"contains(fromJSON(needs.changes.outputs.affected_modules || '[]'), '{module}')",
        "ci workflow",
    )
    require_equal(aggregate_job, ("permissions",), {"actions": "read", "contents": "read"}, "ci workflow")
    require_equal(aggregate_job, ("timeout-minutes",), "30", "ci workflow")
    steps = aggregate_job["steps"]
    if len(steps) != 2:
        raise SystemExit("coverage jobs must check out, then aggregate")
    checkout = steps[0]
    if "actions/checkout@" not in checkout.get("uses", ""):
        raise SystemExit("coverage checkout must precede the local composite")
    require_equal(checkout, ("with", "ref"), "${{ github.sha }}", "ci workflow")
    require_equal(checkout, ("with", "persist-credentials"), "false", "ci workflow")
    require_equal(checkout, ("with", "fetch-depth"), "2", "ci workflow")
    require_equal(steps[1], ("uses",), "./.github/actions/aggregate-slow-service-coverage", "ci workflow")
    require_equal(steps[1], ("with",), {"module": module, "module-label": display}, "ci workflow")
    recipe = json.dumps(aggregate_steps).replace("${{ inputs.module }}", module).replace("${{ inputs.module-label }}", display)
    aggregate_ci["jobs"][job_id]["steps"] = steps[:1] + json.loads(recipe)
    aggregate_java = find_step(aggregate_ci, job_id, f"Set Up Java for {display} Coverage Aggregation", "ci workflow")
    require_equal(aggregate_java, ("with", "java-version"), "25", "ci workflow")
    require_equal(aggregate_java, ("with", "distribution"), "temurin", "ci workflow")
    capture = find_step(aggregate_ci, job_id, f"Capture {display} partition job and artifact provenance", "ci workflow")
    require_equal(capture, ("env", "CI_MODULE"), module, "ci workflow")
    require_equal(
        capture,
        ("env", "CI_PROVENANCE_PATH"),
        f"services/{module}/build/slow-service-ci-partition-provenance.json",
        "ci workflow",
    )
    for env_name, expected in (
        ("CI_EVENT_NAME", "${{ github.event_name }}"),
        ("CI_REF_NAME", "${{ github.ref_name }}"),
        ("CI_SOURCE_SHA", "${{ github.sha }}"),
        ("CI_NATIVE_HEAD_SHA", "${{ github.event_name == 'pull_request' && github.event.pull_request.head.sha || github.sha }}"),
    ):
        require_equal(capture, ("env", env_name), expected, "ci workflow")
    require_contains(
        capture,
        ("with", "script"),
        ".github/scripts/capture-slow-service-provenance.cjs",
        "ci workflow",
    )
    require_contains(
        capture,
        ("with", "script"),
        "module: process.env.CI_MODULE",
        "ci workflow",
    )
    select = find_step(aggregate_ci, job_id, f"Select {display} artifacts from latest effective job outcomes", "ci workflow")
    require_contains(select, ("run",), "python3 dev-tools/validation/slow_service_ci_test_partition.py select-artifacts", "ci workflow")
    require_contains(select, ("run",), f"--module {module}", "ci workflow")
    download = find_step(aggregate_ci, job_id, f"Download all effective {display} partition artifacts", "ci workflow")
    require_equal(download, ("continue-on-error",), "true", "ci workflow")
    require_equal(download, ("with", "artifact-ids"), "${{ steps.selection.outputs.artifact_ids }}", "ci workflow")
    verify = find_step(aggregate_ci, job_id, f"Verify complete {display} partition and report union", "ci workflow")
    require_contains(verify, ("run",), "python3 dev-tools/validation/slow_service_ci_test_partition.py verify-aggregate", "ci workflow")
    require_contains(
        verify, ("run",),
        f"--verified-classes-dir services/{module}/build/slow-service-ci-verified-classes",
        "ci workflow",
    )
    merge = find_step(aggregate_ci, job_id, f"Merge complete {display} JaCoCo coverage", "ci workflow")
    require_contains(
        merge, ("run",),
        f":{module}:jacocoTestReport -PfullCheck -PslowServiceCiCoverageAggregate={module} -PslowServiceCiCoverageClassesDirectory=build/slow-service-ci-verified-classes",
        "ci workflow",
    )
    require_list_item(ci, ("jobs", "validation-gate", "needs"), job_id, "ci workflow")
    result_expression = "${{ needs." + job_id + ".result }}"
    require_equal(
        ci, ("jobs", "validation-gate", "env", prefix + "_COVERAGE_AGGREGATE"),
        result_expression, "ci workflow",
    )
    gate = find_step(ci, "validation-gate", "Enforce validation success", "ci workflow")
    require_equal(gate, ("env", prefix + "_COVERAGE_AGGREGATE"), result_expression, "ci workflow")
    require_contains(
        gate, ("run",),
        'if [ "$' + prefix + '_COVERAGE_AGGREGATE" != "success" ]; then',
        "ci workflow",
    )
    require_contains(
        gate, ("run",),
        'if [ "$' + prefix + '_MODULE_AFFECTED" = "true" ]; then',
        "ci workflow",
    )

# Execute the shared provenance helper with strict, offline GitHub API mocks.
# This covers all service callers, identity aliases, pagination, and refusal paths.
helper_path = Path(sys.argv[1]).resolve().parents[2] / ".github/scripts/capture-slow-service-provenance.cjs"
if not helper_path.is_file():
    raise SystemExit(f"ci workflow: missing shared provenance helper: {helper_path}")
capture_scripts = []
for module, job_id, display in (
    ("account-service", "account-coverage-aggregate", "Account"),
    ("game-session-service", "game-session-coverage-aggregate", "Game Session"),
    ("world-management-service", "world-coverage-aggregate", "World"),
):
    capture = find_step(
        aggregate_ci, job_id, f"Capture {display} partition job and artifact provenance", "ci workflow"
    )
    capture_scripts.append({"module": module, "script": capture["with"]["script"]})
capture_node = r"""
const assert = require("node:assert/strict");
const fs = require("node:fs");
const input = JSON.parse(fs.readFileSync(0, "utf8"));
const captureSlowServiceProvenance = require(input.helper);
const owner = "example", repository = "firemud", runId = 70;
const testedMerge = "a".repeat(40), nativeHead = "b".repeat(40), baseSha = "c".repeat(40);
const wrongSha = "d".repeat(40);
const repositoryFullName = `${owner}/${repository}`;
const coreJobRows = ["account-service", "game-session-service", "world-management-service"].flatMap((module, index) =>
  Array.from({ length: module === "world-management-service" ? 2 : 4 }, (_, index) => index + 1).map(partition => ({
    id: 100 + index * 10 + partition, run_id: runId, head_sha: nativeHead,
    name: `Build and Test (${module} / ${partition})`, status: "completed",
    conclusion: "success", started_at: "2026-10-30T01:00:00Z",
    completed_at: "2026-10-30T02:00:00Z",
  }))
);
const jobRows = coreJobRows.concat(Array.from({ length: 97 }, (_, index) => ({
  id: 1000 + index, run_id: runId, head_sha: nativeHead,
  name: `Unrelated completed job ${index}`, status: "completed", conclusion: "success",
  started_at: "2026-10-30T01:00:00Z", completed_at: "2026-10-30T02:00:00Z",
})));
const coreArtifactRows = ["account-service", "game-session-service", "world-management-service"].flatMap((module, index) =>
  Array.from({ length: module === "world-management-service" ? 2 : 4 }, (_, index) => index + 1).map(partition => ({
    id: 700 + index * 10 + partition,
    name: `slow-service-ci-partition-${runId}-${testedMerge}-attempt-1-${module}-partition-${partition}`,
    expired: false, size_in_bytes: 1024, created_at: "2026-10-30T02:00:00Z",
    workflow_run: { id: runId, head_sha: nativeHead },
  }))
);
const artifactRows = coreArtifactRows.concat(Array.from({ length: 97 }, (_, index) => ({
  id: 2000 + index, name: `unrelated-artifact-${index}`, expired: false,
  size_in_bytes: 512, created_at: "2026-10-30T02:00:00Z",
  workflow_run: { id: runId, head_sha: nativeHead },
})));

function rowsForPage(rows, request, incompletePage) {
  const start = (request.page - 1) * request.per_page;
  let pageRows = rows.slice(start, start + request.per_page);
  if (request.page === incompletePage && pageRows.length > 0) pageRows = pageRows.slice(0, -1);
  return pageRows;
}

async function runFor(embedded, options = {}) {
  const eventName = options.eventName || "pull_request";
  const runAttempt = options.runAttempt ?? 1;
  const sourceSha = options.sourceSha || (eventName === "pull_request" ? testedMerge : nativeHead);
  const refName = options.refName || "develop";
  const eventHead = options.eventHead || nativeHead;
  const eventBase = options.eventBase || baseSha;
  const expectedRunTitle = eventName === "pull_request"
    ? `CI — Validation pr-42 base-${eventBase} head-${eventHead}`
    : `CI — Validation ${refName}`;
  const eventPullRequest = {
    number: 42,
    base: { sha: eventBase, ref: "develop" },
    head: { sha: eventHead, repo: { full_name: "contributor/firemud" } },
  };
  const context = {
    repo: { owner, repo: repository },
    eventName,
    sha: options.contextSha || sourceSha,
    payload: eventName === "pull_request" ? { pull_request: eventPullRequest } : {},
  };
  const apiAssociations = options.apiPullRequests === undefined ? [] : options.apiPullRequests;
  const run = {
    id: runId,
    head_sha: options.runHead || (eventName === "pull_request" ? nativeHead : sourceSha),
    run_attempt: options.apiRunAttempt ?? runAttempt,
    path: options.runPath || ".github/workflows/ci.yml",
    name: options.runName ?? expectedRunTitle,
    event: options.runEvent || eventName,
    repository: { full_name: options.runRepository || repositoryFullName },
    display_title: options.displayTitle ?? expectedRunTitle,
    pull_requests: apiAssociations,
  };
  const calls = [];
  let artifactRequestCount = 0;
  const assertRepo = request => {
    assert.equal(request.owner, owner, "every Actions request must bind the owner");
    assert.equal(request.repo, repository, "every Actions request must bind the repository");
  };
  const actions = {
    getWorkflowRun: async request => {
      assertRepo(request);
      assert.deepEqual(Object.keys(request).sort(), ["owner", "repo", "run_id"]);
      assert.equal(request.run_id, runId);
      calls.push(["run", request]);
      return { data: run };
    },
    listJobsForWorkflowRunAttempt: async request => {
      assertRepo(request);
      assert.deepEqual(Object.keys(request).sort(), ["attempt_number", "owner", "page", "per_page", "repo", "run_id"]);
      assert.equal(request.run_id, runId);
      assert.equal(request.per_page, 100);
      assert.ok(request.attempt_number >= 1 && request.attempt_number <= runAttempt);
      calls.push(["jobs", request]);
      return {
        data: {
          total_count: jobRows.length,
          jobs: rowsForPage(jobRows, request, options.incompleteJobsPage).map(job => ({
            ...job,
            // GitHub clones a carried job with a new ID and the retry's raw
            // run_attempt while retaining its original execution window.
            id: job.id + (request.attempt_number - 1) * 10000,
            run_attempt: request.attempt_number,
          })),
        },
      };
    },
    listWorkflowRunArtifacts: async request => {
      assertRepo(request);
      assert.deepEqual(Object.keys(request).sort(), ["owner", "page", "per_page", "repo", "run_id"]);
      assert.equal(request.run_id, runId);
      assert.equal(request.per_page, 100);
      calls.push(["artifacts", request]);
      const round = Math.floor(artifactRequestCount / 2);
      artifactRequestCount += 1;
      if (options.artifactProviderError && request.page === 2) {
        throw new Error(options.artifactProviderError);
      }
      if (options.artifactResponse) {
        return { data: options.artifactResponse(round, request, artifactRows) };
      }
      return {
        data: {
          total_count: artifactRows.length,
          artifacts: rowsForPage(artifactRows, request, options.incompleteArtifactsPage),
        },
      };
    },
  };
  const writes = [];
  const snapshotWaits = [];
  const env = {
    CI_RUN_ID: String(runId),
    CI_RUN_ATTEMPT: String(runAttempt),
    CI_EVENT_NAME: eventName,
    CI_REF_NAME: refName,
    CI_SOURCE_SHA: sourceSha,
    CI_NATIVE_HEAD_SHA: options.nativeHead || (eventName === "pull_request" ? nativeHead : sourceSha),
    CI_PROVENANCE_PATH: `services/${embedded.module}/build/slow-service-ci-partition-provenance.json`,
  };
  const fileSystem = {
    mkdirSync(directory, options) { assert.ok(directory.startsWith("services/")); assert.equal(options.recursive, true); },
    writeFileSync(path, contents) { writes.push([path, String(contents)]); },
  };
  const github = { rest: { actions } };
  try {
    await captureSlowServiceProvenance({
      github,
      context,
      env,
      module: options.module || embedded.module,
      fileSystem,
      wait: async milliseconds => { snapshotWaits.push([milliseconds, artifactRequestCount]); },
    });
    assert.equal(writes.length, 1);
    assert.equal(writes[0][0], env.CI_PROVENANCE_PATH);
    return { ok: true, calls, writes, snapshotWaits, provenance: JSON.parse(writes[0][1]) };
  } catch (error) {
    return { ok: false, calls, writes, snapshotWaits, error: error.message };
  }
}

(async () => {
  assert.equal(jobRows.length, 107);
  assert.equal(artifactRows.length, 107);
  for (const embedded of input.scripts) {
    assert.ok(embedded.script.includes("capture-slow-service-provenance.cjs"));
    assert.ok(embedded.script.includes("module: process.env.CI_MODULE"));
    const validCases = [
      { eventName: "pull_request" },
      { eventName: "pull_request", runName: "CI — Validation",
        apiPullRequests: [{ number: 42, base: { sha: baseSha }, head: { sha: nativeHead } }] },
      // The association base follows the live base branch, so a base that moved
      // after the event still binds through the canonical title.
      { eventName: "pull_request", runName: "CI — Validation",
        apiPullRequests: [{ number: 42, base: { sha: wrongSha }, head: { sha: nativeHead } }] },
      { eventName: "push", refName: "develop" },
      { eventName: "workflow_dispatch", refName: "release/2026", runName: "CI — Validation" },
      { eventName: "pull_request", runAttempt: 2 },
    ];
    for (const options of validCases) {
      const result = await runFor(embedded, options);
      assert.equal(result.ok, true, `${embedded.module}/${options.eventName}: ${result.error}`);
      const attempts = options.runAttempt || 1;
      const expectedKinds = [
        "run", ...Array(attempts * 2).fill("jobs"),
        "artifacts", "artifacts", "artifacts", "artifacts",
      ];
      assert.deepEqual(result.calls.map(([kind]) => kind), expectedKinds);
      assert.deepEqual(result.snapshotWaits, [[1000, 2]]);
      assert.deepEqual(
        result.calls.filter(([kind]) => kind === "jobs").map(([, request]) => request.page),
        Array.from({ length: attempts }, () => [1, 2]).flat(),
      );
      assert.deepEqual(
        result.calls.filter(([kind]) => kind === "jobs").map(([, request]) => request.attempt_number),
        Array.from({ length: attempts }, (_, index) => [index + 1, index + 1]).flat(),
      );
      assert.deepEqual(
        result.calls.filter(([kind]) => kind === "artifacts").map(([, request]) => request.page),
        [1, 2, 1, 2],
      );
      assert.equal(result.provenance.run.head_sha, nativeHead);
      assert.equal(result.provenance.run.tested_source_sha,
        options.eventName === "pull_request" ? testedMerge : nativeHead);
      const expectedTitle = options.eventName === "pull_request"
        ? `CI — Validation pr-42 base-${baseSha} head-${nativeHead}`
        : `CI — Validation ${options.refName || "develop"}`;
      assert.equal(result.provenance.run.api_name, options.runName || expectedTitle);
      assert.equal(result.provenance.run.name, "CI — Validation");
      assert.equal(result.provenance.run.display_title, expectedTitle);
      assert.equal(result.provenance.run.run_attempt, attempts);
      assert.equal(result.provenance.attempts.length, attempts);
      for (const attempt of result.provenance.attempts) {
        assert.equal(attempt.jobs.length, jobRows.length);
        for (const job of attempt.jobs) {
          assert.equal(job.head_sha, result.provenance.run.head_sha);
          assert.equal(job.run_attempt, attempt.attempt, "raw API attempt is preserved per snapshot");
        }
        assert.equal(
          attempt.jobs[0].id,
          coreJobRows[0].id + (attempt.attempt - 1) * 10000,
          "attempt snapshots retain cloned job IDs",
        );
      }
      assert.equal(result.provenance.artifacts.items.length, artifactRows.length);
      for (const artifact of result.provenance.artifacts.items) {
        assert.equal(artifact.workflow_run.head_sha, result.provenance.run.head_sha);
      }
      if (options.eventName === "pull_request") {
        assert.equal(result.provenance.run.pull_request.head_sha, nativeHead);
        assert.equal(result.provenance.run.tested_source_sha, testedMerge);
      } else {
        assert.equal(result.provenance.run.head_sha, result.provenance.run.tested_source_sha);
      }
    }

    const wrongIdentityCases = [
      { label: "wrong run head", options: { eventName: "pull_request", runHead: wrongSha } },
      { label: "wrong PR number", options: { eventName: "pull_request",
        apiPullRequests: [{ number: 43, base: { sha: baseSha }, head: { sha: nativeHead } }] } },
      { label: "wrong PR head", options: { eventName: "pull_request",
        apiPullRequests: [{ number: 42, base: { sha: baseSha }, head: { sha: wrongSha } }] } },
      { label: "ambiguous PR association", options: { eventName: "pull_request",
        apiPullRequests: [
          { number: 42, base: { sha: baseSha }, head: { sha: nativeHead } },
          { number: 42, base: { sha: baseSha }, head: { sha: nativeHead } },
        ] } },
      { label: "wrong display title", options: { eventName: "pull_request", displayTitle: "unbound PR title" } },
      { label: "unrelated API name", options: { eventName: "pull_request", runName: "CI — Security" } },
      { label: "wrong workflow path", options: { eventName: "pull_request", runPath: ".github/workflows/other.yml" } },
      { label: "wrong event", options: { eventName: "pull_request", runEvent: "push" } },
      { label: "wrong tested source", options: { eventName: "pull_request", sourceSha: wrongSha, contextSha: testedMerge } },
      { label: "wrong context source", options: { eventName: "pull_request", contextSha: wrongSha } },
      { label: "wrong native head", options: { eventName: "pull_request", nativeHead: wrongSha } },
      { label: "wrong attempt", options: { eventName: "pull_request", runAttempt: 1, apiRunAttempt: 2 } },
      { label: "wrong repository", options: { eventName: "pull_request", runRepository: "other/repository" } },
      { label: "wrong dispatch title", options: { eventName: "workflow_dispatch", refName: "release/2026", runName: "CI — Validation develop" } },
      { label: "unsupported module", options: { eventName: "pull_request", module: "unsupported-service" } },
    ];
    for (const { label, options } of wrongIdentityCases) {
      const result = await runFor(embedded, options);
      assert.equal(result.ok, false, `${embedded.module} accepted ${label}`);
      assert.ok(result.calls.length <= 1, `reject ${label} before job/artifact lookup`);
    }

    const incompleteJobs = await runFor(embedded, {
      eventName: "pull_request", incompleteJobsPage: 2,
    });
    assert.equal(incompleteJobs.ok, false, `${embedded.module} accepted incomplete jobs pagination`);
    assert.match(incompleteJobs.error, /Incomplete attempt 1 job page 2/);
    assert.deepEqual(incompleteJobs.calls.map(([kind]) => kind), ["run", "jobs", "jobs"]);

    const incompleteArtifacts = await runFor(embedded, {
      eventName: "pull_request", incompleteArtifactsPage: 2,
    });
    assert.equal(incompleteArtifacts.ok, false, `${embedded.module} accepted incomplete artifact pagination`);
    assert.match(incompleteArtifacts.error, /two consecutive identical complete [a-z-]+ partition artifact snapshots/);
    assert.deepEqual(
      incompleteArtifacts.calls.map(([kind]) => kind),
      ["run", "jobs", "jobs", ...Array(8).fill("artifacts")],
    );
    assert.deepEqual(incompleteArtifacts.snapshotWaits, [[1000, 2], [1000, 4], [1000, 6]]);
    assert.equal(incompleteArtifacts.writes.length, 0);

    const uploadedArtifact = {
      id: 3000, name: "unrelated-artifact-uploaded-between-pages", expired: false,
      size_in_bytes: 512, created_at: "2026-10-30T02:01:00Z",
      workflow_run: { id: runId, head_sha: nativeHead },
    };
    const uploadedRows = [uploadedArtifact, ...artifactRows];
    const uploadBetweenPages = await runFor(embedded, {
      eventName: "pull_request",
      artifactResponse(round, request) {
        const rows = round === 0 && request.page === 1 ? artifactRows : uploadedRows;
        return {
          total_count: rows.length,
          artifacts: rowsForPage(rows, request),
        };
      },
    });
    assert.equal(uploadBetweenPages.ok, true, `${embedded.module} did not recover after an upload between pages`);
    assert.deepEqual(
      uploadBetweenPages.calls.filter(([kind]) => kind === "artifacts").map(([, request]) => request.page),
      [1, 2, 1, 2, 1, 2],
    );
    assert.equal(uploadBetweenPages.provenance.artifacts.total_count, artifactRows.length + 1);
    assert.equal(uploadBetweenPages.provenance.artifacts.items[0].id, uploadedArtifact.id);

    const shiftedDuplicatePage = await runFor(embedded, {
      eventName: "pull_request",
      artifactResponse(round, request, rows) {
        if (round < 2 && request.page === 2) {
          return {
            total_count: rows.length,
            artifacts: rows.slice(99, 106),
          };
        }
        const start = (request.page - 1) * request.per_page;
        return {
          total_count: rows.length,
          artifacts: rows.slice(start, start + request.per_page),
        };
      },
    });
    assert.equal(shiftedDuplicatePage.ok, true, `${embedded.module} did not retry a shifted duplicate page`);
    assert.deepEqual(
      shiftedDuplicatePage.calls.filter(([kind]) => kind === "artifacts").map(([, request]) => request.page),
      [1, 2, 1, 2, 1, 2, 1, 2],
    );
    assert.equal(shiftedDuplicatePage.provenance.artifacts.items.length, artifactRows.length);
    assert.equal(
      new Set(shiftedDuplicatePage.provenance.artifacts.items.map(artifact => artifact.id)).size,
      artifactRows.length,
    );

    // Change this module's own partition artifact; only those must be stable.
    const ownIndex = artifactRows.findIndex(artifact => artifact.name.endsWith(`-${embedded.module}-partition-1`));
    const changedMetadataRows = artifactRows.map(artifact => ({ ...artifact }));
    changedMetadataRows[ownIndex] = { ...changedMetadataRows[ownIndex], size_in_bytes: 2048 };
    const changesBetweenSnapshots = await runFor(embedded, {
      eventName: "pull_request",
      artifactResponse(round, request) {
        const rows = round === 0 ? artifactRows : changedMetadataRows;
        return {
          total_count: rows.length,
          artifacts: rowsForPage(rows, request),
        };
      },
    });
    assert.equal(changesBetweenSnapshots.ok, true, `${embedded.module} did not converge after complete snapshots changed`);
    assert.deepEqual(
      changesBetweenSnapshots.calls.filter(([kind]) => kind === "artifacts").map(([, request]) => request.page),
      [1, 2, 1, 2, 1, 2],
    );
    assert.equal(changesBetweenSnapshots.provenance.artifacts.items[ownIndex].size_in_bytes, 2048);
    assert.deepEqual(changesBetweenSnapshots.snapshotWaits, [[1000, 2], [1000, 4]]);

    const changedIdentityRows = artifactRows.map(artifact => ({ ...artifact }));
    changedIdentityRows[ownIndex] = { ...changedIdentityRows[ownIndex], id: 9000 };
    const changedIdsBetweenSnapshots = await runFor(embedded, {
      eventName: "pull_request",
      artifactResponse(round, request) {
        const rows = round === 0 ? artifactRows : changedIdentityRows;
        return {
          total_count: rows.length,
          artifacts: rowsForPage(rows, request),
        };
      },
    });
    assert.equal(changedIdsBetweenSnapshots.ok, true, `${embedded.module} did not converge after complete snapshots changed IDs`);
    assert.deepEqual(
      changedIdsBetweenSnapshots.calls.filter(([kind]) => kind === "artifacts").map(([, request]) => request.page),
      [1, 2, 1, 2, 1, 2],
    );
    assert.equal(changedIdsBetweenSnapshots.provenance.artifacts.total_count, artifactRows.length);
    assert.equal(changedIdsBetweenSnapshots.provenance.artifacts.items[ownIndex].id, 9000);

    const neverStable = await runFor(embedded, {
      eventName: "pull_request",
      artifactResponse(round, request) {
        const rows = round % 2 === 0 ? artifactRows : changedMetadataRows;
        return {
          total_count: rows.length,
          artifacts: rowsForPage(rows, request),
        };
      },
    });
    assert.equal(neverStable.ok, false, `${embedded.module} accepted snapshots that never stabilized`);
    assert.match(neverStable.error, /two consecutive identical complete [a-z-]+ partition artifact snapshots/);
    assert.equal(neverStable.calls.filter(([kind]) => kind === "artifacts").length, 8);
    assert.equal(neverStable.writes.length, 0);

    // Other jobs keep uploading while the aggregate lists: a listing that
    // grows by an unrelated artifact every time still converges at once.
    const othersUploading = await runFor(embedded, {
      eventName: "pull_request",
      artifactResponse(round, request) {
        const rows = artifactRows.concat(Array.from({ length: round + 1 }, (_, index) => ({
          id: 5000 + index, name: `uploading-artifact-${index}`, expired: false,
          size_in_bytes: 512, created_at: "2026-10-30T02:00:00Z",
          workflow_run: { id: runId, head_sha: nativeHead },
        })));
        return { total_count: rows.length, artifacts: rowsForPage(rows, request) };
      },
    });
    assert.equal(othersUploading.ok, true, `${embedded.module} failed while unrelated artifacts were uploading: ${othersUploading.error}`);
    assert.equal(othersUploading.calls.filter(([kind]) => kind === "artifacts").length, 4);

    const providerError = await runFor(embedded, {
      eventName: "pull_request", artifactProviderError: "provider unavailable",
    });
    assert.equal(providerError.ok, false, `${embedded.module} accepted an artifact provider error`);
    assert.equal(providerError.error, "provider unavailable");
    assert.deepEqual(
      providerError.calls.map(([kind]) => kind),
      ["run", "jobs", "jobs", "artifacts", "artifacts"],
    );
    assert.equal(providerError.writes.length, 0);
  }
})().catch(error => { console.error(error); process.exitCode = 1; });
"""
try:
    fixture_result = subprocess.run(
        ["node", "-e", capture_node],
        input=json.dumps({"helper": str(helper_path), "scripts": capture_scripts}),
        check=True,
        capture_output=True,
        text=True,
    )
except (OSError, subprocess.CalledProcessError) as exc:
    raise SystemExit(f"ci workflow: shared provenance capture fixture failed: {exc}") from exc

coverage_report_step = find_step(module_ci, "build-and-test", "Upload Coverage Report", "ci workflow")
require_equal(
    coverage_report_step, ("with", "name"),
    "jacoco-${{ matrix.module }}-${{ matrix.partition }}-report-${{ github.sha }}-attempt-${{ github.run_attempt }}",
    "ci workflow",
)

require_equal(
    junit_results_step,
    ("with", "if-no-files-found"),
    "warn",
    "ci workflow",
)
require_equal(
    junit_results_step,
    ("with", "retention-days"),
    "14",
    "ci workflow",
)

gradle_build = Path(sys.argv[6]).read_text(encoding="utf-8")
root_configuration, subproject_configuration = gradle_build.split("subprojects {", 1)
def live_spotbugs_kotlin(source):
    # Mask literals as non-syntax tokens, except the exact ordinary XML argument.
    # Kotlin block comments can nest and are replaced with separating whitespace.
    token = re.compile(r'"""[\s\S]*?"""|"(?:\\.|[^"\\])*"|//[^\n]*|/\*')
    cursor = 0
    output = []
    while (match := token.search(source, cursor)) is not None:
        output.append(source[cursor:match.start()])
        cursor = match.end()
        if match.group() == "/*":
            depth = 1
            while depth:
                marker = re.search(r"/\*|\*/", source[cursor:])
                if marker is None:
                    raise AssertionError("Unterminated Kotlin block comment")
                cursor += marker.end()
                depth += 1 if marker.group() == "/*" else -1
            output.append(" ")
        elif match.group().startswith("//"):
            output.append(" ")
        else:
            output.append(match.group() if match.group() == '"xml"' else "\x00")
    output.append(source[cursor:])
    return "".join(output)


def has_spotbugs_xml_report(source):
    return re.search(
        r'tasks\.withType<SpotBugsTask>\(\)\.configureEach\s*\{\s*'
        r'enabled = fullCheck\s*reports\.create\("xml"\)\s*\{\s*'
        r'required\.set\(true\)\s*\}',
        live_spotbugs_kotlin(source),
    ) is not None


spotbugs_fixture = 'tasks.withType<SpotBugsTask>().configureEach { enabled = fullCheck %s }'
xml_fixture = 'reports.create("xml") { required.set(true) }'
assert has_spotbugs_xml_report(spotbugs_fixture % xml_fixture)
assert not has_spotbugs_xml_report(spotbugs_fixture % ("/* nested /* fixture */ " + xml_fixture + " */"))
assert not has_spotbugs_xml_report('val example = """' + (spotbugs_fixture % xml_fixture) + '"""')
assert not has_spotbugs_xml_report(spotbugs_fixture % ('"""' + xml_fixture + '"""'))
if not has_spotbugs_xml_report(subproject_configuration):
    raise SystemExit("Module SpotBugs tasks must emit XML reports for failed CI diagnostics")
game_session_build = (
    Path(sys.argv[6]).resolve().parent / "services/game-session-service/build.gradle.kts"
)
game_session_build_text = game_session_build.read_text(encoding="utf-8")
linux_integration_fork_policy = re.search(
    r'tasks\.named<Test>\("integrationTest"\)\s*\{\s*'
    r'if \(System\.getProperty\("os\.name"\)\.lowercase\(\)\.startsWith\("linux"\)\)\s*\{\s*'
    r'maxParallelForks = minOf\(2,\s*gradle\.startParameter\.maxWorkerCount\)\s*'
    r'\}\s*maxHeapSize = "1g"\s*\}',
    re.sub(r"//[^\n]*", "", game_session_build_text),
    re.DOTALL,
)
if linux_integration_fork_policy is None:
    raise SystemExit(
        "game-session-service/build.gradle.kts: integration forks must be Linux-only, "
        "capped at two and Gradle workers, with serial methods and a 1g heap"
    )
if re.findall(r"JavaLanguageVersion\.of\((\d+)\)", gradle_build) != ["25", "25", "25"]:
    raise SystemExit("build.gradle.kts: root, Buf, and subproject toolchains must all select Java 25")
if re.findall(r"options\.release\.set\((\d+)\)", gradle_build) != ["25", "25"]:
    raise SystemExit("build.gradle.kts: Buf and subproject compilation must both target release 25")
buf_java_setup = find_step(ci, "buf-check", "Set up Java for remote generator compatibility proof", "ci workflow")
require_equal(buf_java_setup, ("with", "java-version"), "25", "ci workflow")
for expected in (
    'val slowServiceCiPartitionCounts = mapOf("account-service" to 4, "game-session-service" to 4, "world-management-service" to 2)',
    'providers.gradleProperty("slowServiceCiPartitionModule").orNull',
    'if ((slowServiceCiPartition == null) != (slowServiceCiPartitionModule == null))',
    'slowServiceCiPartitionCounts[slowServiceCiPartitionModule]',
    'slowServiceCiPartition !in (1..partitionCount).map { it.toString() }',
):
    if expected not in root_configuration:
        raise SystemExit(f"build.gradle.kts: root partition/module binding is missing {expected!r}")
if 'if (project.name == slowServiceCiPartitionModule) {' not in subproject_configuration:
    raise SystemExit("build.gradle.kts: selectors must apply only to the explicitly selected module")
if 'providers.gradleProperty("slowServiceCiPartition")' in subproject_configuration:
    raise SystemExit("build.gradle.kts: partition arguments must be validated once before configuring subprojects")

test_logging_match = re.search(
    (
        r"tasks\.withType<Test>\(\)\.configureEach\s*\{\s*"
        r"testLogging\s*\{(?P<settings>.*?)\n\s*\}\s*\}"
    ),
    gradle_build,
    re.DOTALL,
)
if test_logging_match is None:
    raise SystemExit(
        "build.gradle.kts: missing canonical Test task logging configuration"
    )
test_logging_settings = test_logging_match.group("settings")
for expected in (
    "exceptionFormat = TestExceptionFormat.FULL",
    "showExceptions = true",
    "showCauses = true",
    "showStackTraces = true",
):
    if expected not in test_logging_settings:
        raise SystemExit(
            f"build.gradle.kts: Test task failure logging must include {expected!r}"
        )
if re.search(r"\bevents\s*(?:=|\()", test_logging_settings):
    raise SystemExit(
        "build.gradle.kts: Test task failure logging must preserve inherited events"
    )
if "showStandardStreams = true" in test_logging_settings:
    raise SystemExit(
        "build.gradle.kts: Test task failure logging must not expose standard streams"
    )

require_equal(
    ci,
    ("jobs", "changes", "permissions"),
    # Reads only: the develop merge push looks up the PR run it may reuse.
    {"contents": "read", "actions": "read", "pull-requests": "read"},
    "ci workflow",
)
ci_classifier_checkout = find_step(
    ci, "changes", "Check out change classifier", "ci workflow"
)
require_equal(
    ci_classifier_checkout,
    ("with", "ref"),
    "${{ github.event_name == 'pull_request' && github.event.pull_request.base.sha || github.sha }}",
    "ci workflow",
)
ci_compute_step = find_step(ci, "changes", "Compute affected jobs", "ci workflow")
classifier_inventories = load_classifier_module_inventories(sys.argv[5])
for output_key, constant_name, inventory_key in (
    ("affected_modules", "completeModules", "allModules"),
    ("bootable_modules", "completeBootableModules", "bootableModules"),
):
    expected = classifier_inventories.get(inventory_key)
    if not isinstance(expected, list):
        raise SystemExit(
            f"classifier inventory export {inventory_key!r} must be an array"
        )
    actual = parse_shared_array(
        value_at(ci_compute_step, ("with", "script"), "ci workflow"),
        constant_name,
        "ci workflow",
    )
    if actual != expected:
        raise SystemExit(
            f"ci workflow: shared {constant_name} must exactly match classifier export "
            f"{inventory_key}, got {actual!r}, expected {expected!r}"
        )
    require_contains(
        ci_compute_step,
        ("with", "script"),
        f"{output_key}: {constant_name}",
        "ci workflow",
    )

require_equal(
    ci,
    ("jobs", "changes", "outputs", "lightweight_only"),
    "${{ steps.compute.outputs.lightweight_only }}",
    "ci workflow",
)
require_equal(
    ci,
    ("jobs", "changes", "outputs", "postgres_runtime_proof_changed"),
    "${{ steps.compute.outputs.postgres_runtime_proof_changed }}",
    "ci workflow",
)
require_equal(
    ci,
    ("jobs", "postgres-runtime-upgrade-proof", "needs"),
    ["changes"],
    "ci workflow",
)
require_contains(
    ci,
    ("jobs", "postgres-runtime-upgrade-proof", "if"),
    "needs.changes.outputs.postgres_runtime_proof_changed == 'true'",
    "ci workflow",
)
postgres_runtime_proof_step = find_step(
    ci,
    "postgres-runtime-upgrade-proof",
    "Prove PostgreSQL 16 to 18 logical restore on isolated Docker volumes",
    "ci workflow",
)
require_equal(
    postgres_runtime_proof_step,
    ("env", "FIREMUD_POSTGRES_RUNTIME_DOCKER_PROOF"),
    "required",
    "ci workflow",
)
require_equal(
    postgres_runtime_proof_step,
    ("run",),
    "bash ./dev-tools/tests/postgres-runtime-upgrade-contract.sh",
    "ci workflow",
)
postgres_runtime_fallback = find_step(
    ci, "dev-tool-contract-checks", "Validate dev tool contracts", "ci workflow"
)
require_equal(
    postgres_runtime_fallback,
    ("env", "POSTGRES_RUNTIME_PROOF_CHANGED"),
    "${{ needs.changes.outputs.postgres_runtime_proof_changed }}",
    "ci workflow",
)
if not re.search(
    r'^if \[\[ "\$POSTGRES_RUNTIME_PROOF_CHANGED" != "true" \]\]; then\n'
    r"[ \t]+TIMEFORMAT='bash ./dev-tools/tests/postgres-runtime-upgrade-contract\.sh:[^\n]*\n"
    r"[ \t]+time bash ./dev-tools/tests/postgres-runtime-upgrade-contract\.sh\nfi$",
    postgres_runtime_fallback["run"],
    re.M,
):
    raise SystemExit(
        "ci workflow: deferred PostgreSQL contract must run only when the dedicated proof is skipped"
    )
validation_gate_needs = value_at(
    ci, ("jobs", "validation-gate", "needs"), "ci workflow"
)
if "postgres-runtime-upgrade-proof" not in validation_gate_needs:
    raise SystemExit(
        "ci workflow: PostgreSQL runtime proof must feed the existing Validation Gate"
    )
validation_gate_steps = value_at(
    ci, ("jobs", "validation-gate", "steps"), "ci workflow"
)
gate_enforcement_steps = [
    step
    for step in validation_gate_steps
    if isinstance(step, dict) and step.get("name") == "Enforce validation success"
]
if len(gate_enforcement_steps) != 1:
    raise SystemExit("ci workflow: expected one Validation Gate enforcement step")
# Execute the real enforcement shell with controlled upstream outcomes, without CI or Gradle.
gate = gate_enforcement_steps[0]
for group_id in groups:
    require_list_item(ci, ("jobs", "validation-gate", "needs"), group_id, "ci workflow")
for variable, job_id in (("BUILD_AND_TEST", "build-and-test"),
                         ("BUILD_AND_TEST_ACCOUNT", "build-and-test-account"),
                         ("BUILD_AND_TEST_GAME_SESSION", "build-and-test-game-session"),
                         ("BUILD_AND_TEST_WORLD", "build-and-test-world")):
    require_equal(gate, ("env", variable), "${{ needs." + job_id + ".result }}", "ci workflow")
require_equal(gate, ("env", "OTHER_MODULES_AFFECTED"),
              "${{ needs.changes.outputs.other_module_check_matrix != '[]' }}", "ci workflow")
base_env = {name: "success" for name in gate["env"]}
for name in ("DOCS_CHANGED", "FRONTEND_CHANGED", "PYTHON_CHANGED", "DESIGN_DOCS_CHANGED",
             "VALIDATION_PYTHON_CHANGED", "POSTGRES_RUNTIME_PROOF_CHANGED",
             "ACCOUNT_MODULE_AFFECTED", "GAME_SESSION_MODULE_AFFECTED", "WORLD_MODULE_AFFECTED", "OTHER_MODULES_AFFECTED",
             "QUICK_CHECKS"):
    base_env[name] = "true"
base_env["LIGHTWEIGHT_ONLY"] = "false"
base_env["AFFECTED_MODULES"] = '["account-service","game-session-service","common-security"]'
def gate_case(changes, expected):
    result = subprocess.run(["bash", "-e", "-c", gate["run"]], env={**os.environ, **base_env, **changes}, capture_output=True, text=True)
    if (result.returncode == 0) != expected:
        raise SystemExit(f"Validation Gate fixture {changes} unexpectedly returned {result.returncode}: {result.stdout} {result.stderr}")
require_list_item(ci, ("jobs", "validation-gate", "needs"), SPLIT_JOB, "ci workflow")
require_equal(gate, ("env", "DEV_TOOL_VALIDATION_CONTRACTS"),
              "${{ needs.dev-tool-validation-contracts.result }}", "ci workflow")
gate_case({}, True)
for sibling in ("DEV_TOOL_CONTRACT_CHECKS", "DEV_TOOL_VALIDATION_CONTRACTS"):
    for outcome in ("failure", "cancelled", "skipped", "timed_out", ""):
        gate_case({sibling: outcome}, False)
# Lightweight documentation and validation-Python retain their original lane.
for design, validation in (("false", "false"), ("true", "false"), ("false", "true"), ("true", "true")):
    lightweight = {"LIGHTWEIGHT_ONLY": "true", "DESIGN_DOCS_CHANGED": design,
                   "VALIDATION_PYTHON_CHANGED": validation,
                   "DEV_TOOL_CONTRACT_CHECKS": "success" if "true" in (design, validation) else "skipped",
                   "DEV_TOOL_VALIDATION_CONTRACTS": "skipped"}
    gate_case(lightweight, True)
    for outcome in ("failure", "cancelled", ""):
        gate_case({**lightweight, "DEV_TOOL_VALIDATION_CONTRACTS": outcome}, False)
for flag, result, aggregate in (
    ("OTHER_MODULES_AFFECTED", "BUILD_AND_TEST", None),
    ("ACCOUNT_MODULE_AFFECTED", "BUILD_AND_TEST_ACCOUNT", "ACCOUNT_COVERAGE_AGGREGATE"),
    ("GAME_SESSION_MODULE_AFFECTED", "BUILD_AND_TEST_GAME_SESSION", "GAME_SESSION_COVERAGE_AGGREGATE"),
    ("WORLD_MODULE_AFFECTED", "BUILD_AND_TEST_WORLD", "WORLD_COVERAGE_AGGREGATE"),
):
    for outcome in ("failure", "cancelled", "skipped", "timed_out", ""):
        gate_case({result: outcome}, False)
    unaffected = {flag: "false", result: "skipped"}
    if aggregate:
        unaffected[aggregate] = "skipped"
        for outcome in ("failure", "cancelled", "skipped"):
            gate_case({aggregate: outcome}, False)
    gate_case(unaffected, True)
    gate_case({**unaffected, result: "failure"}, False)
gate_case({"CHANGES_RESULT": "failure"}, False)
gate_case({"WORKFLOW_LINT": "failure"}, False)
gate_case({"OTHER_MODULES_AFFECTED": "false", "ACCOUNT_MODULE_AFFECTED": "false",
           "GAME_SESSION_MODULE_AFFECTED": "false", "WORLD_MODULE_AFFECTED": "false",
           "AFFECTED_MODULES": "[]",
           "BUILD_AND_TEST": "skipped", "BUILD_AND_TEST_ACCOUNT": "skipped",
           "BUILD_AND_TEST_GAME_SESSION": "skipped", "ACCOUNT_COVERAGE_AGGREGATE": "skipped",
           "GAME_SESSION_COVERAGE_AGGREGATE": "skipped", "BUILD_AND_TEST_WORLD": "skipped",
           "WORLD_COVERAGE_AGGREGATE": "skipped"}, True)
# Stacked PR quick checks: a compile replaces the module test shards, and the
# compile result is required exactly when quick checks were selected.
require_list_item(ci, ("jobs", "validation-gate", "needs"), "quick-compile", "ci workflow")
require_equal(gate, ("env", "QUICK_CHECKS"), "${{ needs.changes.outputs.quick_checks }}", "ci workflow")
require_equal(gate, ("env", "QUICK_COMPILE"), "${{ needs.quick-compile.result }}", "ci workflow")
quick_only = {"OTHER_MODULES_AFFECTED": "false", "ACCOUNT_MODULE_AFFECTED": "false",
              "GAME_SESSION_MODULE_AFFECTED": "false", "WORLD_MODULE_AFFECTED": "false",
              "AFFECTED_MODULES": "[]",
              "BUILD_AND_TEST": "skipped", "BUILD_AND_TEST_ACCOUNT": "skipped",
              "BUILD_AND_TEST_GAME_SESSION": "skipped", "ACCOUNT_COVERAGE_AGGREGATE": "skipped",
              "GAME_SESSION_COVERAGE_AGGREGATE": "skipped", "BUILD_AND_TEST_WORLD": "skipped",
              "WORLD_COVERAGE_AGGREGATE": "skipped", "QUICK_CHECKS": "true", "QUICK_COMPILE": "success"}
gate_case(quick_only, True)
for outcome in ("failure", "cancelled", "skipped", "timed_out", ""):
    gate_case({**quick_only, "QUICK_COMPILE": outcome}, False)
gate_case({**quick_only, "QUICK_CHECKS": "false"}, False)
gate_case({**quick_only, "QUICK_CHECKS": "false", "QUICK_COMPILE": "skipped"}, True)
quick_job = ci["jobs"]["quick-compile"]
require_equal(quick_job, ("needs",), ["changes"], "ci workflow")
require_equal(quick_job, ("permissions",), {"contents": "read"}, "ci workflow")
require_equal(quick_job, ("if",), "${{ (github.event_name != 'pull_request' || github.event.action != 'edited' || github.event.changes.base.ref != null) && needs.changes.outputs.quick_checks == 'true' }}", "ci workflow")
compile_steps = [step for step in quick_job["steps"] if step.get("name") == "Compile affected modules"]
if len(compile_steps) != 1:
    raise SystemExit("Quick compile must have one Compile affected modules step")
for required in (':testClasses"', ':integrationTestClasses"', ':crossServiceTestClasses"',
                 'src/test/java/integration', 'src/test/java/crossservice', ':load-testing:gatlingClasses"'):
    if required not in compile_steps[0]["run"]:
        raise SystemExit(f"Quick compile must compile every test suite: missing {required}")
# Gates for one PR head take turns, so the Full CI check and write never interleave.
require_equal(ci["jobs"]["validation-gate"], ("concurrency",), {
    "group": "${{ github.event_name == 'pull_request' && format('full-ci-status-{0}', github.event.pull_request.head.sha) || format('validation-gate-{0}', github.run_id) }}",
    "cancel-in-progress": "false",
    "queue": "max",
}, "ci workflow")
status_steps = [step for step in ci["jobs"]["validation-gate"]["steps"] if step.get("name") == "Publish full-checks status"]
if len(status_steps) != 1 or ci["jobs"]["validation-gate"]["steps"][-1] is not status_steps[0]:
    raise SystemExit("Validation Gate must end by publishing the Full CI status")
status_script = status_steps[0]["with"]["script"]
for required in ('const state = cancelled ? "error" : quick ? "pending" : (passed ? "success" : "failure");', 'context: "Full CI"',
                 "sha: pr.head.sha", "github.rest.pulls.get(", "listCommitStatusesForRef("):
    if required not in status_script:
        raise SystemExit(f"Full CI status must keep {required}")
require_equal(status_steps[0], ("env", "ENFORCE_OUTCOME"), "${{ steps.enforce.outcome }}", "ci workflow")
require_equal(status_steps[0], ("env", "JOB_STATUS"), "${{ job.status }}", "ci workflow")
require_equal(status_steps[0], ("env", "CANCELLED_PREREQUISITE"), "${{ contains(needs.*.result, 'cancelled') }}", "ci workflow")
require_equal(status_steps[0], ("env", "FAILED_PREREQUISITE"), "${{ contains(needs.*.result, 'failure') }}", "ci workflow")
require_equal(
    gate_enforcement_steps[0],
    ("env", "POSTGRES_RUNTIME_PROOF_CHANGED"),
    "${{ needs.changes.outputs.postgres_runtime_proof_changed }}",
    "ci workflow",
)
require_equal(
    gate_enforcement_steps[0],
    ("env", "POSTGRES_RUNTIME_UPGRADE_PROOF"),
    "${{ needs.postgres-runtime-upgrade-proof.result }}",
    "ci workflow",
)
require_contains(
    gate_enforcement_steps[0],
    ("run",),
    'echo "PostgreSQL Runtime Upgrade Proof => $POSTGRES_RUNTIME_UPGRADE_PROOF (changed=$POSTGRES_RUNTIME_PROOF_CHANGED)"',
    "ci workflow",
)
require_equal(
    ci,
    ("jobs", "python-script-validation", "needs"),
    ["changes"],
    "ci workflow",
)
require_contains(
    ci,
    ("jobs", "python-script-validation", "if"),
    "needs.changes.outputs.python_changed == 'true'",
    "ci workflow",
)
python_step = find_step(
    ci, "python-script-validation", "Validate tracked Python scripts", "ci workflow"
)
require_contains(
    python_step,
    ("run",),
    'ruff check --force-exclude "${python_files[@]}"',
    "ci workflow",
)
require_equal(
    ci,
    ("jobs", "dev-tool-contract-checks", "needs"),
    ["changes"],
    "ci workflow",
)
require_contains(
    ci,
    ("jobs", "dev-tool-contract-checks", "if"),
    "needs.changes.outputs.design_docs_changed == 'true'",
    "ci workflow",
)
require_contains(
    ci,
    ("jobs", "dev-tool-contract-checks", "if"),
    "needs.changes.outputs.validation_python_changed == 'true'",
    "ci workflow",
)
require_contains(
    ci,
    ("jobs", "dev-tool-contract-checks", "if"),
    "needs.changes.outputs.lightweight_only != 'true'",
    "ci workflow",
)
require_equal(
    ci,
    ("jobs", "docs-check", "needs"),
    ["changes"],
    "ci workflow",
)
docs_step = find_step(ci, "docs-check", "Build documentation site", "ci workflow")
require_contains(
    docs_step,
    ("run",),
    "python3 -m mkdocs build --clean",
    "ci workflow",
)
require_contains(
    docs_step,
    ("run",),
    "Strict mode remains deferred until the legacy anchor-warning backlog is removed.",
    "ci workflow",
)
docs_node_step = find_step(ci, "docs-check", "Set Up Node", "ci workflow")
require_equal(
    docs_node_step,
    ("with", "node-version-file"),
    ".node-version",
    "ci workflow",
)
require_equal(
    docs_node_step,
    ("with", "cache-dependency-path"),
    "config/openapi/package-lock.json",
    "ci workflow",
)
docs_dependencies_step = find_step(
    ci, "docs-check", "Install documentation dependencies", "ci workflow"
)
require_contains(
    docs_dependencies_step,
    ("run",),
    "npm ci --prefix config/openapi",
    "ci workflow",
)
docs_python_step = find_step(ci, "docs-check", "🐍 Set Up Python", "ci workflow")
require_equal(docs_python_step, ("with", "requirements"), "docs", "ci workflow")
docs_links_step = find_step(ci, "docs-check", "Lint Markdown and links", "ci workflow")
require_contains(
    docs_links_step,
    ("run",),
    "config/openapi/node_modules/.bin/markdownlint-cli2",
    "ci workflow",
)
require_contains(
    docs_links_step,
    ("run",),
    "CHECK_EXTERNAL_LINKS=${{ github.event_name == 'pull_request' && '0' || '1' }} bash ./dev-tools/docs/link-check.sh",
    "ci workflow",
)
validation_step = find_step(
    ci, "validation-gate", "Enforce validation success", "ci workflow"
)
require_list_item(
    ci,
    ("jobs", "validation-gate", "needs"),
    "dev-tools-readme-contract",
    "ci workflow",
)
if "validation-summary" in ci["jobs"]:
    raise SystemExit("Optional Validation Summary must not delay the original workflow completion")
readme_checkout_step = find_step(
    ci, "dev-tools-readme-contract", "⬇️ Checkout Code", "ci workflow"
)
require_equal(
    ci,
    ("jobs", "dev-tools-readme-contract", "if"),
    "${{ (github.event_name != 'pull_request' || github.event.action != 'edited' || github.event.changes.base.ref != null) && needs.changes.outputs.lightweight_only == 'true' }}",
    "ci workflow",
)
require_equal(
    readme_checkout_step,
    ("with", "persist-credentials"),
    "false",
    "ci workflow",
)
readme_validation_step = find_step(
    ci,
    "dev-tools-readme-contract",
    "🧭 Validate documented dev-tool paths and links",
    "ci workflow",
)
require_equal(
    readme_validation_step,
    ("run",),
    "bash ./dev-tools/tests/dev-tools-readme-contract.sh",
    "ci workflow",
)
require_equal(
    validation_step,
    ("env", "DEV_TOOLS_README_CONTRACT"),
    "${{ needs.dev-tools-readme-contract.result }}",
    "ci workflow",
)
require_contains(
    validation_step,
    ("run",),
    'echo "Validate Documentation => $DOCS_CHECK"',
    "ci workflow",
)
for expected in (
    'if [ "$LIGHTWEIGHT_ONLY" = "true" ]',
    'is_acceptable_optional_result "$result"',
    'if [ "$LIGHTWEIGHT_ONLY" != "true" ] || [ "$PYTHON_CHANGED" = "true" ]',
    'if [ "$LIGHTWEIGHT_ONLY" != "true" ] || [ "$DESIGN_DOCS_CHANGED" = "true" ] || [ "$VALIDATION_PYTHON_CHANGED" = "true" ]',
    'echo "Dev Tools README Contract => $DEV_TOOLS_README_CONTRACT"',
    'if [ "$LIGHTWEIGHT_ONLY" = "true" ] || [ "$DEV_TOOLS_README_CONTRACT" != "skipped" ]; then',
):
    require_contains(validation_step, ("run",), expected, "ci workflow")

complete_contract_step = find_step(
    ci, "dev-tool-contract-checks", "Validate dev tool contracts", "ci workflow"
)
architecture_document_step = find_step(
    ci,
    "dev-tool-contract-checks",
    "Validate architecture document contracts",
    "ci workflow",
)
contract_python_step = find_step(ci, "dev-tool-contract-checks", "🐍 Set Up Python", "ci workflow")
require_equal(
    contract_python_step,
    ("with", "requirements"),
    "${{ (needs.changes.outputs.lightweight_only == 'true' && needs.changes.outputs.design_docs_changed == 'true' && needs.changes.outputs.validation_python_changed != 'true') && 'yaml' || 'ci' }}",
    "ci workflow",
)
validate_ci_script_execution(ci)
require_no_step(
    ci,
    "helm-render-validation",
    "Validate hosted Gateway bridge contract",
    "ci workflow",
)
for job_id, name_suffix, command in CI_GATING_STEPS:
    for description, changes in (
        ("missing command", {"run": "true"}),
        ("disabled step", {"if": "${{ false }}"}),
        ("ignored failure", {"continue-on-error": "true"}),
        ("heredoc decoy", {"run": f"cat <<'EOF'\n{command}\nEOF"}),
        ("comment decoy", {"run": f"# {command}"}),
    ):
        mutation = mutate_gating_step(ci, job_id, name_suffix, changes)
        try:
            validate_ci_script_execution(mutation)
        except SystemExit:
            continue
        raise SystemExit(
            f"ci script execution contract accepted {name_suffix} {description}"
        )
for command in (*DEV_TOOL_CONTRACT_COMMANDS, VALIDATION_DISCOVERY_COMMAND, REQUIRED_GATE_COMMAND):
    require_dev_tool_contract_command(ci, command)
    for replacement in ("", f"# time {command}", f'echo "time {command}"',
                        f'"time {command}"', f"time {command} || true", f"time {command} &"):
        mutation = mutate_dev_tool_contract_command(ci, command)
        step = find_step(mutation, *contract_command_location(command), "mutated ci workflow")
        step["run"] += "\n" + replacement
        try:
            require_dev_tool_contract_command(mutation, command)
        except SystemExit:
            continue
        raise SystemExit(
            f"ci dev-tool contract execution accepted replacement of {command} with {replacement!r}"
        )
require_architecture_test_handoff(ci)
for description, command in (
    ("missing deferred architecture command", DEFERRED_ARCHITECTURE_COMMAND),
    ("missing validation discovery", VALIDATION_DISCOVERY_COMMAND),
    ("missing required-gate contract", REQUIRED_GATE_COMMAND),
):
    mutation = mutate_dev_tool_contract_command(ci, command)
    try:
        require_architecture_test_handoff(mutation)
    except SystemExit:
        continue
    raise SystemExit(f"ci architecture test handoff accepted {description}")
for description, changes in (
    ("disabled full-path step", {"if": "${{ false }}"}),
    ("ignored full-path failure", {"continue-on-error": "true"}),
):
    mutation = copy.deepcopy(ci)
    step = find_step(
        mutation,
        "dev-tool-contract-checks",
        "Validate dev tool contracts",
        "mutated ci workflow",
    )
    step.update(changes)
    try:
        require_architecture_test_handoff(mutation)
    except SystemExit:
        continue
    raise SystemExit(f"ci architecture test handoff accepted {description}")
for description, changes in (
    ("disabled split step", {"if": "${{ false }}"}),
    ("ignored split failure", {"continue-on-error": "true"}),
    ("missing split command", {"run": "true"}),
):
    mutation = copy.deepcopy(ci)
    find_step(mutation, SPLIT_JOB, SPLIT_STEP, "mutated ci workflow").update(changes)
    try:
        require_architecture_test_handoff(mutation)
    except SystemExit:
        continue
    raise SystemExit(f"ci split contract accepted {description}")
for job_id, suffix, command in (
    ("dev-tool-contract-checks", "Validate dev tool contracts", VALIDATION_DISCOVERY_COMMAND),
    (SPLIT_JOB, SPLIT_STEP, REQUIRED_GATE_COMMAND),
    (SPLIT_JOB, SPLIT_STEP, REMAINING_FULL_RUN_COMMANDS[0]),
):
    mutation = copy.deepcopy(ci)
    find_step(mutation, job_id, suffix, "mutated ci workflow")["run"] += "\n" + command
    try:
        require_architecture_test_handoff(mutation)
    except SystemExit:
        continue
    raise SystemExit("ci split contract accepted duplicate or wrong-lane work")
split_python = find_step(ci, SPLIT_JOB, "🐍 Set Up Python", "ci workflow")
require_equal(split_python, ("uses",), "./.github/actions/setup-python", "ci workflow")
require_equal(split_python, ("with", "requirements"), "ci", "ci workflow")
split_node = find_step(ci, SPLIT_JOB, "Set up Node for Python Markdown contracts", "ci workflow")
if re.fullmatch(r"actions/setup-node@[0-9a-f]{40}", split_node.get("uses", "")) is None:
    raise SystemExit("Split lane must use a commit-pinned actions/setup-node")
require_equal(split_node, ("with", "node-version-file"), ".node-version", "ci workflow")
split_npm = find_step(ci, SPLIT_JOB, "Install pinned Markdown contract dependencies", "ci workflow")
require_equal(split_npm, ("run",), "npm ci --ignore-scripts --no-audit --no-fund --prefix config/openapi", "ci workflow")
for prerequisite in (split_python, split_node, split_npm):
    if "if" in prerequisite or prerequisite.get("continue-on-error", "false") != "false":
        raise SystemExit("Split prerequisite may not be skipped or ignore failure")
split_steps = ci["jobs"][SPLIT_JOB]["steps"]
if not (split_steps.index(split_python) < split_steps.index(split_node) < split_steps.index(split_npm)
        < split_steps.index(find_step(ci, SPLIT_JOB, SPLIT_STEP, "ci workflow"))):
    raise SystemExit("Split contracts must follow pinned Python, Node and npm prerequisites")
require_equal(
    architecture_document_step,
    ("if",),
    "${{ needs.changes.outputs.lightweight_only == 'true' && needs.changes.outputs.design_docs_changed == 'true' }}",
    "ci workflow",
)
architecture_run = value_at(architecture_document_step, ("run",), "ci architecture document contract")
architecture_command = "bash ./dev-tools/tests/architecture-doc-contracts.sh"
if architecture_run not in (
    architecture_command,
    f"TIMEFORMAT='{architecture_command}: real=%3R user=%3U sys=%3S'\ntime {architecture_command}\n",
):
    raise SystemExit("ci architecture document contract must retain its exact executable command with optional timing")

lightweight_python = find_step(ci, "dev-tool-contract-checks", "Validate non-runtime Python contracts", "ci workflow")
require_equal(lightweight_python, ("if",),
              "${{ needs.changes.outputs.lightweight_only == 'true' && needs.changes.outputs.validation_python_changed == 'true' }}",
              "ci workflow")
require_equal(lightweight_python, ("run",),
              "TIMEFORMAT='python3 -m unittest discover -s dev-tools/validation -p test_*.py: real=%3R user=%3U sys=%3S'\n"
              "time python3 -m unittest discover -s dev-tools/validation -p 'test_*.py'\n",
              "ci workflow")
if lightweight_python.get("continue-on-error", "false") != "false":
    raise SystemExit("Lightweight validation-Python contracts must still fail their original lane")

require_contains(
    find_step(ci, SPLIT_JOB, SPLIT_STEP, "ci workflow"),
    ("run",),
    VALIDATION_DISCOVERY_COMMAND,
    "ci workflow",
)
require_contains(
    complete_contract_step,
    ("run",),
    DEV_TOOLS_TEST_DISCOVERY_COMMAND,
    "ci workflow",
)
require_contains(
    complete_contract_step,
    ("run",),
    "bash ./dev-tools/tests/dev-tools-readme-contract.sh",
    "ci workflow",
)
require_contains(
    complete_contract_step,
    ("run",),
    "bash ./dev-tools/tests/gameplay-bridge-network-policy-contract.sh",
    "ci workflow",
)

require_equal(
    security,
    ("jobs", "changes", "permissions", "pull-requests"),
    "read",
    "security workflow",
)
security_classifier_checkout = find_step(
    security, "changes", "Check out change classifier", "security workflow"
)
require_equal(
    security_classifier_checkout,
    ("with", "ref"),
    "${{ github.event_name == 'pull_request' && github.event.pull_request.base.sha || github.sha }}",
    "security workflow",
)
security_compute_step = find_step(
    security, "changes", "Compute security scope", "security workflow"
)
require_contains(
    security_compute_step,
    ("with", "script"),
    "const { classifyGithubChangeScope } = require(classifierPath)",
    "security workflow",
)
require_contains(
    security_compute_step,
    ("with", "script"),
    "await classifyGithubChangeScope(github, context)",
    "security workflow",
)
require_contains(
    security_compute_step,
    ("with", "script"),
    "Base revision predates the change classifier; running the complete security scope.",
    "security workflow",
)
require_equal(
    security,
    ("jobs", "trivy-scan", "if"),
    "${{ (github.event_name != 'pull_request' || github.event.action != 'edited' || github.event.changes.base.ref != null) && needs.changes.outputs.lightweight_only != 'true' }}",
    "security workflow",
)
require_equal(
    security,
    ("jobs", "secret-compliance", "if"),
    "${{ github.event_name != 'pull_request' || github.event.action != 'edited' || github.event.changes.base.ref != null }}",
    "security workflow",
)
require_equal(
    security,
    ("jobs", "changes", "name"),
    "Detect Security-Relevant Changes",
    "security workflow",
)
require_equal(
    security,
    ("jobs", "security-gate", "needs"),
    ["changes", "trivy-scan", "secret-compliance"],
    "security workflow",
)
security_step = find_step(
    security, "security-gate", "Enforce security success", "security workflow"
)
require_equal(
    security_step,
    ("env", "LIGHTWEIGHT_ONLY"),
    "${{ needs.changes.outputs.lightweight_only }}",
    "security workflow",
)

security_scan_steps = value_at(
    security, ("jobs", "trivy-scan", "steps"), "security workflow"
)
for cache_id, lockfile in (
    ("cache-openapi", "config/openapi/package-lock.json"),
    ("cache-web-client", "web-client/package-lock.json"),
):
    cache_steps = [
        step
        for step in security_scan_steps
        if isinstance(step, dict) and step.get("id") == cache_id
    ]
    if len(cache_steps) != 1:
        raise SystemExit(
            f"security workflow: expected one {cache_id} cache step, found {len(cache_steps)}"
        )
    cache_with = cache_steps[0].get("with")
    if not isinstance(cache_with, dict):
        raise SystemExit(f"security workflow: {cache_id} cache step lacks with mapping")
    expected_key = (
        f"{cache_id.removeprefix('cache-')}-node-modules-${{{{ runner.os }}}}-"
        f"${{{{ hashFiles('.node-version') }}}}-"
        f"${{{{ hashFiles('{lockfile}') }}}}"
    )
    expected_restore_key = (
        f"{cache_id.removeprefix('cache-')}-node-modules-${{{{ runner.os }}}}-"
        "${{ hashFiles('.node-version') }}-"
    )
    if cache_with.get("key") != expected_key:
        raise SystemExit(
            f"security workflow: {cache_id} key must include Node and lockfile hashes"
        )
    if cache_with.get("restore-keys") != expected_restore_key:
        raise SystemExit(
            f"security workflow: {cache_id} restore key must be scoped to Node version"
        )

for path_item in (
    "**/*.md",
    "mkdocs.yml",
    "design/**",
    "dev-tools/docs/**",
    "dev-tools/validation/**/*.py",
):
    require_list_item(
        preview,
        ("on", "pull_request", "paths-ignore"),
        path_item,
        "preview workflow",
    )

# ZAP is credential-free PR validation; stacked bases retain the same relevant
# paths and default substantive PR events, while trusted push scope stays fixed.
require_equal(
    zap,
    ("on",),
    {
        "push": {
            "branches": ["main", "develop"],
            "paths": [".github/workflows/zap-baseline.yml", "web-client/**"],
        },
        "pull_request": {"paths": [".github/workflows/zap-baseline.yml", "web-client/**"]},
        "workflow_dispatch": "",
    },
    "ZAP workflow",
)

for event in ("push", "pull_request"):
    for path_item in (".github/workflows/zap-baseline.yml", "web-client/**"):
        require_list_item(
            zap,
            ("on", event, "paths"),
            path_item,
            "ZAP workflow",
        )
PY


# Full CI publisher: only the newest run for the PR's live head and base
# branch writes; anything it cannot verify leaves the status unchanged.
node - "$CI_WORKFLOW" <<'JS_FULL_CI'
const assert = require("node:assert/strict");
const {execFileSync} = require("node:child_process");
const workflow = JSON.parse(execFileSync("python3", ["-c",
  "import json,sys,yaml; print(json.dumps(yaml.safe_load(open(sys.argv[1]))))",
  process.argv[2]], {encoding: "utf8"}));
const step = workflow.jobs["validation-gate"].steps.find(s => s.name === "Publish full-checks status");
const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;
const publish = new AsyncFunction("github", "context", "core", "process", step.with.script);
const head = "a".repeat(40);
const baseSHA = "b".repeat(40), mergeSHA = "d".repeat(40);
const url = "https://github.com/example/FireMUD/actions/runs/";
async function run({runId = 200, attempt = "1", live = {}, statuses = [], pages = [statuses], pullError = false, statusError = false,
    reads = [], quick = "false", base = "claude/parent", liveSequence = [], jobStatus = "success", enforceOutcome = "success", cancelledPrerequisite = "false", failedPrerequisite = "false"} = {}) {
  const written = [];
  let pullReads = 0;
  const github = {rest: {
    pulls: {async get() {
      if (pullError) throw new Error("refused");
      return {data: {state: "open", head: {sha: head, repo: {full_name: "example/FireMUD"}}, base: {ref: base, sha: baseSHA}, merge_commit_sha: mergeSHA, ...live, ...liveSequence[pullReads++]}};
    }},
    repos: {
      async listCommitStatusesForRef({page, per_page}) {
        reads.push(page);
        assert.equal(per_page, 100);
        if (statusError) throw new Error("refused");
        return {data: page <= pages.length ? pages[page - 1] : []};
      },
      async createCommitStatus(options) { written.push(options); },
    },
  }};
  const context = {repo: {owner: "example", repo: "FireMUD"}, serverUrl: "https://github.com", runId, sha: "d".repeat(40),
    payload: {repository: {full_name: "example/FireMUD"},
      pull_request: {number: 42, head: {sha: head}, base: {ref: base, sha: baseSHA}}}};
  const env = {QUICK_CHECKS: quick, ENFORCE_OUTCOME: enforceOutcome, GITHUB_RUN_ATTEMPT: attempt, JOB_STATUS: jobStatus,
    CANCELLED_PREREQUISITE: cancelledPrerequisite, FAILED_PREREQUISITE: failedPrerequisite};
  await publish(github, context, {notice() {}}, {env});
  return written;
}
const status = (run, attempt) => ({context: "Full CI", target_url: `${url}${run}${attempt ? `/attempts/${attempt}` : ""}`});
const other = count => Array.from({length: count}, (_, i) => ({context: `check ${i}`, target_url: `${url}999`}));
(async () => {
  // A valid new result writes, naming its run and attempt.
  let written = await run();
  assert.equal(written.length, 1);
  assert.equal(written[0].state, "success");
  assert.equal(written[0].sha, head);
  assert.equal(written[0].target_url, `${url}200/attempts/1`);
  assert.equal((await run({statuses: [status(150)]})).length, 1, "a newer run replaces an older result");
  assert.equal((await run({attempt: "2", statuses: [status(200, 1)]})).length, 1, "a later attempt replaces its own earlier one");
  // An old run or attempt finishing after a newer one leaves the newer result.
  assert.equal((await run({statuses: [status(250, 1)]})).length, 0);
  assert.equal((await run({attempt: "1", statuses: [status(200, 2)]})).length, 0);
  // A later quick-only status is incomplete proof, not a later full verdict.
  // Full proof can supersede it only for the exact current comparison, with
  // complete retained history and no hidden later full or ambiguous result.
  const quickOnly = (runId = 250, runAttempt = 1, changes = {}) => ({
    ...status(runId, runAttempt), state: "pending", creator: {login: "github-actions[bot]"},
    description: `Quick checks only on merge ${mergeSHA} (#42 into claude/parent)`, ...changes,
  });
  written = await run({statuses: [quickOnly()]});
  assert.equal(written.length, 1, "a delayed exact full proof replaces newer quick-only pending");
  assert.equal(written[0].state, "success");
  assert.equal((await run({runId: 200, attempt: "1", statuses: [quickOnly(200, 2)]})).length, 1);
  assert.equal((await run({statuses: [quickOnly(), quickOnly(240), status(150)]})).length, 1);
  assert.equal((await run({pages: [[quickOnly(), ...other(99)], [quickOnly(240)]]})).length, 1);
  for (const changes of [
    {state: "success"}, {state: "failure"}, {state: "error"}, {description: "Pending full checks"},
    {description: `Quick checks only on merge ${"e".repeat(40)} (#42 into claude/parent)`},
    {description: `Quick checks only on merge ${mergeSHA} (#43 into claude/parent)`},
    {description: `Quick checks only on merge ${mergeSHA} (#42 into another-parent)`},
    {creator: {login: "contributor"}}, {creator: undefined},
    {target_url: `${url}250`}, {target_url: "https://example.invalid/actions/runs/250/attempts/1"},
  ]) {
    assert.equal((await run({statuses: [quickOnly(250, 1, changes)]})).length, 0, JSON.stringify(changes));
  }
  for (const config of [
    {quick: "true"}, {quick: ""}, {enforceOutcome: "failure"}, {jobStatus: "cancelled"},
    {live: {base: {ref: "claude/parent", sha: "e".repeat(40)}}},
    {live: {merge_commit_sha: "e".repeat(40)}}, {live: {merge_commit_sha: null}},
    {liveSequence: [{}, {base: {ref: "claude/parent", sha: "e".repeat(40)}}]},
  ]) assert.equal((await run({statuses: [quickOnly()], ...config})).length, 0, JSON.stringify(config));
  for (const hidden of [
    {...status(230, 1), state: "failure"},
    {...status(230, 1), state: "success"},
    {...status(230, 1), state: "pending", description: "unknown pending"},
    {context: "Full CI", target_url: "unknown"},
  ]) assert.equal((await run({statuses: [quickOnly(), hidden]})).length, 0, "later outcome hidden by quick must remain authoritative");
  assert.equal((await run({pages: [[quickOnly(), ...other(99)], [status(230, 1)]]})).length, 0);
  assert.equal((await run({pages: [[quickOnly(), ...other(99)], {}]})).length, 0);
  assert.equal((await run({pages: [[quickOnly(), ...other(99)], ...Array.from({length: 9}, () => other(100))]})).length, 0);
  // A stale base branch, a moved head or a closed PR writes nothing.
  assert.equal((await run({live: {base: {ref: "develop"}}})).length, 0);
  assert.equal((await run({live: {head: {sha: "b".repeat(40), repo: {full_name: "example/FireMUD"}}}})).length, 0);
  assert.equal((await run({live: {state: "closed"}})).length, 0);
  // Unknown metadata writes nothing.
  assert.equal((await run({pullError: true})).length, 0);
  assert.equal((await run({attempt: ""})).length, 0);
  assert.equal((await run({statuses: [{context: "Full CI", target_url: "https://example.invalid/x"}]})).length, 0);
  // Statuses are read page by page, stopping at the first Full CI status.
  let reads = [];
  assert.equal((await run({pages: [[status(150), ...other(99)], [status(250)]], reads})).length, 1);
  assert.deepEqual(reads, [1]);
  reads = [];
  assert.equal((await run({pages: [other(100), [status(250, 1)]], reads})).length, 0, "a newer run on page 2 is kept");
  assert.deepEqual(reads, [1, 2]);
  assert.equal((await run({pages: [other(100), [status(200, 2)]]})).length, 0, "a later attempt on page 2 is kept");
  assert.equal((await run({pages: [other(100), [...other(5), status(150)]]})).length, 1, "an older run on page 2 is replaced");
  assert.equal((await run({pages: [other(100), other(30)]})).length, 1, "a short last page proves there is none");
  assert.equal((await run({pages: [other(100)]})).length, 1, "an empty page after a full one proves there is none");
  // An error, a malformed page or reaching the page limit writes nothing.
  assert.equal((await run({statusError: true})).length, 0);
  assert.equal((await run({pages: [{}]})).length, 0);
  assert.equal((await run({pages: [other(100), null]})).length, 0);
  assert.equal((await run({pages: [other(101)]})).length, 0);
  reads = [];
  assert.equal((await run({pages: Array.from({length: 12}, () => other(100)), reads})).length, 0);
  assert.equal(reads.length, 10, "stops at the page limit");
  // A cancelled run says so, and never over a later run's result.
  written = await run({jobStatus: "cancelled", quick: "true"});
  assert.equal(written[0].state, "error");
  assert.ok(written[0].description.startsWith("Full checks were cancelled, rerun them: merge "), written[0].description);
  assert.equal((await run({jobStatus: "cancelled", statuses: [status(250, 1)]})).length, 0);
  // A cancelled run leaves a finished result for the same merge in place; a real failure replaces it.
  const merged = `merge ${"d".repeat(40)} (#42 into claude/parent)`;
  const earlier = (state, text) => ({...status(150), state, description: `Full checks passed on ${text}`});
  assert.equal((await run({jobStatus: "cancelled", statuses: [earlier("success", merged)]})).length, 0);
  assert.equal((await run({jobStatus: "cancelled", statuses: [earlier("failure", merged)]})).length, 0);
  written = await run({jobStatus: "cancelled", statuses: [earlier("pending", merged)]});
  assert.equal(written[0].state, "error", "a pending result is not finished");
  written = await run({jobStatus: "cancelled", statuses: [earlier("success", `merge ${"e".repeat(40)} (#42 into claude/parent)`)]});
  assert.equal(written[0].state, "error", "another merge's result is replaced");
  // The always-running gate can fail enforcement after a prerequisite was cancelled.
  // That is incomplete proof, not a full-check failure replacing earlier proof.
  assert.equal((await run({jobStatus: "failure", enforceOutcome: "failure", cancelledPrerequisite: "true",
    statuses: [earlier("success", merged)]})).length, 0);
  assert.equal((await run({jobStatus: "failure", enforceOutcome: "failure", cancelledPrerequisite: "true",
    statuses: [earlier("failure", merged)]})).length, 0);
  written = await run({jobStatus: "failure", enforceOutcome: "failure", cancelledPrerequisite: "true",
    statuses: [earlier("pending", merged)]});
  assert.equal(written[0].state, "error", "a cancelled prerequisite leaves incomplete proof");
  written = await run({jobStatus: "failure", enforceOutcome: "failure", cancelledPrerequisite: "true"});
  assert.equal(written[0].state, "error", "a cancelled prerequisite without earlier proof reports error");
  assert.equal((await run({jobStatus: "failure", enforceOutcome: "cancelled",
    statuses: [earlier("success", merged)]})).length, 0);
  written = await run({jobStatus: "failure", enforceOutcome: "failure", cancelledPrerequisite: "true", failedPrerequisite: "true",
    statuses: [earlier("success", merged)]});
  assert.equal(written[0].state, "failure", "a failed prerequisite is real failure despite a cancelled sibling");
  const failed = await (async () => {
    const github = {rest: {pulls: {async get() { return {data: {state: "open", head: {sha: head, repo: {full_name: "example/FireMUD"}}, base: {ref: "claude/parent"}}}; }},
      repos: {async listCommitStatusesForRef() { return {data: [earlier("success", merged)]}; }, async createCommitStatus(o) { failed.push(o); }}}};
    const failed = [];
    const context = {repo: {owner: "example", repo: "FireMUD"}, serverUrl: "https://github.com", runId: 200, sha: "d".repeat(40),
      payload: {repository: {full_name: "example/FireMUD"}, pull_request: {number: 42, head: {sha: head}, base: {ref: "claude/parent"}}}};
    await publish(github, context, {notice() {}}, {env: {QUICK_CHECKS: "false", ENFORCE_OUTCOME: "failure", GITHUB_RUN_ATTEMPT: "1", JOB_STATUS: "failure", CANCELLED_PREREQUISITE: "false", FAILED_PREREQUISITE: "true"}});
    return failed;
  })();
  assert.equal(failed.length, 1);
  assert.equal(failed[0].state, "failure", "a real failure after an earlier success still shows");
  // The description names the test merge, the PR and its base, within GitHub's 140 characters.
  written = await run();
  assert.equal(written[0].description, `Full checks passed on merge ${"d".repeat(40)} (#42 into claude/parent)`);
  written = await run({base: `claude/${"x".repeat(200)}`});
  assert.ok(written[0].description.length <= 140 && written[0].description.endsWith(")"), written[0].description);
})().catch(error => { console.error(error); process.exit(1); });
JS_FULL_CI
echo "CI lightweight scope contract passed"
