#!/usr/bin/env bash
# shellcheck disable=SC2016 # Literal GitHub and shell expressions are contract fixtures.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
WORKFLOW="$ROOT_DIR/.github/workflows/publish-pr-runtime-images.yml"
RUNTIME_WORKFLOW="$ROOT_DIR/.github/workflows/runtime-images.yml"
RUNTIME_REGISTRY="$ROOT_DIR/dev-tools/hosted/shared/protected-runtime-image-registry.sh"

# The contract intentionally uses Python assertions; never report success when disabled.
python3 -c 'import sys; sys.exit(0 if __debug__ else "Runtime image publication contract requires Python assertions; unset PYTHONOPTIMIZE.")'

# Evaluate the workflow's actual string/boolean concurrency expression against fixed event fixtures.
# This bounded expression uses only property reads, equality, boolean operators and format.
python3 - "$RUNTIME_WORKFLOW" "$WORKFLOW" <<'PY_CONCURRENCY'
import copy
import json
import os
import re
import subprocess
import sys
import tempfile
from pathlib import Path

import yaml

workflow_path = Path(sys.argv[1])
source = workflow_path.read_text()
workflow = yaml.load(source, Loader=yaml.BaseLoader)
jobs = workflow["jobs"]
concurrency = workflow["concurrency"]
group = concurrency["group"]
assert group.startswith("runtime-images-")
assert concurrency["cancel-in-progress"] == "false"
assert concurrency["queue"] == "max"
promotion = jobs["publish-runtime-images"]
assert promotion["concurrency"] == {
    "group": "runtime-image-promotion-protected-branches",
    "cancel-in-progress": "false",
    "queue": "max",
}
promotion_script, = (step["run"] for step in promotion["steps"]
                     if step["name"] == "Promote smoke-tested service digests")
assert re.search(r'if \[\[ "\$fixed" != true \]\]; then\n\s+assert_current_branch_head\n\s+fi\n\s+docker buildx imagetools create', promotion_script)
assert re.search(r'if \[\[ "\$existing_digest" != "\$source_digest" \]\]; then\n\s+assert_current_branch_head\n\s+docker buildx imagetools create', promotion_script)

# Exercise each complete parsed job guard rather than matching one branch clause.
class Context:
    def __init__(self, value=None):
        self.value = value
    def __getattr__(self, key):
        value = self.value.get(key) if isinstance(self.value, dict) else None
        return Context(value)
    def __bool__(self):
        return bool(self.value)
    def __eq__(self, other):
        other = other.value if isinstance(other, Context) else other
        left = self.value
        if isinstance(left, str) and isinstance(other, str):
            return left.casefold() == other.casefold()
        if type(left) is type(other):
            return left == other
        def number(value):
            if value is None or value == "": return 0
            if isinstance(value, bool): return int(value)
            try: return float(value)
            except (ValueError, TypeError): return float("nan")
        return number(left) == number(other)
    def __str__(self):
        return "" if self.value is None else str(self.value).lower() if isinstance(self.value, bool) else str(self.value)
    def __format__(self, spec):
        return format(str(self), spec)

class ActionsString(str):
    def __eq__(self, other):
        if isinstance(other, str):
            return self.casefold() == other.casefold()
        return NotImplemented
    def __ne__(self, other):
        equal = self.__eq__(other)
        return NotImplemented if equal is NotImplemented else not equal

def admitted_branch_job(condition, event, branch, *, missing='["account-service"]', pinned="complete",
                        results=None, dependencies=(), cancelled=False):
    assert condition.startswith("${{") and condition.endswith("}}"), condition
    expression = condition[3:-2].strip()
    parts = re.split(r"('(?:''|[^'])*')", expression)
    has_status_check = any(re.search(r"\b(?:success|failure|cancelled|always)\(\)", part)
                           for part in parts[::2])
    successful_dependencies = not cancelled and all(
        Context((results or {}).get(dependency, "success")) == "success" for dependency in dependencies
    )
    for index, part in enumerate(parts):
        if index % 2:
            literal = part[1:-1].replace("''", "'")
            parts[index] = f"ActionsString({literal!r})"
            continue
        part = part.replace("&&", " and ").replace("||", " or ")
        part = re.sub(r"\bsuccess\(\)", str(successful_dependencies), part)
        part = part.replace("always()", "True")
        part = part.replace("!cancelled()", "False" if cancelled else "True")
        part = part.replace("github.event_name", "event")
        part = part.replace("needs.image-meta.outputs.head_branch", "branch")
        part = part.replace("needs.select-protected-runtime-digests.outputs.missing_services", "missing")
        part = part.replace("needs.pin-protected-runtime-digests.outputs.runtime_digests", "pinned")
        parts[index] = re.sub(r"needs\.([a-z0-9-]+)\.result",
                              lambda match: f"results.get({match[1]!r}, default_success)", part)
    values = {
        "event": Context(event), "branch": Context(branch),
        "missing": Context(missing), "pinned": Context(pinned),
        "results": {name: Context(value) for name, value in (results or {}).items()},
        "default_success": Context("success"),
        "ActionsString": ActionsString,
    }
    return (has_status_check or successful_dependencies) and bool(eval("".join(parts), {"__builtins__": {}}, values))

assert admitted_branch_job("${{ 'github.event_name' == 'github.event_name' }}", "push", "develop")
assert not admitted_branch_job("${{ 'github.event_name' == 'event' }}", "push", "develop")
assert not admitted_branch_job("${{ 'always()' == 'always()' }}", "push", "develop", cancelled=True)
assert admitted_branch_job("${{ 'success()' == 'success()' }}", "push", "develop")
assert not admitted_branch_job("${{ 'success()' == 'True' }}", "push", "develop")
assert not admitted_branch_job("${{ 'main' != 'MAIN' }}", "push", "develop"), (
    "Actions must compare quoted string literals case-insensitively"
)

for result, cancelled, expected in [
    ("success", False, True), ("failure", False, False), ("skipped", False, False), ("success", True, False),
]:
    context = {"dependencies": ["image-meta", "build-base-image"],
               "results": {"build-base-image": result}, "cancelled": cancelled}
    for prefix in ("", "success() && "):
        condition = "${{ " + prefix + "needs.image-meta.result == 'success' }}"
        assert admitted_branch_job(condition, "workflow_run", "develop", **context) == expected

for job in ("build-base-image", "build-runtime-images", "build-backup-verifier", "publish-backup-verifier",
            "select-protected-runtime-digests",
            "build-hosted-identity-controller", "publish-hosted-identity-controller", "publish-runtime-images"):
    guard = jobs[job]["if"]
    assert not admitted_branch_job(guard, "workflow_run", "", dependencies=jobs[job].get("needs", [])), (job, guard)
    for branch in ("develop", "main", "Develop"):
        assert admitted_branch_job(guard, "workflow_run", branch, dependencies=jobs[job].get("needs", [])), (job, guard, branch)

for job, definition in jobs.items():
    condition = definition.get("if", "")
    if condition and not re.search(r"\b(?:success|failure|cancelled|always)\(\)", condition):
        dependencies = definition.get("needs", [])
        dependencies = [dependencies] if isinstance(dependencies, str) else dependencies
        for dependency in dependencies:
            assert not admitted_branch_job(condition, "workflow_run", "develop",
                                           dependencies=dependencies, results={dependency: "failure"}), job
            assert not admitted_branch_job(condition, "workflow_run", "develop",
                                           dependencies=dependencies, results={dependency: "skipped"}), job

for branch in ("develop", "main"):
    build = jobs["build-runtime-images"]["if"]
    pin = jobs["pin-protected-runtime-digests"]["if"]
    assert not admitted_branch_job(build, "workflow_run", branch, missing="[]")
    assert admitted_branch_job(pin, "workflow_run", branch)
    assert admitted_branch_job(pin, "workflow_run", branch, missing="[]",
                               results={"build-runtime-images": "skipped"})
    assert not admitted_branch_job(pin, "workflow_run", branch,
                                   results={"build-runtime-images": "skipped"})
    assert not admitted_branch_job(pin, "workflow_run", branch, missing="[]",
                                   results={"select-protected-runtime-digests": "failure"})
    for job in ("smoke-full", "publish-runtime-images"):
        guard = jobs[job]["if"]
        assert admitted_branch_job(guard, "workflow_run", branch)
        assert not admitted_branch_job(guard, "workflow_run", branch, pinned="")
        assert not admitted_branch_job(guard, "workflow_run", branch,
                                       results={"pin-protected-runtime-digests": "failure"})
        assert not admitted_branch_job(guard, "workflow_run", branch, cancelled=True)
    promotion = jobs["publish-runtime-images"]
    for event in ("pull_request", "repository_dispatch"):
        assert not admitted_branch_job(promotion["if"], event, branch,
                                       dependencies=promotion["needs"])
    for event in ("workflow_run", "workflow_dispatch"):
        assert admitted_branch_job(promotion["if"], event, branch,
                                   dependencies=promotion["needs"])
        for dependency in promotion["needs"]:
            assert not admitted_branch_job(promotion["if"], event, branch,
                                           dependencies=promotion["needs"], results={dependency: "failure"})
        assert not admitted_branch_job(promotion["if"], event, branch,
                                       dependencies=promotion["needs"], results={"smoke-full": "skipped"})

assert jobs["build-runtime-images"]["strategy"]["matrix"]["service"] == (
    "${{ fromJSON(needs.select-protected-runtime-digests.outputs.missing_services) }}"
)
fixed_digest_output = "${{ needs.select-protected-runtime-digests.outputs.fixed_digests }}"
pin_step = next(step for step in jobs["pin-protected-runtime-digests"]["steps"] if step.get("id") == "pin")
assert pin_step["env"]["FIXED_RUNTIME_DIGESTS"] == fixed_digest_output
assert jobs["publish-runtime-images"]["env"]["FIXED_RUNTIME_DIGESTS"] == fixed_digest_output
pinned_digest_output = "${{ needs.pin-protected-runtime-digests.outputs.runtime_digests }}"
assert jobs["smoke-full"]["with"]["runtime_digests"] == pinned_digest_output
assert jobs["publish-runtime-images"]["env"]["RUNTIME_DIGESTS"] == pinned_digest_output
assert "CANDIDATE_TAG" not in jobs["publish-runtime-images"]["env"]
for job_id, definition in jobs.items():
    needs = definition.get("needs", [])
    needs = [needs] if isinstance(needs, str) else needs
    for expression in re.findall(r"needs\.([A-Za-z0-9_-]+)\.", json.dumps(definition)):
        assert expression in needs, (job_id, expression, needs)
for job in ("select-protected-runtime-digests", "pin-protected-runtime-digests", "publish-runtime-images"):
    steps = jobs[job]["steps"]
    checkout = next(index for index, step in enumerate(steps) if step.get("uses", "").startswith("actions/checkout@"))
    assert steps[checkout]["with"]["ref"] == "${{ github.workflow_sha }}"
    assert steps[checkout + 1]["run"] == 'test "$(git rev-parse HEAD)" = "$GITHUB_WORKFLOW_SHA"'

# The shell must override both an exported stale ref and a potential .env value.
root = workflow_path.parents[2]
override = (root / "docker/docker-compose.smoke-images.override.yml").read_text()
ref_variables = set(re.findall(r"\$\{(SMOKE_IMAGE_REF_[A-Z_]+):-", override))
assert len(ref_variables) == 11
wrapper = (root / "dev-tools/verify-smoke-images.sh").read_text()
local_guard = re.search(r'(?ms)^if \[\[ "\$\{SMOKE_IMAGE_LOCAL_ONLY:-false\}" == "true" \]\]; then\n.*?^fi(?=\n\nSMOKE_MINIO_LOCAL_ONLY=)', wrapper).group()
expected = {variable: "" for variable in ref_variables}
for inherited in ({}, {variable: "ghcr.io/example/stale@sha256:" + "a" * 64 for variable in ref_variables}):
    result = subprocess.run(
        ["bash", "-euc", local_guard + "\nexec env"],
        env={**os.environ, **inherited, "SMOKE_IMAGE_LOCAL_ONLY": "true"},
        check=True, capture_output=True, text=True,
    )
    exported = dict(line.split("=", 1) for line in result.stdout.splitlines() if "=" in line)
    assert {variable: exported.get(variable) for variable in ref_variables} == expected
    assert exported["SMOKE_IMAGE_PULL_POLICY"] == "never"

# Run the actual branch metadata step with current, obsolete and unverifiable branch heads.
meta = re.search(r"^      - name: Derive image tags\n.*?^        run: \|\n((?:^          [^\n]*\n|^\n)+)",
                 source, re.MULTILINE | re.DOTALL).group(1)
meta = re.sub(r"(?m)^          ", "", meta)
branch_head = "a" * 40
with tempfile.TemporaryDirectory() as temporary:
    output = Path(temporary) / "output"
    stub = Path(temporary) / "gh"
    stub.write_text('#!/usr/bin/env bash\n'
                    '[[ "$*" == "api repos/owner/repo/git/ref/heads/develop --jq .object.sha" ]] || exit 2\n'
                    'printf "%s\\n" "$FIXTURE_LIVE_HEAD"\n')
    stub.chmod(0o755)
    for event in ("workflow_run", "workflow_dispatch"):
        event_sha = "c" * 40 if event == "workflow_run" else branch_head
        script = meta
        for expression, value in {
            "github.event_name": event, "github.event.workflow_run.event": "push",
            "github.event.workflow_run.conclusion": "success", "github.event.workflow_run.head_sha": branch_head,
        }.items():
            script = script.replace("${{ " + expression + " }}", value)
        for live_head, admitted, status in [(branch_head, True, 0), ("b" * 40, False, 0), ("unknown", False, 1)]:
            output.write_text("")
            environment = {
                **os.environ, "PATH": temporary + ":" + os.environ["PATH"],
                "GITHUB_REPOSITORY": "owner/repo", "GITHUB_SHA": event_sha,
                "GITHUB_REF_NAME": "develop", "GITHUB_RUN_ID": "1", "GITHUB_RUN_ATTEMPT": "1",
                "GITHUB_OUTPUT": str(output), "FIXTURE_LIVE_HEAD": live_head,
                "EVENT_HEAD_BRANCH": "develop", "EVENT_HEAD_SHA": "",
            }
            result = subprocess.run(["bash", "-c", script], env=environment, capture_output=True, text=True)
            assert result.returncode == status, result.stderr
            if admitted:
                assert f"head_sha={branch_head}\n" in output.read_text()
                assert "head_branch=develop\n" in output.read_text()
            else:
                assert not output.read_text(), output.read_text()
        output.write_text("")
        mixed_case = {**environment, "EVENT_HEAD_BRANCH": "Develop", "GITHUB_REF_NAME": "Develop",
                      "FIXTURE_LIVE_HEAD": branch_head}
        refused = subprocess.run(["bash", "-c", script], env=mixed_case, capture_output=True, text=True)
        assert refused.returncode != 0
        assert "Runtime branch publication is restricted to main or develop." in refused.stderr
        assert not output.read_text()
assert "github.event_name == 'workflow_dispatch' && steps.meta.outputs.head_sha != ''" in source

base = {
    "event_name": "pull_request", "workflow": "Build Runtime Images",
    "repository": "owner/repo", "run_id": 100, "sha": "merge1", "ref": "refs/pull/7/merge",
    "event": {"action": "synchronize", "pull_request": {
        "number": 7, "base": {"sha": "base1"},
        "head": {"sha": "head1", "repo": {"full_name": "owner/repo"}}}},
}

def evaluate(event, expression_source=group):
    def expression(match):
        parts = re.split(r"('(?:''|[^'])*')", match.group(1))
        for index, part in enumerate(parts):
            if index % 2:
                literal = part[1:-1].replace("''", "'")
                parts[index] = f"ActionsString({literal!r})"
                continue
            part = part.replace("&&", " and ").replace("||", " or ")
            parts[index] = re.sub(r"\bnull\b", "None", part)
        code = "".join(parts)
        # Only the checked-in expression is code; event values remain data.
        return str(eval(code, {"__builtins__": {}}, {
            "github": Context(event), "format": lambda template, *args: template.format(*args),
            "ActionsString": ActionsString}))
    return re.sub(r"\$\{\{(.*?)\}\}", expression, expression_source)

casefolded_comparison = "${{ github.event_name == 'WORKFLOW_RUN' && 'LEFT' == 'left' && format('Keep-CASE/{0}:null', github.event_name) || 'No' }}"
assert evaluate({"event_name": "workflow_run"}, casefolded_comparison) == "Keep-CASE/workflow_run:null", (
    "Actions string comparisons must ignore case while preserving formatted text"
)
quoted_null = "${{ format('null:{0}', 'null') }}"
assert evaluate({}, quoted_null) == "null:null", "quoted null text must not be rewritten as expression null"
quoted_escape = "${{ format('prefix-{0}', 'left it''s') }}"
assert evaluate({}, quoted_escape) == "prefix-left it's", (
    "Actions doubled-quote escapes must remain inside their string literal"
)

run_name = yaml.load(source, Loader=yaml.BaseLoader)["run-name"]
callback_event = dict(base, event_name="workflow_run", event={"workflow_run": {
    "event": "push", "conclusion": "success", "head_branch": "develop", "head_sha": branch_head,
}})
assert evaluate(callback_event, run_name) == f"Build Runtime Images trusted-branch branch-develop sha-{branch_head}"
callback_event["event"]["workflow_run"]["event"] = "pull_request"
assert evaluate(callback_event, run_name) == f"Build Runtime Images base-refresh-only branch-develop sha-{branch_head} ci-success"

def check(event, suffix):
    expected = "runtime-images-Build Runtime Images-" + suffix
    assert evaluate(event) == expected, (evaluate(event), expected)

check(base, "pr-7-base-base1-head-head1-merge-merge1-required")
new = copy.deepcopy(base)
new["event"]["pull_request"]["head"]["sha"] = "head2"
new["event"]["pull_request"]["base"]["sha"] = "base2"
new["sha"] = "merge2"
check(new, "pr-7-base-base2-head-head2-merge-merge2-required")
new["event"]["pull_request"]["number"] = 8
check(new, "pr-8-base-base2-head-head2-merge-merge2-required")
for action in ["opened", "reopened", "ready_for_review", "synchronize"]:
    event = copy.deepcopy(base)
    event["event"]["action"] = action
    check(event, "pr-7-base-base1-head-head1-merge-merge1-required")
metadata = copy.deepcopy(base)
metadata["event"]["action"] = "edited"
check(metadata, "pr-7-base-base1-head-head1-merge-merge1-metadata")
metadata["event"]["changes"] = {"base": {"ref": {"from": "old-base"}}}
check(metadata, "pr-7-base-base1-head-head1-merge-merge1-required")
for repository in ["fork/repo", None]:
    fork = copy.deepcopy(base)
    fork["event"]["pull_request"]["head"]["repo"] = {"full_name": repository}
    check(fork, "pr-7-base-base1-head-head1-merge-merge1-required")
    fork["event"]["pull_request"]["head"]["sha"] = "head2"
    check(fork, "pr-7-base-base1-head-head2-merge-merge1-required")
dispatch = {**base, "event_name": "repository_dispatch", "event": {
    "action": "pr-runtime-base-refresh", "client_payload": {
        "pr_number": 7, "base_sha": "base1", "head_sha": "head1", "merge_sha": "merge1"}}}
check(dispatch, "pr-7-base-base1-head-head1-merge-merge1-required")
def push_callback(branch, conclusion, run_id, attempt, head_sha="older"):
    return {**base, "event_name": "workflow_run", "event": {"workflow_run": {
        "event": "push", "head_branch": branch, "head_sha": head_sha, "conclusion": conclusion,
        "id": run_id, "run_attempt": attempt}}}

for branch in ("main", "develop"):
    event = push_callback(branch, "success", 91, 2)
    check(event, "protected-sha-older-required")
    check(push_callback(branch, "success", 97, 1, "newer"),
          "protected-sha-newer-required")
    check({**base, "event_name": "workflow_dispatch", "ref": f"refs/heads/{branch}", "sha": "older"},
          "protected-sha-older-required")
    for conclusion, run_id, attempt in (("failure", 92, 1), ("cancelled", 93, 2),
                                       ("timed_out", 94, 3), (None, 95, 1)):
        event = push_callback(branch, conclusion, run_id, attempt)
        check(event, f"ci-push-run-{run_id}-attempt-{attempt}-required")

nonprotected = push_callback("feature/x", "success", 96, 2)
check(nonprotected, "ci-push-run-96-attempt-2-required")
assert evaluate(push_callback("Develop", "success", 98, 1)).lower() == \
       evaluate(push_callback("develop", "success", 97, 1)).lower()
assert evaluate(push_callback("develop", "success", 91, 2)).lower() == \
       evaluate(push_callback("main", "success", 91, 2)).lower()

for value in [0, False, "", None]:
    invalid = copy.deepcopy(dispatch)
    invalid["event"]["client_payload"]["pr_number"] = value
    check(invalid, "repository-dispatch-run-100-required")
assert Context(1) != ""
assert Context(0) == ""
assert Context(False) == ""
for missing in ["pr_number", "base_sha", "head_sha", "merge_sha"]:
    invalid = copy.deepcopy(dispatch)
    del invalid["event"]["client_payload"][missing]
    check(invalid, "repository-dispatch-run-100-required")
dispatch["event"]["client_payload"]["head_sha"] = "head2"
check(dispatch, "pr-7-base-base1-head-head2-merge-merge1-required")
callback = {**base, "event_name": "workflow_run", "event": {
    "workflow_run": {"event": "pull_request", "id": 90, "run_attempt": 2}}}
check(callback, "ci-pr-run-90-attempt-2-required")
check({**base, "event_name": "push", "event": {}, "ref": "refs/heads/develop"},
      "refs/heads/develop-required")
publisher = yaml.load(Path(sys.argv[2]).read_text(), Loader=yaml.BaseLoader)
publisher_name = publisher["run-name"]
for trigger in ("pull_request", "repository_dispatch"):
    assert evaluate({"event_name": "workflow_run", "event": {"workflow_run": {
        "event": trigger, "display_title": "Exact producer title", "id": 4242, "run_attempt": 2,
    }}}, publisher_name) == "Publish PR Runtime Images Exact producer title source-run-4242 attempt-2"
for payload, expected in (
    ({"source_run_id": "4242", "source_run_attempt": "2"}, "source-run-4242 attempt-2"),
    ({"source_run_id": "4242"}, "source-run-4242"),
):
    assert evaluate({"event_name": "repository_dispatch", "event": {"client_payload": payload}},
                    publisher_name) == f"Publish PR Runtime Images {expected}"
print("Runtime concurrency, publisher handoff titles and branch isolation passed")
PY_CONCURRENCY

require_contains() {
  local expected="$1"
  grep -Fq -- "$expected" "$WORKFLOW" || {
    echo "publisher workflow must contain: $expected" >&2
    exit 1
  }
}

require_contains "run-name: Publish PR Runtime Images \${{ github.event_name == 'workflow_run' && format('{0} source-run-{1} attempt-{2}',"
require_contains "format('source-run-{0} attempt-{1}', github.event.client_payload.source_run_id, github.event.client_payload.source_run_attempt)"
require_contains 'pr-merge-'
require_contains 'pr-runtime-provenance.json'
require_contains 'source run title does not contain exact PR/base/head/merge/mode metadata'
require_contains 'source workflow API path is not the trusted runtime-images workflow'
require_contains 'source workflow API event differs from the event'
require_contains 'typed refresh source run is not on the repository default branch'
require_contains 'current pull request merge SHA differs from source metadata'
require_contains 'current base branch ref SHA differs from source metadata'
require_contains 'merge commit parents do not exactly match declared base and head SHAs'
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
require_contains 'group: publish-pr-merge-images-${{ needs.source.outputs.title }}'
require_contains 'cancel-in-progress: false'
if grep -Fq -- 'pr-runtime-images-${{ github.event.workflow_run.head_sha }}' "$WORKFLOW"; then
  echo "publisher must not fall back to a PR head-SHA artifact name" >&2
  exit 1
fi
if grep -Fq -- 'IMAGE_TAG: ${{ github.event.workflow_run.head_sha }}' "$WORKFLOW"; then
  echo "publisher must not derive its image tag from the PR head SHA" >&2
  exit 1
fi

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
validation_script="$fixture_dir/pr-runtime-validation.py"
publisher_script="$fixture_dir/publisher.sh"
runtime_script="$fixture_dir/runtime.sh"
resolver_script="$fixture_dir/resolver.js"
dispatch_script="$fixture_dir/dispatch.js"
smoke_scope_script="$fixture_dir/runtime-smoke-scope.js"
refresh_selector_script="$fixture_dir/runtime-refresh-selector.js"

python3 - "$WORKFLOW" "$RUNTIME_WORKFLOW" "$validation_script" "$publisher_script" "$runtime_script" "$resolver_script" "$dispatch_script" "$smoke_scope_script" "$refresh_selector_script" <<'PY'
import json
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
publisher_jobs = yaml.load(workflow, Loader=yaml.BaseLoader)["jobs"]
publisher_job = publisher_jobs["publish"]
assert publisher_job["concurrency"] == {
    "group": "publish-pr-merge-images-${{ needs.source.outputs.title }}",
    "cancel-in-progress": "false",
    "queue": "max",
}
publisher_steps = publisher_job["steps"]
step_names = [step["name"] for step in publisher_steps]
download, validate, login, publish = map(step_names.index, (
    "Download successful PR image artifacts",
    "Validate exact PR source and artifact before registry login",
    "Login to GHCR",
    "Publish fixed PR image tags",
))
assert download < validate < login < publish, "source/artifact validation must precede registry login and publication"
download_step, = (step for step in publisher_steps if step["name"] == "Download successful PR image artifacts")
assert download_step["id"] == "download-runtime-source" and "continue-on-error" not in download_step
assert download_step["uses"] == "actions/download-artifact@9000827ccba6bdab643e8b6fd33ac0654aef8333"
expiry_step, = (step for step in publisher_steps if step.get("id") == "recheck-download-expiry")
expiry_marker, = (step for step in publisher_steps if step["name"].startswith("Exact runtime artifact expired after download failure "))
assert expiry_step["if"] == (
    "${{ failure() && steps.download-runtime-source.outcome == 'failure' && "
    "(github.event_name == 'workflow_run' || github.event.client_payload.source_run_attempt != '') }}"
)
assert expiry_marker["if"] == (
    "${{ failure() && steps.download-runtime-source.outcome == 'failure' && "
    "steps.recheck-download-expiry.outputs.expired_artifact != '' }}"
)
assert expiry_marker["name"] == (
    "Exact runtime artifact expired after download failure "
    "${{ steps.recheck-download-expiry.outputs.expired_artifact }}"
)
assert expiry_marker["run"] == "exit 1"
assert publisher_steps.index(download_step) < publisher_steps.index(expiry_step) < publisher_steps.index(expiry_marker)
assert publisher_steps.index(expiry_marker) < step_names.index("Validate exact PR source and artifact before registry login")
source_job = publisher_jobs["source"]
source_step, = (step for step in source_job["steps"] if step.get("id") == "resolve")
source_resolver_script = source_step["with"]["script"]
source_deadline = "const deadline = Date.now() + (expiryArtifactId ? 15000 : 120000);"
assert source_deadline in source_resolver_script
assert "const remaining = deadline - Date.now();" in source_resolver_script
assert "const expiryReadOptions = (options, deadlineError =" in source_resolver_script
assert "request: {signal: AbortSignal.timeout(remainingTime(deadlineError))}" in source_resolver_script, (
    "source API request timeout must consume the remaining common source window"
)
assert "const sourceReadOptions = options => expiryReadOptions(options, sourceWaitError());" in source_resolver_script
workflow_lookup = "await github.rest.actions.getWorkflow(sourceReadOptions({"
run_lookup = "await github.rest.actions.getWorkflowRun(sourceReadOptions({"
assert source_resolver_script.index(source_deadline) < source_resolver_script.index(workflow_lookup)
assert source_resolver_script.index(workflow_lookup) < source_resolver_script.index(run_lookup)
after_run_lookup = source_resolver_script[source_resolver_script.index(run_lookup):]
assert "remainingTime(sourceWaitError());" in after_run_lookup.split("const title =", 1)[0], (
    "canonical source reads must consume the same deadline after the bounded request"
)
assert expiry_step["with"]["script"] == source_step["with"]["script"]
assert expiry_step["env"] == {
    "EXPIRY_ARTIFACT_ID": "${{ needs.source.outputs.artifact_id }}",
    "EXPIRY_ARTIFACT_DIGEST": "${{ needs.source.outputs.artifact_digest }}",
}
inputs = download_step["with"]
assert inputs == {
    "artifact-ids": "${{ needs.source.outputs.artifact_id }}",
    "digest-mismatch": "error",
    "path": "/tmp/pr-runtime-artifacts/${{ needs.source.outputs.artifact_name }}",
    "github-token": "${{ github.token }}",
    "run-id": "${{ fromJSON(needs.source.outputs.source).id }}",
}
validation_path.with_name("download-inputs.parsed.json").write_text(json.dumps(inputs), encoding="utf-8")
fence = step_names.index("Fence current source attempt before registry login")
assert step_names[fence - 1:fence + 2:2] == ["Load fixed-tag images", "Login to GHCR"]
validation_path.with_name("attempt-fence.sh").write_text(publisher_steps[fence]["run"])
if "github.event.workflow_run.head_repository.full_name == github.repository" not in workflow:
    raise SystemExit("publisher must reject fork-owned source runs")
match = re.search(r"""(?ms)^cat > "\$RUNNER_TEMP/pr-runtime-validation\.py" <<'PY'
(?P<script>.*?)^PY$""",
                  publisher_steps[validate]["run"])
if match is None:
    raise SystemExit("publisher validation script was not found")
validation_path.write_text(match.group("script"), encoding="utf-8")
receipt = step_names.index("Record exact fixed-tag publication receipt")
retain = step_names.index("Retain exact fixed-tag publication receipt")
assert publish < receipt < retain
receipt_artifact = publisher_steps[retain]["with"]
assert receipt_artifact["name"] == "pr-runtime-publication-${{ github.run_id }}-attempt-${{ github.run_attempt }}"
assert receipt_artifact["path"] == "${{ runner.temp }}/exact-pr-runtime-publication.json"
assert receipt_artifact["path"].endswith("exact-pr-runtime-publication.json")
assert receipt_artifact["if-no-files-found"] == "error"
publisher_path.write_text(publisher_steps[publish]["run"], encoding="utf-8")
validation_path.with_name("publication-receipt.sh").write_text(publisher_steps[receipt]["run"], encoding="utf-8")
Path(sys.argv[6]).write_text(source_step["with"]["script"], encoding="utf-8")
runtime_workflow = runtime_workflow_path.read_text(encoding="utf-8")
runtime_definition = yaml.load(runtime_workflow, Loader=yaml.BaseLoader)
handoff_steps = runtime_definition["jobs"]["dispatch-pr-runtime-publication"]["steps"]
dispatch_script, = (step["with"]["script"] for step in handoff_steps
                    if step["name"] == "Dispatch exact runtime publication source")
Path(sys.argv[7]).write_text(dispatch_script, encoding="utf-8")
callback = next(step["with"]["script"] for step in runtime_definition["jobs"]["dispatch-pr-base-refreshes"]["steps"]
                if "script" in step.get("with", {}))
validation_path.with_name("refresh-dispatch-loop.js").write_text(
    callback[callback.index("const dispatchFailures = [];"):], encoding="utf-8")
producer_steps = {step["name"]: step for step in runtime_definition["jobs"]["pr-local-smoke"]["steps"]}
export_script = producer_steps["Export fixed-tag preview image artifact"]["run"]
assert 'SOURCE_RUN_ID="${{ github.run_id }}"' in export_script
validation_path.with_name("producer-provenance.py").write_text(export_script.split("python3 - <<'PY'\n", 1)[1].split("\nPY\n", 1)[0])
assert producer_steps["Summarize secure PR runtime artifact"]["env"]["ARTIFACT_NAME"] == producer_steps["Upload preview image artifact"]["with"]["name"]
image_meta = runtime_definition["jobs"]["image-meta"]
smoke_scope = next(step for step in image_meta["steps"] if step.get("name") == "Detect PR smoke scopes")
assert smoke_scope["env"] == {
    "VERIFIED_BASE_SHA": "${{ steps.meta.outputs.base_sha }}",
    "VERIFIED_MERGE_SHA": "${{ steps.meta.outputs.merge_sha }}",
}, "typed refresh smoke scope must use the immutable comparison checked out for this run"
Path(sys.argv[8]).write_text(smoke_scope["with"]["script"], encoding="utf-8")
refresh_job = runtime_definition["jobs"]["dispatch-pr-base-refreshes"]
refresh_script = next(step["with"]["script"] for step in refresh_job["steps"] if "with" in step and "script" in step["with"])
selector_start = refresh_script.index("const runtimePrefixes = [")
selector_end = refresh_script.index("const dependencyBotAuthors = new Set([", selector_start)
Path(sys.argv[9]).write_text(refresh_script[selector_start:selector_end], encoding="utf-8")
handoff = re.split(r"\n  [a-z][a-z-]*:\n", runtime_workflow.split("  dispatch-pr-runtime-publication:\n", 1)[1], maxsplit=1)[0]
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
for job in ["pr-local-smoke", "pr-controller-smoke"]:
    section = re.split(r"\n  [a-z][a-z-]*:", runtime_workflow.split("  " + job + ":\n", 1)[1], maxsplit=1)[0]
    if "contents: read" not in section or "contents: write" in section or "packages: write" in section:
        raise SystemExit("PR source jobs must remain read-only")
    if not re.search(r"(?m)^    cache-mode: read$", section) or "cache-to:" in section:
        raise SystemExit("PR source jobs must use provider-enforced read-only caches without exports")
runtime_script, = (step["run"] for step in runtime_definition["jobs"]["publish-runtime-images"]["steps"]
                   if step["name"] == "Promote smoke-tested service digests")
runtime_path.write_text(runtime_script, encoding="utf-8")
PY

node - "$resolver_script" "$dispatch_script" "$RUNTIME_WORKFLOW" "$WORKFLOW" "$fixture_dir/download-inputs.json" "$smoke_scope_script" "$refresh_selector_script" <<'JS'
const fs = require("fs");
const path = require("node:path");
const assert = require("assert/strict");
const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;
const resolver = new AsyncFunction("github", "context", "core", "Date", "setTimeout", "process", fs.readFileSync(process.argv[2], "utf8"));
const dispatch = new AsyncFunction("github", "context", "process", fs.readFileSync(process.argv[3], "utf8"));
const smokeScope = new AsyncFunction("github", "context", "core", "process", fs.readFileSync(process.argv[7], "utf8"));
const refreshSelector = new AsyncFunction("github", "context", "core", `${fs.readFileSync(process.argv[8], "utf8")}\nreturn hasRuntimeChange;`);
const sha = character => character.repeat(40);

async function checkDispatchFailureIsolation() {
  const loop = new AsyncFunction("github", "context", "core", "refreshTargets", "hasRuntimeChange",
    "isPreviewEligible", fs.readFileSync(path.join(path.dirname(process.argv[2]), "refresh-dispatch-loop.js"), "utf8"));
  const sent = [], failures = [];
  const targets = [7, 8].map(prNumber => ({
    pullRequest: {number: prNumber},
    tuple: {prNumber, baseRef: "develop", baseSha: sha("b"), headSha: sha("a"), mergeSha: sha("c")},
  }));
  await loop({rest: {repos: {createDispatchEvent: async event => {
    sent.push([event.event_type, event.client_payload.pr_number]);
    if (sent.length === 1) throw new Error("fixture dispatch unavailable");
  }}}}, {repo: {owner: "example", repo: "FireMUD"}}, {
    info() {}, warning() {}, setFailed: message => failures.push(message),
  }, targets, async () => true, () => true);
  assert.deepEqual(sent, [["pr-runtime-base-refresh-request", 7], ["preview-deploy", 7],
    ["pr-runtime-base-refresh-request", 8], ["preview-deploy", 8]]);
  assert.deepEqual(failures, ["pr-runtime-base-refresh-request for PR #7: fixture dispatch unavailable"]);
}
const title = `Build Runtime Images secure-pr-artifact pr-42 base-${sha("b")} head-${sha("a")} merge-${sha("c")} mode-required`;
const repository = { full_name: "benhook1013/FireMUD", default_branch: "develop" };
const source = { id: 4242, run_attempt: 2, workflow_id: 777, path: ".github/workflows/runtime-images.yml", name: title, display_title: title, event: "repository_dispatch", repository, head_repository: repository, head_branch: "develop", head_sha: sha("b"), status: "completed", conclusion: "success" };
const baseContext = { eventName: "repository_dispatch", ref: "refs/heads/develop", repo: {owner: "benhook1013", repo: "FireMUD"}, runId: 4242, payload: { repository, action: "pr-runtime-image-publication", client_payload: { source_run_id: "4242", source_run_attempt: "2" } } };
const legacyContext = {...baseContext, payload: {...baseContext.payload, client_payload: {source_run_id: "4242"}}};
const upload = {name: "Upload preview image artifact", number: 5, status: "completed", conclusion: "success",
  started_at: "2026-10-15T12:02:00Z", completed_at: "2026-10-15T12:03:00Z"};
const playMarker = {name: "Known canonical transition PLAY failure with successful authenticated cleanup",
  number: 4, status: "completed", conclusion: "skipped"};
const producer = run => ({id: 8, run_id: run.id, run_attempt: run.run_attempt, head_sha: run.head_sha,
  name: "PR Full-Stack Smoke (runtime-required=true)", workflow_name: run.name, status: "completed", conclusion: "success",
  started_at: "2026-10-15T12:01:00Z", completed_at: "2026-10-15T12:04:00Z", steps: [playMarker, upload]});
const digest = "sha256:" + "a".repeat(64);
async function resolve({ context = baseContext, runs = [source], workflow = { id: 777, name: "Build Runtime Images", path: source.path }, error = false, jobs, artifactOverride = {}, attemptOverride = {}, missingAttempt = false, legacyArchive = false, expectExpiry = false, lookupDelays = [], expiryEnv = {} } = {}) {
  let reads = 0, attemptReads = 0, clock = 0;
  const notices = [];
  class TestDate extends Date { static now() { return clock; } }
  const output = {};
  const lastRead = () => runs[Math.min(reads - 1, runs.length - 1)];
  const github = { paginate: async (route, params) => {
    assert.equal(route, "GET /repos/{owner}/{repo}/actions/runs/{run_id}/attempts/{attempt_number}/jobs");
    const {request, ...lookup} = params;
    assert.deepEqual(lookup, {...baseContext.repo, run_id: 4242, attempt_number: lastRead().run_attempt, per_page: 100});
    if (request) assert.ok(request.signal instanceof AbortSignal);
    return typeof jobs === "function" ? jobs(lastRead(), reads, request) : jobs ?? [producer(lastRead())];
  }, rest: { actions: {
    getWorkflow: async () => ({data: workflow}),
    getWorkflowRunAttempt: async ({run_id, attempt_number, request}) => {
      assert.equal(run_id, 4242);
      assert.equal(attempt_number, lastRead().run_attempt);
      assert.ok(request.signal instanceof AbortSignal);
      attemptReads++;
      return {data: {...lastRead(), run_started_at: "2026-10-15T12:00:00Z",
        updated_at: "2026-10-15T12:05:00Z", ...attemptOverride}};
    },
    listWorkflowRunArtifacts: async ({run_id, name, per_page, request}) => {
      assert.equal(run_id, 4242);
      assert.equal(per_page, 100);
      assert.ok(request.signal instanceof AbortSignal);
      const legacyName = `pr-runtime-images-pr-merge-${sha("c")}`;
      if (name === legacyName) {
        assert.ok(missingAttempt);
        return {data: legacyArchive
          ? {total_count: 1, artifacts: [{id: 73, name, workflow_run: {id: run_id}}]}
          : {total_count: 0, artifacts: []}};
      }
      assert.equal(name, `${legacyName}-attempt-${lastRead().run_attempt}`);
      if (missingAttempt === true || reads <= missingAttempt) return {data: {total_count: 0, artifacts: []}};
      return {data: {total_count: 1, artifacts: [{id: 71, name, expired: false,
        workflow_run: {id: run_id, head_sha: lastRead().head_sha},
        created_at: "2026-10-15T12:02:30Z", digest, ...artifactOverride}]}};
    },
    getWorkflowRun: async request => {
      assert.equal(request.run_id, 4242);
      assert.ok(request.request.signal instanceof AbortSignal);
      clock += lookupDelays[reads] ?? 0;
      reads++;
      if (error) throw Error("API unavailable");
      return {data: lastRead()};
    },
  } } };
  try {
    await resolver(github, context, {notice: message => notices.push(message), setOutput: (key, value) => {output[key] = value;}},
      TestDate, (fn, delay) => {clock += Math.max(delay, 60000); fn();}, {env: expiryEnv});
  } catch (error) {
    assert.deepEqual(output, {}, "unproved source must expose neither publication nor expiry output");
    throw error;
  }
  if (expectExpiry) {
    assert.equal(attemptReads, 1);
    assert.equal(reads, 2, "expiry proof must recheck the current source attempt after verifying the upload");
    assert.deepEqual(output, {expired_artifact: `source-4242-2 artifact-71 ${digest}`},
      "positive expiry must expose only the exact pre-write marker");
    return {reads, output};
  }
  if (expiryEnv.EXPIRY_ARTIFACT_ID) {
    assert.deepEqual(output, {}, "download recheck must keep mismatched or unexpired artifacts unproven");
    return {reads, output};
  }
  if (notices.length) {
    assert.equal(notices.length, 1);
    assert.match(notices[0], /canonical PLAY transition exception/);
    assert.deepEqual(output, {}, "exception attempts must expose no publication source");
    return {reads, output};
  }
  assert.equal(output.title, title);
  assert.equal(output.expired_artifact, undefined);
  assert.equal(attemptReads, 0, "fresh exact uploads retain the normal resolver path");
  assert.equal(output.artifact_name, `pr-runtime-images-pr-merge-${sha("c")}-attempt-${lastRead().run_attempt}`);
  assert.equal(output.artifact_id, "71");
  assert.equal(output.artifact_digest, "sha256:" + "a".repeat(64));
  assert.equal(JSON.parse(output.source).status, "completed");
  assert.equal(JSON.parse(output.source).run_attempt, lastRead().run_attempt);
  return {reads, output};
}
const runtimeWorkflow = fs.readFileSync(process.argv[4], "utf8");
const diagnosticPaths = [
  "dev-tools/validation/collect-gradle-compile-failure.py",
  "dev-tools/validation/compile-failure-facts.init.gradle",
];
async function smokeDecision(paths) {
  const entries = paths.map(filename => ({filename}));
  const outputs = {};
  await smokeScope(
    {rest: {pulls: {listFiles: "listFiles"}}, paginate: async () => entries},
    {eventName: "pull_request", repo: {}, payload: {pull_request: {number: 42, changed_files: entries.length}}},
    {warning: () => {}, setOutput: (key, value) => {outputs[key] = value;}},
  );
  return outputs.runtime_smoke_required;
}
async function dispatchSmokeDecision({files = [], base = sha("b"), merge = sha("c"),
  comparison = {}, unavailable = false} = {}) {
  let mutableFileListRequested = false;
  const requests = [];
  const output = {};
  const github = {
    rest: {pulls: {listFiles: async () => {
      mutableFileListRequested = true;
      throw new Error("typed refresh must not read mutable PR files");
    }}},
    request: async (route, params) => {
      assert.equal(route, "GET /repos/{owner}/{repo}/compare/{basehead}");
      assert.equal(params.basehead, `${base}...${merge}`);
      assert.equal(params.page, 1);
      assert.equal(params.per_page, 1);
      assert.ok(params.request.signal instanceof AbortSignal, "immutable comparison request must be bounded");
      requests.push([route, params.basehead]);
      if (unavailable) throw new Error("immutable comparison unavailable");
      return {data: {
        base_commit: {sha: base}, merge_base_commit: {sha: base}, status: "ahead", files,
        ...comparison,
      }};
    },
  };
  await smokeScope(github,
    {eventName: "repository_dispatch", repo: {owner: "owner", repo: "repo"},
      payload: {client_payload: {pr_number: 42}}},
    {warning() {}, setOutput: (key, value) => {output[key] = value;}},
    {env: {VERIFIED_BASE_SHA: base, VERIFIED_MERGE_SHA: merge}});
  assert.equal(mutableFileListRequested, false, "typed refresh must never call mutable pulls.listFiles");
  assert.equal(requests.length, 1, "typed refresh must use one immutable comparison read");
  return output;
}
const refreshEntries = [];
const runtimeSelector = refreshSelector(
  {rest: {pulls: {listFiles: "listFiles"}}, paginate: async () => refreshEntries},
  {repo: {}, payload: {}},
  {warning: () => {}},
);
async function refreshDecision(paths) {
  refreshEntries.splice(0, refreshEntries.length, ...paths.map(filename => ({filename})));
  const hasRuntimeChange = await runtimeSelector;
  return hasRuntimeChange({number: 42, changed_files: refreshEntries.length});
}
const handoffCondition = runtimeWorkflow.split("  dispatch-pr-runtime-publication:\n")[1].match(/^    if: \$\{\{ (.*) \}\}$/m)[1]
  .replace(/needs\.([a-z-]+)/g, (_, key) => `needs[${JSON.stringify(key)}]`);
const admitted = new Function("github", "needs", "always", "cancelled", "format", `return ${handoffCondition};`);
const trigger = {event_name: "repository_dispatch", event: {action: "pr-runtime-base-refresh", repository}, ref: "refs/heads/develop"};
const success = {"image-meta": {result: "success", outputs: {controller_smoke_required: "false"}}, "pr-local-smoke": {result: "success", outputs: {publishable: "true"}}, "pr-controller-smoke": {result: "skipped"}};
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
for (const publishable of ["false", "", undefined]) {
  assert.equal(admits(trigger, {...success, "pr-local-smoke": {result: "success", outputs: {publishable}}}), false);
}
(async () => {
  for (const path of diagnosticPaths) {
    assert.equal(await smokeDecision([path]), "false", `${path} must not require runtime smoke`);
    assert.equal(await refreshDecision([path]), false, `${path} must not select a runtime refresh`);
  }
  assert.equal(await smokeDecision(diagnosticPaths), "false", "diagnostics-only changes must not require runtime smoke");
  assert.equal(await refreshDecision(diagnosticPaths), false, "diagnostics-only changes must not select a runtime refresh");
  for (const path of ["services/game-session-service/Dockerfile", "dev-tools/build-local-smoke-images.sh"]) {
    assert.equal(await smokeDecision([path]), "true", `${path} must continue to require runtime smoke`);
    assert.equal(await refreshDecision([path]), true, `${path} must continue to select a runtime refresh`);
  }
  assert.deepEqual(await dispatchSmokeDecision({files: [{filename: "README.md"}]}), {
    runtime_smoke_required: "false", controller_smoke_required: "false",
  }, "exact immutable documentation changes must select neither smoke");
  assert.deepEqual(await dispatchSmokeDecision({files: [{filename: "services/account-service/Dockerfile"}]}), {
    runtime_smoke_required: "true", controller_smoke_required: "false",
  }, "exact immutable service changes must select runtime smoke only");
  assert.deepEqual(await dispatchSmokeDecision({files: [{filename: "services/hosted-environment-identity-controller/Dockerfile"}]}), {
    runtime_smoke_required: "false", controller_smoke_required: "true",
  }, "exact immutable controller changes must select controller smoke only");
  const wrongBase = sha("d");
  assert.deepEqual(await dispatchSmokeDecision({files: [{filename: "README.md"}],
    comparison: {base_commit: {sha: wrongBase}, merge_base_commit: {sha: wrongBase}}}), {
    runtime_smoke_required: "true", controller_smoke_required: "true",
  }, "a mismatched immutable base must require both smokes");
  assert.deepEqual(await dispatchSmokeDecision({files: Array.from({length: 300}, (_, index) => ({filename: `docs/${index}.md`}))}), {
    runtime_smoke_required: "true", controller_smoke_required: "true",
  }, "a capped immutable comparison must require both smokes");
  assert.deepEqual(await dispatchSmokeDecision({unavailable: true}), {
    runtime_smoke_required: "true", controller_smoke_required: "true",
  }, "an unavailable immutable comparison must require both smokes");
  let dispatched;
  const dispatchClient = {rest: {repos: {createDispatchEvent: async payload => {dispatched = payload;}}}};
  await dispatch(dispatchClient, baseContext, {env: {GITHUB_RUN_ATTEMPT: "2"}});
  assert.deepEqual(dispatched, {...baseContext.repo, event_type: "pr-runtime-image-publication",
    client_payload: {source_run_id: "4242", source_run_attempt: "2"}});
  for (const attempt of [undefined, "0", "02", "1.5", "9007199254740992"]) {
    dispatched = undefined;
    await assert.rejects(dispatch(dispatchClient, baseContext, {env: {GITHUB_RUN_ATTEMPT: attempt}}), /native attempt/);
    assert.equal(dispatched, undefined);
  }
  const direct = await resolve();
  const exceptionJob = {...producer(source), steps: [{
    name: "Known canonical transition PLAY failure with successful authenticated cleanup",
    status: "completed", conclusion: "success"}]};
  assert.deepEqual((await resolve({jobs: [exceptionJob]})).output, {});
  assert.equal((await resolve({jobs: [{...exceptionJob, steps: [{...exceptionJob.steps[0], conclusion: "skipped"}]}]})).output.title, title);
  assert.equal((await resolve({jobs: [{...producer(source), name: "PR Full-Stack Smoke (runtime-required=false)"}]})).output.title, title);
  for (const jobs of [[], [producer(source), producer(source)], [{...producer(source), run_attempt: 1}],
      [{...producer(source), run_id: 4241}], [{...producer(source), head_sha: sha("a")}],
      [{...producer(source), conclusion: "failure"}], [{...producer(source), status: "in_progress"}]]) {
    await assert.rejects(resolve({jobs}), /successful runtime image job from the exact source attempt/);
  }
  const pending = {...source, status: "in_progress", conclusion: null};
  assert.equal((await resolve({runs: [pending, source]})).reads, 2);
  assert.equal((await resolve({runs: [pending, source], lookupDelays: [0, 59500]})).reads, 2);
  await assert.rejects(resolve({runs: [pending, source], lookupDelays: [0, 60500]}), /terminal success within the bounded wait/);
  const callbackContext = {...baseContext, eventName: "workflow_run", payload: {repository, workflow_run: source}};
  const callback = await resolve({context: callbackContext});
  assert.equal(callback.output.title, direct.output.title);
  assert.equal(callback.output.artifact_name, direct.output.artifact_name);
  const prSource = {...source, event: "pull_request", head_sha: sha("a"), head_branch: "feature/ci"};
  const prCallback = {...callbackContext, payload: {repository, workflow_run: prSource}};
  assert.equal((await resolve({runs: [prSource], context: legacyContext})).output.artifact_name, direct.output.artifact_name);
  await assert.rejects(resolve({runs: [prSource]}), /source run provenance/);
  assert.equal((await resolve({context: legacyContext})).output.artifact_name, direct.output.artifact_name);
  assert.equal((await resolve({runs: [prSource], context: prCallback})).output.artifact_name, direct.output.artifact_name);
  const attemptOne = {...source, run_attempt: 1};
  await assert.rejects(resolve({context: {...callbackContext, payload: {repository, workflow_run: attemptOne}}}), /current publication source attempt differs/);
  await assert.rejects(resolve({runs: [{...pending, run_attempt: 1}, source]}), /current publication source attempt differs/);
  for (const run_attempt of [undefined, "2", 0, 2.5]) {
    await assert.rejects(resolve({runs: [{...source, run_attempt}]}), /provenance/);
    await assert.rejects(resolve({context: {...callbackContext, payload: {repository, workflow_run: {...source, run_attempt}}}}), /callback source attempt/);
  }
  const publisherWorkflow = fs.readFileSync(process.argv[5], "utf8");
  const publishGuard = "if: ${{ needs.source.outputs.source != '' && needs.source.outputs.expired_artifact == '' }}";
  assert.ok(publisherWorkflow.includes(publishGuard), "expiry or missing source must skip privileged publication");
  assert.ok(publisherWorkflow.includes(
    "- name: Exact runtime artifact expired ${{ steps.resolve.outputs.expired_artifact }}\n" +
    "        if: ${{ success() && steps.resolve.outputs.expired_artifact != '' }}\n" +
    "        run: exit 1"
  ), "expiry must remain a native pre-write failure step");
  const inputs = JSON.parse(fs.readFileSync(path.join(path.dirname(process.argv[6]), "download-inputs.parsed.json"), "utf8"));
  for (const artifactOverride of [{expired:"true"}, {digest:"not-sha256"}, {id:0}, {workflow_run:{id:4243}}]) {
    await assert.rejects(resolve({artifactOverride}), /immutable exact-attempt artifact and SHA256/);
  }
  const expired = {expired: true};
  for (const [context, run] of [[baseContext, source], [callbackContext, source], [prCallback, prSource]]) {
    await resolve({context, runs: [run], artifactOverride: expired, expectExpiry: true});
  }
  await assert.rejects(resolve({context: legacyContext, artifactOverride: expired}), /legacy source-run handoff/);
  const expiryEnv = {EXPIRY_ARTIFACT_ID: "71", EXPIRY_ARTIFACT_DIGEST: digest};
  await resolve({expiryEnv, artifactOverride: expired, expectExpiry: true});
  for (const artifactOverride of [{expired: false}, {...expired, id: 72},
    {...expired, digest: "sha256:" + "b".repeat(64)}]) {
    await resolve({expiryEnv, artifactOverride});
  }
  await assert.rejects(resolve({expiryEnv, artifactOverride: expired,
    jobs: [{...producer(source), steps: []}]}), /exact successful native artifact upload/);
  await assert.rejects(resolve({expiryEnv, artifactOverride: expired,
    runs: [source, {...source, run_attempt: 3}]}), /source attempt changed/);
  for (const source_run_attempt of [null, 2, ["2"], "0", "02", "bad", "9007199254740992"]) {
    await assert.rejects(resolve({context: {...baseContext,
      payload: {...baseContext.payload, client_payload: {source_run_id: "4242", source_run_attempt}}}}),
      /handoff source attempt/);
  }
  for (const steps of [[], [upload, upload], [{...upload, conclusion: "skipped"}]]) {
    await assert.rejects(resolve({jobs: [{...producer(source), steps}], artifactOverride: expired}),
      /exact successful native artifact upload/);
  }
  await assert.rejects(resolve({artifactOverride: {...expired, digest: ""}}), /immutable exact-attempt artifact/);
  await assert.rejects(resolve({artifactOverride: {...expired, workflow_run: {id: source.id, head_sha: sha("d")}}}),
    /exact successful native artifact upload/);
  await assert.rejects(resolve({artifactOverride: {...expired, created_at: "2026-10-15T12:01:00Z"}}),
    /did not originate in the exact attempt upload/);
  await assert.rejects(resolve({artifactOverride: expired, attemptOverride: {run_attempt: 1}}),
    /attempt differs from the selected run/);
  await assert.rejects(resolve({artifactOverride: expired, attemptOverride: {run_started_at: "2026-10-15T12:02:00Z"}}),
    /did not originate in the exact attempt upload/);
  await assert.rejects(resolve({runs: [source, {...source, run_attempt: 3}], artifactOverride: expired}),
    /source attempt changed/);
  const delayedPlay = await resolve({missingAttempt: true, jobs: (run, reads, request) => {
    if (reads === 1) return [{...producer(run), steps: undefined}];
    assert.ok(request?.signal instanceof AbortSignal, "exact missing-step refresh shares the source read deadline");
    return [{...producer(run), steps: [{...playMarker, conclusion: "success"}]}];
  }});
  assert.equal(delayedPlay.reads, 2);
  assert.deepEqual(delayedPlay.output, {}, "the verified delayed exception never exposes a publication source");
  let sparseReads = 0;
  await assert.rejects(resolve({missingAttempt: true, jobs: run => {
    sparseReads++;
    return [{...producer(run), steps: []}];
  }}), /PLAY exception step evidence is unavailable within the bounded wait/);
  assert.equal(sparseReads, 2, "the missing exact-step reread is bounded");
  await checkDispatchFailureIsolation();
  const delayedArtifact = await resolve({missingAttempt: 1});
  assert.equal(delayedArtifact.reads, 2);
  assert.equal(delayedArtifact.output.artifact_id, "71");
  await assert.rejects(resolve({missingAttempt: true}), /artifact is unavailable within the bounded publication wait/);
  const earlierProducer = [{...producer(source), steps: [playMarker]}];
  const earlierSuccessfulUpload = [{...producer(source), steps: [playMarker,
    {name: "Upload preview image artifact", status: "completed", conclusion: "success", number: 12},
  ]}];
  await assert.rejects(resolve({missingAttempt: true, legacyArchive: true, jobs: earlierSuccessfulUpload}),
    /Start a fresh build for the exact current PR tuple/);
  await assert.rejects(resolve({missingAttempt: true, jobs: earlierProducer}), /Re-run all jobs/);
  assert.ok(publisherWorkflow.includes("artifact_name: ${{ steps.resolve.outputs.artifact_name }}"));
  const uploadStepSource = runtimeWorkflow.split("      - name: Upload preview image artifact\n")[1]
    .split("      - name: Summarize secure PR runtime artifact\n")[0];
  assert.ok(uploadStepSource.includes("actions/upload-artifact@cf430e030ddbb5b0abf93d22962f4752f3646cd9"));
  assert.equal(uploadStepSource.includes("overwrite: true"), false);
  const uploadName = uploadStepSource.match(/^          name: (.+)$/m)[1];
  const uploaded = (run_attempt, id) => ({id, run_id: source.id, name: uploadName
    .replace("${{ needs.image-meta.outputs.image_tag }}", `pr-merge-${sha("c")}`)
    .replace("${{ github.run_attempt }}", String(run_attempt))});
  // The pinned action selects the immutable ID within the producer run.
  for (const {output} of [direct, callback, await resolve({runs: [prSource], context: prCallback})]) {
    const select = artifacts => artifacts.filter(artifact => artifact.run_id === JSON.parse(output.source).id &&
      String(artifact.id) === output.artifact_id);
    const old = uploaded(1, 70), exact = uploaded(2, 71);
    const legacy = {...old, name: `pr-runtime-images-pr-merge-${sha("c")}`};
    assert.equal(old.name, `${legacy.name}-attempt-1`);
    assert.equal(exact.name, `${legacy.name}-attempt-2`);
    assert.deepEqual(select([old]), [], "attempt 1 alone must not satisfy attempt 2");
    assert.deepEqual(select([legacy]), [], "merge-name-only archive must not satisfy attempt 2");
    assert.deepEqual(select([{...exact, id: 72}]), [], "a matching name cannot substitute for the pinned ID");
    assert.deepEqual(select([{...exact, run_id: source.id + 1}]), [], "the ID must be scoped to its producer run");
    assert.deepEqual(select([old, exact]), [exact]);
    assert.equal(exact.name, output.artifact_name, "the pinned artifact name must match its provenance");
  }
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
source_run_attempt='2'
workflow_id='777'
pr_number='42'
base_sha='bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb'
head_sha='aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa'
merge_sha='cccccccccccccccccccccccccccccccccccccccc'
source_title="Build Runtime Images secure-pr-artifact pr-${pr_number} base-${base_sha} head-${head_sha} merge-${merge_sha} mode-required"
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
REPOSITORY="$repository" PR_NUMBER="$pr_number" BASE_SHA="$base_sha" HEAD_SHA="$head_sha" \
  MERGE_SHA="$merge_sha" IMAGE_TAG="pr-merge-$merge_sha" SOURCE_RUN_ID="$source_run_id" \
  GITHUB_RUN_ATTEMPT="$source_run_attempt" PROVENANCE_PATH="$artifact_dir/pr-runtime-provenance.json" \
  python3 "$fixture_dir/producer-provenance.py"

cat > "$fixture_dir/source-run.json" <<EOF
{"id":${source_run_id},"run_attempt":${source_run_attempt},"workflow_id":${workflow_id},"name":"Build Runtime Images","path":".github/workflows/runtime-images.yml","event":"pull_request","status":"completed","conclusion":"success","display_title":"${source_title}","head_sha":"${head_sha}","head_branch":"feature/ci","repository":{"full_name":"${repository}"},"head_repository":{"full_name":"${repository}"}}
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
include_claim_headers=false
if [[ "${2:-}" == --include && "${3:-}" == --method && "${4:-}" == GET ]]; then
  include_claim_headers=true
  set -- api "$5"
fi
case "${2:-}" in
  repos/benhook1013/FireMUD/actions/runs/4242) cat "$FIXTURE_DIR/source-run.json" ;;
  repos/benhook1013/FireMUD/pulls/42)
    if [[ "${PUBLISH_PR_CLOSED:-}" == true ]] &&
       [[ -s "$FIXTURE_DIR/push-attempt-log" || -s "$FIXTURE_DIR/verified-services" ]]; then
      jq '.state = "closed"' "$FIXTURE_DIR/pull-request.json"
      exit 0
    fi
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
  repos/benhook1013/FireMUD/git/ref/tags/firemud-runtime-refresh-intent/*)
    if [[ -n "${RUNTIME_CLAIM_LOOKUPS:-}" ]]; then
      printf '%s\n' "$2" >> "$RUNTIME_CLAIM_LOOKUPS"
    fi
    [[ "$2" == "${EXPECTED_RUNTIME_CLAIM_REF:-}" ]] || exit 2
    if [[ -n "${MOCK_RUNTIME_CLAIM_REF_HTTP_STATUS:-}" ]] &&
      { [[ "${MOCK_RUNTIME_CLAIM_REF_PERSISTENT:-}" == true ]] ||
        [[ "$(wc -l < "$RUNTIME_CLAIM_LOOKUPS")" -eq 1 ]]; }; then
      if [[ "$include_claim_headers" == true ]]; then
        printf 'HTTP/2 %s\r\n' "$MOCK_RUNTIME_CLAIM_REF_HTTP_STATUS"
        if [[ -n "${MOCK_RUNTIME_CLAIM_REF_RATE_HEADERS:-}" ]]; then
          printf '%b\r\n' "$MOCK_RUNTIME_CLAIM_REF_RATE_HEADERS"
        else
          printf 'Retry-After: %s\r\n' "${MOCK_RUNTIME_CLAIM_REF_RETRY_AFTER:-0}"
        fi
        printf '\r\n{}\n'
      fi
      echo "gh: Test claim lookup response (HTTP $MOCK_RUNTIME_CLAIM_REF_HTTP_STATUS)" >&2
      exit 1
    fi
    [[ "$include_claim_headers" != true ]] || printf 'HTTP/2 200\r\n\r\n'
    cat "$FIXTURE_DIR/runtime-claim-ref.json"
    ;;
  repos/benhook1013/FireMUD/git/tags/*)
    [[ "$2" == "${EXPECTED_RUNTIME_CLAIM_TAG:-}" ]] || exit 2
    [[ "$include_claim_headers" != true ]] || printf 'HTTP/2 200\r\n\r\n'
    cat "$FIXTURE_DIR/runtime-claim-tag.json"
    ;;
  repos/benhook1013/FireMUD/commits/cccccccccccccccccccccccccccccccccccccccc) cat "$FIXTURE_DIR/merge-commit.json" ;;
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

# Execute the real credential-free metadata admission for a feature-base bot PR.
# Preview admission is a separate privileged boundary; exact tuple checks remain.
PATH="$fake_bin:$PATH" FIXTURE_DIR="$fixture_dir" python3 - "$RUNTIME_WORKFLOW" <<'PY'
import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
from urllib.parse import quote

fixture = Path(os.environ["FIXTURE_DIR"])
workflow = Path(sys.argv[1]).read_text()
def read_step(name):
    section = workflow.split(f"      - name: {name}\n", 1)[1].split("\n      - name:", 1)[0]
    script = section.split("        run: |\n", 1)[1]
    return "\n".join(line[10:] if line.startswith("          ") else line for line in script.splitlines())

script_template = read_step("Derive image tags")
claim_script = read_step("Verify runtime refresh claim")
assert workflow.index("      - name: Verify runtime refresh claim") < workflow.index(
    "      - name: Runtime refresh claim generation") < workflow.index("      - name: Derive image tags")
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
    current_env = {**env, **(overrides or {})}
    event_path = fixture / "runtime-meta-event.json"
    event_path.write_text(json.dumps({"client_payload": {
        "runtime_refresh_claim_witness": current_env.get("TEST_RUNTIME_CLAIM_WITNESS", ""),
    }}))
    current_env["GITHUB_EVENT_PATH"] = str(event_path)
    current_env.update({
        "BASE_REF_CALLS": str(calls),
        "EXPECTED_BASE_REF_ENDPOINT": "repos/benhook1013/FireMUD/git/ref/heads/" + quote(current_env["EVENT_BASE_REF"], safe="/"),
    })
    if event_name == "repository_dispatch":
        receipt = subprocess.run(["bash", "-c", claim_script], env=current_env, text=True, capture_output=True)
        if receipt.returncode != 0:
            return receipt
    script = script_template.replace("${{ github.event_name }}", event_name)
    return subprocess.run(["bash", "-c", script], env=current_env, text=True, capture_output=True)

claim_sha = "d" * 40
claim_witness = "f" * 64
admission_revision = "9" * 40
claim_tag_file = fixture / "runtime-claim-tag.json"

def install_claim(request, merge, branch, owner_revision=admission_revision):
    base_ref_hash = hashlib.sha256(request["base"]["ref"].encode()).hexdigest()
    claim = f"firemud-runtime-refresh-intent/v1/pr-{request['number']}/{merge['sha']}/{base_ref_hash}/g1"
    claim_ref = {"ref": f"refs/tags/{claim}", "object": {"type": "tag", "sha": claim_sha}}
    annotation = {"pr_number": str(request["number"]), "base_ref": request["base"]["ref"],
                  "base_sha": branch["object"]["sha"], "head_sha": request["head"]["sha"],
                  "merge_sha": merge["sha"], "generation": "1",
                  "witness_sha256": hashlib.sha256(claim_witness.encode()).hexdigest()}
    if owner_revision is not None:
        annotation["owner_revision"] = owner_revision
    claim_tag = {"sha": claim_sha, "tag": claim,
                 "object": {"type": "commit", "sha": owner_revision if owner_revision is not None else merge["sha"]},
                 "message": json.dumps(annotation, ensure_ascii=False, separators=(",", ":")) + "\n"}
    claim_tag_file = fixture / "runtime-claim-tag.json"
    (fixture / "runtime-claim-ref.json").write_text(json.dumps(claim_ref))
    claim_tag_file.write_text(json.dumps(claim_tag))
    return {
        "EVENT_RUNTIME_REFRESH_CLAIM": "1",
        "TEST_RUNTIME_CLAIM_WITNESS": claim_witness,
        "EXPECTED_RUNTIME_CLAIM_REF": f"repos/benhook1013/FireMUD/git/ref/tags/{claim}",
        "EXPECTED_RUNTIME_CLAIM_TAG": f"repos/benhook1013/FireMUD/git/tags/{claim_sha}",
    }

try:
    missing_claim = admit(request, merge, branch)
    assert missing_claim.returncode != 0
    assert not Path(env["GITHUB_OUTPUT"]).read_text()
    legacy_request = install_claim(request, merge, branch, owner_revision=None)
    legacy_result = admit(request, merge, branch, legacy_request)
    assert legacy_result.returncode == 0, legacy_result.stderr
    assert f"runtime_refresh_claim_tag={claim_sha}\n" in Path(env["GITHUB_OUTPUT"]).read_text()
    claim_request = install_claim(request, merge, branch)
    claim_ref = json.loads((fixture / "runtime-claim-ref.json").read_text())
    claim_tag = json.loads(claim_tag_file.read_text())
    claim = claim_tag["tag"]
    accepted_claim = admit(request, merge, branch, claim_request)
    assert accepted_claim.returncode == 0, accepted_claim.stderr
    output = Path(env["GITHUB_OUTPUT"]).read_text()
    assert f"merge_sha={merge['sha']}\n" in output
    assert f"base_ref={request['base']['ref']}\n" in output
    assert f"image_tag=pr-merge-{merge['sha']}\n" in output
    assert f"base_image=ghcr.io/benhook1013/firemud-base:{merge['sha']}\n" in output
    assert "runtime_refresh_claim=1\n" in output
    assert "runtime_refresh_claim_attempt=1\n" in output
    assert f"runtime_refresh_claim_tag={claim_sha}\n" in output
    assert claim_witness not in output
    claim_lookups = fixture / "claim-read-retry-lookups"
    for http_status, persistent, count, succeeds, retry_after in [
        (503, False, 2, True, 0),
        (503, True, 3, False, 0),
        (404, False, 2, True, 0),
        (404, True, 3, False, 0),
        (429, False, 2, True, 1),
        (429, False, 2, True, 0),
        (429, True, 3, False, 0),
        (429, True, 1, False, 120),
    ]:
        claim_lookups.unlink(missing_ok=True)
        retried_claim = admit(request, merge, branch, {
            **claim_request, "RUNTIME_CLAIM_LOOKUPS": str(claim_lookups),
            "MOCK_RUNTIME_CLAIM_REF_HTTP_STATUS": str(http_status),
            "MOCK_RUNTIME_CLAIM_REF_PERSISTENT": str(persistent).lower(),
            "MOCK_RUNTIME_CLAIM_REF_RETRY_AFTER": str(retry_after),
        })
        assert (retried_claim.returncode == 0) == succeeds, retried_claim.stderr
        assert claim_lookups.read_text().splitlines() == [claim_request["EXPECTED_RUNTIME_CLAIM_REF"]] * count
        claim_output = Path(env["GITHUB_OUTPUT"]).read_text()
        assert ("runtime_refresh_claim_attempt=1" in claim_output) == succeeds, claim_output
        if not succeeds:
            assert "positively identified as the original receiver" in retried_claim.stderr, retried_claim.stderr
    fixture_clock = fixture / "claim-clock"
    fixture_clock.mkdir()
    for name, body in {
        "date": '#!/usr/bin/env bash\n[[ "$*" == "-u +%s" ]] || exit 2\nprintf "%s\\n" 1770000000\n',
        "sleep": '#!/usr/bin/env bash\n[[ "$#" == 1 && "$1" =~ ^[0-9]+$ ]] || exit 2\nprintf "%s\\n" "$1" >> "$CLAIM_CLOCK_WAITS"\n',
    }.items():
        executable = fixture_clock / name
        executable.write_text(body)
        executable.chmod(0o700)
    waits = fixture_clock / "waits"
    rate_reset = "1770000003"
    for headers, count, succeeds in [
        (f"X-RateLimit-Remaining: 0\\nX-RateLimit-Reset: {rate_reset}", 2, True),
        ("Retry-After: 1", 2, True),
        ("Retry-After: 1\\nX-RateLimit-Remaining: 0\\nX-RateLimit-Reset: 1", 2, True),
        ("X-RateLimit-Remaining: 0\\nX-RateLimit-Reset: 1", 1, False),
        ("Retry-After: 1\\nX-RateLimit-Remaining: 1\\nX-RateLimit-Reset: 9999999999", 2, True),
        ("Retry-After: 1.5", 1, False),
        ("Retry-After: 1\\nRetry-After: 2", 1, False),
        ("X-RateLimit-Remaining: 1\\nX-RateLimit-Reset: 9999999999", 1, False),
    ]:
        claim_lookups.unlink(missing_ok=True)
        waits.write_text("")
        retried_claim = admit(request, merge, branch, {
            **claim_request, "RUNTIME_CLAIM_LOOKUPS": str(claim_lookups),
            "PATH": f"{fixture_clock}:{env['PATH']}", "CLAIM_CLOCK_WAITS": str(waits),
            "MOCK_RUNTIME_CLAIM_REF_HTTP_STATUS": "403",
            "MOCK_RUNTIME_CLAIM_REF_RATE_HEADERS": headers,
        })
        assert (retried_claim.returncode == 0) == succeeds, retried_claim.stderr
        assert claim_lookups.read_text().splitlines() == [claim_request["EXPECTED_RUNTIME_CLAIM_REF"]] * count
        assert ("runtime_refresh_claim_attempt=1" in Path(env["GITHUB_OUTPUT"]).read_text()) == succeeds
        assert waits.read_text().splitlines() == (["3" if rate_reset in headers else "1"] if count == 2 else [])
    unavailable_base = admit(request, merge, branch, {**claim_request, "MOCK_BASE_REF_MISSING": "true"})
    assert unavailable_base.returncode != 0
    assert Path(env["GITHUB_OUTPUT"]).read_text().splitlines() == [
        "runtime_refresh_claim=1", f"runtime_refresh_claim_tag={claim_sha}", "runtime_refresh_claim_attempt=1",
    ]
    assert admit(request, merge, branch, {**claim_request, "TEST_RUNTIME_CLAIM_WITNESS": "b" * 64}).returncode != 0
    assert admit(request, merge, branch, {**claim_request, "TEST_RUNTIME_CLAIM_WITNESS": ""}).returncode != 0
    noncanonical_witness = admit(request, merge, branch, {
        **claim_request, "TEST_RUNTIME_CLAIM_WITNESS": claim_witness + "\n",
    })
    assert noncanonical_witness.returncode != 0
    assert not Path(env["GITHUB_OUTPUT"]).read_text()
    assert admit(request, merge, branch, {**claim_request, "EVENT_RUNTIME_REFRESH_CLAIM": ""}).returncode != 0
    malformed_owner = admission_revision + "\n"
    malformed_annotation = {**json.loads(claim_tag["message"]), "owner_revision": malformed_owner}
    for invalid_tag in [
        {**claim_tag, "object": {"type": "commit", "sha": merge["sha"]}},
        {**claim_tag, "message": claim_tag["message"] + "\n"},
        {**claim_tag, "object": {"type": "commit", "sha": malformed_owner},
         "message": json.dumps(malformed_annotation, separators=(",", ":")) + "\n"},
    ]:
        claim_tag_file.write_text(json.dumps(invalid_tag))
        assert admit(request, merge, branch, claim_request).returncode != 0
        assert "runtime_refresh_claim=1\n" not in Path(env["GITHUB_OUTPUT"]).read_text()
    oversized_generation = "9007199254740992"
    oversized_claim = claim.removesuffix("/g1") + f"/g{oversized_generation}"
    oversized_lookup = fixture / "oversized-claim-lookup"
    oversized_lookup.unlink(missing_ok=True)
    (fixture / "runtime-claim-ref.json").write_text(json.dumps({**claim_ref, "ref": f"refs/tags/{oversized_claim}"}))
    claim_body = {**json.loads(claim_tag["message"]), "generation": oversized_generation}
    claim_tag_file.write_text(json.dumps({**claim_tag, "tag": oversized_claim,
                                        "message": json.dumps(claim_body) + "\n"}))
    oversized_result = admit(request, merge, branch, {
        **claim_request, "EVENT_RUNTIME_REFRESH_CLAIM": oversized_generation,
        "EXPECTED_RUNTIME_CLAIM_REF": f"repos/benhook1013/FireMUD/git/ref/tags/{oversized_claim}",
        "RUNTIME_CLAIM_LOOKUPS": str(oversized_lookup),
    })
    assert oversized_result.returncode != 0, oversized_result
    assert "Runtime PR refresh claim identity is invalid." in oversized_result.stderr, oversized_result.stderr
    assert not oversized_lookup.exists(), "invalid generation reached claim-ref lookup"
    (fixture / "runtime-claim-ref.json").write_text(json.dumps(claim_ref))
    claim_tag_file.write_text(json.dumps(claim_tag))
    assert admit(request, merge, branch, claim_request, event_name="pull_request").returncode == 0
    assert "runtime_refresh_claim=" not in Path(env["GITHUB_OUTPUT"]).read_text()
    labeled_request = json.loads(json.dumps(request))
    labeled_request["labels"] = [{"name": "canonical-play-transition"}]
    assert admit(labeled_request, merge, branch, {"EVENT_ACTION": "other"}).returncode != 0
    assert branch["object"]["sha"] not in dict(line.split("=", 1) for line in output.splitlines())["base_image"]
    literal_marker = fixture / "must-not-execute"
    valid_refs = ("feature/topic+fix", "feature/@/parent", "feature/世界", "feature/#fragment", "feature/%encoded",
                  f"feature/$(touch${{IFS}}{literal_marker})")
    for base_ref in valid_refs:
        ref_request, ref_branch = json.loads(json.dumps(request)), json.loads(json.dumps(branch))
        ref_request["base"]["ref"] = base_ref
        ref_branch["ref"] = "refs/heads/" + base_ref
        ref_claim = install_claim(ref_request, merge, ref_branch)
        accepted_ref = admit(ref_request, merge, ref_branch, {**ref_claim, "EVENT_BASE_REF": base_ref})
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
finally:
    for path, original in zip(paths, originals):
        path.write_text(original)
PY

# A stacked grandchild has no published feature-base image, JARs, or cache.
# Execute both real source-build scripts; only their Gradle and Docker sinks
# are simulated. No actual Gradle process, Docker command, or registry is used.
python3 - "$ROOT_DIR" "$fixture_dir" "$merge_sha" "$base_sha" <<'PY'
import json
import os
from pathlib import Path
import shutil
import subprocess
import sys

import yaml

root, fixture = map(Path, sys.argv[1:3])
merge_sha, feature_base_sha = sys.argv[3:5]
workflow = yaml.load((root / ".github/workflows/runtime-images.yml").read_text(), Loader=yaml.BaseLoader)
job = workflow["jobs"]["pr-local-smoke"]
assert job["permissions"] == {"contents": "read", "pull-requests": "read"}
assert job["env"]["SMOKE_IMAGE_LOCAL_ONLY"] == "true"
assert job["env"]["SMOKE_MINIO_LOCAL_ONLY"] == "true"
gradle_setup = [step for step in job["steps"] if step.get("uses", "").startswith("gradle/actions/setup-gradle@")]
assert len(gradle_setup) == 1 and gradle_setup[0]["with"]["cache-read-only"] == "true"
build_step = next(step for step in job["steps"] if step.get("name") == "Build local PR runtime images")
assert build_step["env"]["MERGE_SHA"] == "${{ needs.image-meta.outputs.merge_sha }}"
assert 'bash ./dev-tools/build-local-smoke-images.sh "$MERGE_SHA"' in build_step["run"]
assert build_step["id"] == "runtime-images-build"
evidence = next(step for step in job["steps"] if step.get("name") == "Retain runtime bootJar compile-failure evidence")
assert evidence["if"] == "${{ failure() && steps.runtime-images-build.outcome == 'failure' }}"
assert evidence["continue-on-error"] == "true"
assert evidence["uses"] == "actions/upload-artifact@cf430e030ddbb5b0abf93d22962f4752f3646cd9"
assert evidence["with"]["name"] == "runtime-bootjar-compile-failure-${{ github.run_id }}-attempt-${{ github.run_attempt }}"
assert "steps.runtime-images-build.outputs.runtime_compile_failure_path" in evidence["with"]["path"]
assert evidence["with"]["if-no-files-found"] == "warn"
assert evidence["with"]["retention-days"] == "3"
for dependency in ("collect-gradle-compile-failure.py", "compile-failure-facts.init.gradle"):
    path = "dev-tools/validation/" + dependency
    assert path not in workflow["on"]["pull_request"]["paths"]
for source_path in ("services/**", "dev-tools/build-local-smoke-images.sh", "dev-tools/build-compose-service-jars.sh"):
    assert source_path in workflow["on"]["pull_request"]["paths"]

source_tree = fixture / "stacked-source"
(source_tree / "dev-tools/validation").mkdir(parents=True)
(source_tree / "fake-bin").mkdir()
for name in ("build-local-smoke-images.sh", "build-compose-service-jars.sh"):
    shutil.copyfile(root / "dev-tools" / name, source_tree / "dev-tools" / name)
for name in ("collect-gradle-compile-failure.py", "compile-failure-facts.init.gradle"):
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
        "--no-configuration-cache", "--max-workers=1", "--no-parallel",
        "-Dorg.gradle.jvmargs=-Xmx2560m -Dfile.encoding=UTF-8", "-PincludeLoadTesting=false",
        *[f":{service}:bootJar" for service in services],
        "--info", "--console=plain",
    ], args
    for service in services:
        libs = root / "services" / service / "build/libs"
        libs.mkdir(parents=True)
        (libs / "current-boot.jar").write_text("fresh bootJar fixture")
elif kind == "docker":
    assert args[0] == "build", "no registry pull, login, push, or image discovery is allowed"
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
        image = f"ghcr.io/benhook1013/{service}:{merge}"
        assert args == [
            "build", "--build-context", f"repo_root={root}", "--build-arg", f"BASE_IMAGE={base_image}",
            "--file", str(root / "services" / service / "Dockerfile"), "--tag", image,
            str(root / "services" / service / "build/libs"),
        ], args
    images.append(image)
    images_path.write_text(json.dumps(images))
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
env = {
    **os.environ,
    "PATH": str(source_tree / "fake-bin") + os.pathsep + os.environ["PATH"],
    "STACKED_SOURCE_TREE": str(source_tree), "STACKED_MERGE_SHA": merge_sha,
    "STACKED_FEATURE_BASE_SHA": feature_base_sha,
    "GRADLE_USER_HOME": str(source_tree / "empty-gradle-home"),
}
completed = subprocess.run(["bash", str(source_tree / "dev-tools/build-local-smoke-images.sh"), merge_sha],
                           env=env, text=True, capture_output=True)
assert completed.returncode == 0, completed.stdout + completed.stderr
images = json.loads((source_tree / "images.json").read_text())
assert images == [f"ghcr.io/benhook1013/firemud-base:{merge_sha}",
                  *[f"ghcr.io/benhook1013/{service}:{merge_sha}" for service in services]]
commands = [json.loads(line) for line in (source_tree / "commands.jsonl").read_text().splitlines()]
assert [command["kind"] for command in commands] == ["gradle", *(["docker"] * 12)]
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
  SOURCE_RUN_ATTEMPT="$source_run_attempt" \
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

update_fixture() {
  local path="$fixture_dir/$1" filter="$2"
  shift 2
  jq "$@" "$filter" "$path" > "$path.next" && mv "$path.next" "$path"
}

run_validation
for valid_ref in \
  "main" \
  "feature+metadata" \
  "refs/heads/develop" \
  "refs/heads/feature]/test" \
  "refs/heads/feature/@/test" \
  "refs/heads/feature./test" \
  "$head_sha"; do
  update_fixture source-run.json '.path = $path' --arg path ".github/workflows/runtime-images.yml@$valid_ref"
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
  update_fixture source-run.json '.path = $path' --arg path "$invalid_path"
  if run_validation >/dev/null 2>"$fixture_dir/path-error"; then
    echo "publisher accepted unrelated or malformed workflow path: $invalid_path" >&2
    exit 1
  fi
  grep -Fq 'source workflow API path is not the trusted runtime-images workflow' "$fixture_dir/path-error"
done
update_fixture source-run.json '.path = ".github/workflows/runtime-images.yml"'
run_validation
# Both API name representations are valid; display_title remains the exact identity.
update_fixture source-run.json '.name = $title' --arg title "$source_title"
run_validation
for mutation in name display_title; do
  update_fixture source-run.json '.[$field] = "forged"' --arg field "$mutation"
  if run_validation; then
    echo "publisher accepted forged source $mutation" >&2
    exit 1
  fi
  update_fixture source-run.json '.name = "Build Runtime Images" | .display_title = $title' --arg title "$source_title"
done
run_validation
grep -Fxq "IMAGE_TAG=pr-merge-$merge_sha" "$fixture_dir/github-env"
grep -Fxq "PR_RUNTIME_ARTIFACT_DIR=$artifact_dir" "$fixture_dir/github-env"
artifact_name="${artifact_dir##*/}"
for old_name in "pr-runtime-images-pr-merge-${merge_sha}" "pr-runtime-images-pr-merge-${merge_sha}-attempt-1"; do
  mv "$artifact_dir" "$artifact_root/$old_name"
  if run_validation 2>"$fixture_dir/attempt-error"; then
    echo "older artifact directory was accepted for attempt 2: $old_name" >&2
    exit 1
  fi
  grep -Fq 'downloaded artifacts do not contain exactly the expected runtime image artifact' "$fixture_dir/attempt-error"
  mv "$artifact_root/$old_name" "$artifact_dir"
done

provenance="$artifact_dir/pr-runtime-provenance.json"
cp "$provenance" "$fixture_dir/exact-provenance.json"
for invalid_attempt in missing 1 '"2"' 2.0 true; do
  if [[ "$invalid_attempt" == 2.0 ]]; then
    # Python preserves 2.0 as a JSON floating-point token.
    python3 - "$fixture_dir/exact-provenance.json" > "$provenance" <<'PY'
import json
import sys

with open(sys.argv[1], encoding="utf-8") as fixture:
    provenance = json.load(fixture)
provenance["sourceRunAttempt"] = 2.0
json.dump(provenance, sys.stdout)
PY
  else
    jq --arg value "$invalid_attempt" \
      'if $value == "missing" then del(.sourceRunAttempt) else .sourceRunAttempt = ($value | fromjson) end' \
      "$fixture_dir/exact-provenance.json" > "$provenance"
  fi
  if run_validation 2>"$fixture_dir/attempt-error"; then
    echo "archive with invalid attempt was accepted: $invalid_attempt" >&2
    exit 1
  fi
  grep -Eq 'schema contains missing or extra keys|runtime provenance attempt differs' "$fixture_dir/attempt-error"
done
cp "$fixture_dir/exact-provenance.json" "$provenance"
run_validation

run_attempt_fence() {
  PATH="$fake_bin:$PATH" FIXTURE_DIR="$fixture_dir" CURRENT_REPOSITORY="$repository" \
    SOURCE_RUN_ID="$source_run_id" SOURCE_RUN_ATTEMPT="$source_run_attempt" GH_TOKEN='test-token' \
    bash "$fixture_dir/attempt-fence.sh"
}
run_attempt_fence
cp "$fixture_dir/source-run.json" "$fixture_dir/exact-source-run.json"
jq '.run_attempt += 1' "$fixture_dir/exact-source-run.json" > "$fixture_dir/source-run.json"
if run_validation 2>"$fixture_dir/attempt-error"; then
  echo "publisher accepted an attempt superseded before artifact validation" >&2
  exit 1
fi
grep -Fq 'current workflow run attempt differs from the pinned source attempt' "$fixture_dir/attempt-error"
if run_attempt_fence 2>"$fixture_dir/attempt-error"; then
  echo "publisher accepted an attempt superseded after artifact validation" >&2
  exit 1
fi
grep -Fq 'The pinned source attempt is no longer a current completed success' "$fixture_dir/attempt-error"
cp "$fixture_dir/exact-source-run.json" "$fixture_dir/source-run.json"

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

update_fixture pull-request.json '.base.ref = "feature/stack" | .labels = [{"name": "preview:priority"}]'
run_validation
update_fixture pull-request.json '.labels = []'
if run_validation; then
  echo "publisher accepted an unlabelled stacked pull request" >&2
  exit 1
fi

default_branch_sha='eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee'
update_fixture pull-request.json \
  '.base.ref = "develop" | .labels = [{"name": "preview:priority"}] | .base.sha = ("d" * 40)'
update_fixture source-run.json \
  '.event = "repository_dispatch" | .head_sha = $head | .head_branch = "develop"' --arg head "$default_branch_sha"
run_validation repository_dispatch develop "$default_branch_sha"
grep -Fxq "IMAGE_TAG=pr-merge-$merge_sha" "$fixture_dir/github-env"
if [[ -e "$fixture_dir/registry-marker" ]]; then
  echo "typed refresh source validation reached a registry operation" >&2
  exit 1
fi

update_fixture source-run.json '.event = "workflow_dispatch"'
if run_validation repository_dispatch develop "$default_branch_sha"; then
  echo "typed refresh validation accepted a source run with the wrong API event" >&2
  exit 1
fi

update_fixture source-run.json '.event = "pull_request" | .head_sha = $head | .head_branch = "feature/ci"' --arg head "$head_sha"
update_fixture pull-request.json '.base.sha = $base | .merge_commit_sha = ("d" * 40)' --arg base "$base_sha"
if run_validation; then
  echo "stale PR merge was accepted" >&2
  exit 1
fi
update_fixture pull-request.json '.merge_commit_sha = $merge' --arg merge "$merge_sha"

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
    "sourceRunAttempt": 2,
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
    if [[ -z "${PUBLISH_TARGET_MODE:-}" && "$service" == account-service && -f "$PULL_STATE" ]]; then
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
    if [[ "${PUBLISH_POST_PUSH_FAILURE:-}" == verification-pull && "$service" == automation-scripting-service ]]; then
      : > "$FIXTURE_DIR/failed-verification-pull"
      exit 1
    elif [[ "${PUBLISH_TARGET_MODE:-}" == all-existing ]]; then
      printf '%s\n' "$service" >> "$FIXTURE_DIR/verified-services"
      if [[ "${ADVANCE_DURING_PUBLICATION:-}" == final-verification && "$service" == backup-verifier ]]; then
        jq '.run_attempt += 1' "$FIXTURE_DIR/exact-source-run.json" > "$FIXTURE_DIR/source-run.json"
        : > "$FIXTURE_DIR/advance-marker"
      fi
    elif [[ "${PUBLISH_TARGET_MODE:-}" == later-existing && "$service" == social-groups-service ]]; then
      : > "$PULL_STATE"
      if [[ "${ADVANCE_DURING_PUBLICATION:-}" == preflight ]]; then
        jq '.run_attempt += 1' "$FIXTURE_DIR/exact-source-run.json" > "$FIXTURE_DIR/source-run.json"
        : > "$FIXTURE_DIR/advance-marker"
      fi
    elif [[ "$service" == account-service ]]; then
      if [[ "${ADVANCE_DURING_PUBLICATION:-}" == between-tags ]]; then
        jq '.run_attempt += 1' "$FIXTURE_DIR/exact-source-run.json" > "$FIXTURE_DIR/source-run.json"
        : > "$FIXTURE_DIR/advance-marker"
      fi
      : > "$PULL_STATE"
    else
      exit 2
    fi
    ;;
  push)
    if [[ -n "${PUSH_ATTEMPT_LOG:-}" ]]; then
      printf '%s\n' "${2%%:*}" >> "$PUSH_ATTEMPT_LOG"
    fi
    if [[ "${PUBLISH_TARGET_MODE:-}" == later-existing && "$*" == *"automation-scripting-service"* &&
      "${PUBLISH_POST_PUSH_FAILURE:-}" != verification-pull ]]; then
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
if [[ "${*: -1}" == https://ghcr.io/v2/*/tags/list?n=1 ]]; then
  repository="${*: -1}"
  repository="${repository#https://ghcr.io/v2/}"
  repository="${repository%/tags/list?n=1}"
  jq -n --arg name "$repository" '{name:$name,tags:[]}'
  exit 0
fi
if [[ -n "${CURL_STATUS:-}" ]]; then
  printf '%s\n' "$CURL_STATUS"
  exit 0
fi
image_url="${*: -1}"
if [[ "${PUBLISH_POST_PUSH_FAILURE:-}" == manifest-lookup && "$image_url" == *"/automation-scripting-service/manifests/"* &&
  -f "$PUSH_ATTEMPT_LOG" ]] && grep -Fxq 'ghcr.io/benhook1013/automation-scripting-service' "$PUSH_ATTEMPT_LOG"; then
  exit 28
fi
if [[ "${PUBLISH_TARGET_MODE:-}" == all-existing ]]; then
  printf '200\n'
elif [[ "${PUBLISH_TARGET_MODE:-}" == later-existing && "$image_url" == *"/social-groups-service/manifests/"* ]]; then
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
set -euo pipefail
if [[ "${ADVANCE_DURING_PUBLICATION:-}" == retry ]]; then
  jq '.run_attempt += 1' "$FIXTURE_DIR/exact-source-run.json" > "$FIXTURE_DIR/source-run.json"
  : > "$FIXTURE_DIR/advance-marker"
fi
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

publication_custody_env=(
  "CURRENT_REPOSITORY=$repository" "SOURCE_RUN_ID=$source_run_id" "SOURCE_RUN_ATTEMPT=$source_run_attempt"
  "SOURCE_RUN_TITLE=$source_title" SOURCE_RUN_EVENT=pull_request SOURCE_RUN_CONCLUSION=success
  SOURCE_HEAD_BRANCH=feature/ci "SOURCE_HEAD_SHA=$head_sha" "SOURCE_HEAD_REPOSITORY=$repository"
  "SOURCE_RUN_REPOSITORY=$repository" "SOURCE_WORKFLOW_ID=$workflow_id"
  PR_BASE_BRANCH=develop PR_HEAD_BRANCH=feature/ci "RUNNER_TEMP=$fixture_dir"
)

run_publication_fixture() {
  local advance_during_publication="$1"
  cp "$fixture_dir/exact-source-run.json" "$fixture_dir/source-run.json"
  rm -f "$fixture_dir/registry-marker" "$fixture_dir/pull-state" "$fixture_dir/summary" \
    "$fixture_dir/advance-marker" "$fixture_dir/push-attempt-log"
  env "${publication_custody_env[@]}" ADVANCE_DURING_PUBLICATION="$advance_during_publication" PUBLISH_TARGET_MODE=later-existing \
    PR_RUNTIME_ARTIFACT_DIR="$artifact_dir" IMAGE_TAG="pr-merge-$merge_sha" \
    FIXTURE_DIR="$fixture_dir" \
    GHCR_USERNAME='test-user' GHCR_TOKEN='test-token' GITHUB_STEP_SUMMARY="$fixture_dir/summary" \
    PULL_STATE="$fixture_dir/pull-state" REGISTRY_MARKER="$fixture_dir/registry-marker" \
    PUSH_ATTEMPT_LOG="$fixture_dir/push-attempt-log" PATH="$fake_bin:$PATH" bash "$publisher_script"
}

for publication_stage in preflight between-tags retry; do
  if run_publication_fixture "$publication_stage" 2>"$fixture_dir/attempt-error"; then
    echo "publisher accepted an attempt superseded during $publication_stage" >&2
    exit 1
  fi
  grep -Fq 'The pinned source attempt or exact current PR comparison could not be verified before pushing' "$fixture_dir/attempt-error"
  test -e "$fixture_dir/advance-marker"
  case "$publication_stage" in
    preflight)
      test ! -e "$fixture_dir/push-attempt-log"
      test ! -e "$fixture_dir/registry-marker"
      ;;
    between-tags)
      test "$(wc -l < "$fixture_dir/push-attempt-log")" -eq 1
      grep -Fxq 'ghcr.io/benhook1013/account-service' "$fixture_dir/push-attempt-log"
      sed '/Fixed tags not verified available at stop:/,$d' "$fixture_dir/summary" |
        grep -Fx -- "- \`ghcr.io/benhook1013/account-service:pr-merge-$merge_sha\`" >/dev/null
      ;;
    retry)
      test "$(wc -l < "$fixture_dir/push-attempt-log")" -eq 2
      grep -Fxq 'ghcr.io/benhook1013/automation-scripting-service' "$fixture_dir/push-attempt-log"
      ;;
  esac
done

if PUBLISH_PR_CLOSED=true run_publication_fixture unchanged 2>"$fixture_dir/comparison-error"; then
  echo "publisher continued after the current PR closed between tags" >&2
  exit 1
fi
grep -Fq 'source pull request is not the current open pull request' "$fixture_dir/comparison-error"
test "$(wc -l < "$fixture_dir/push-attempt-log")" -eq 1
grep -Fxq 'ghcr.io/benhook1013/account-service' "$fixture_dir/push-attempt-log"
sed '/Fixed tags not verified available at stop:/,$d' "$fixture_dir/summary" |
  grep -Fx -- "- \`ghcr.io/benhook1013/account-service:pr-merge-$merge_sha\`" >/dev/null


if run_publication_fixture unchanged; then
  echo "publisher accepted a failed push in the later-existing-service fixture" >&2
  exit 1
fi
test ! -e "$fixture_dir/advance-marker"
grep -Fxq 'ghcr.io/benhook1013/account-service' "$fixture_dir/push-attempt-log"
test "$(grep -Fxc 'ghcr.io/benhook1013/automation-scripting-service' "$fixture_dir/push-attempt-log")" -eq 3
assert_partial_publication_summary() {
  python3 - "$fixture_dir/summary" "$merge_sha" <<'PY'
import sys
from pathlib import Path

summary = Path(sys.argv[1]).read_text(encoding="utf-8")
verified, unverified = summary.split("Fixed tags not verified available at stop:", 1)
def tag(service):
    return f"`ghcr.io/benhook1013/{service}:pr-merge-{sys.argv[2]}`"

for service in ("account-service", "social-groups-service"):
    assert tag(service) in verified and tag(service) not in unverified, summary
assert tag("automation-scripting-service") in unverified, summary
assert tag("automation-scripting-service") not in verified, summary
PY
}
assert_partial_publication_summary

for post_push_failure in manifest-lookup verification-pull; do
  if PUBLISH_POST_PUSH_FAILURE="$post_push_failure" run_publication_fixture unchanged 2>"$fixture_dir/post-push-error"; then
    echo "publisher accepted unverified post-push state after $post_push_failure" >&2
    exit 1
  fi
  test "$(grep -Fxc 'ghcr.io/benhook1013/automation-scripting-service' "$fixture_dir/push-attempt-log")" -eq 1
  assert_partial_publication_summary
  case "$post_push_failure" in
    manifest-lookup) grep -Fq 'Unable to classify' "$fixture_dir/post-push-error" ;;
    verification-pull)
      test -e "$fixture_dir/failed-verification-pull"
      grep -Fq 'could not be pulled for immutable comparison' "$fixture_dir/post-push-error"
      ;;
  esac
done

for receipt_case in unchanged final-verification comparison-closed; do
  cp "$fixture_dir/exact-source-run.json" "$fixture_dir/source-run.json"
  rm -f "$fixture_dir/registry-marker" "$fixture_dir/advance-marker" "$fixture_dir/verified-services" \
    "$fixture_dir/exact-pr-runtime-publication.json" "$fixture_dir/summary"
  receipt_env=(
    "PATH=$fake_bin:$PATH" "FIXTURE_DIR=$fixture_dir" "GITHUB_REPOSITORY=$repository"
    "${publication_custody_env[@]}"
    "PR_RUNTIME_ARTIFACT_DIR=$artifact_dir" "IMAGE_TAG=pr-merge-$merge_sha"
    "GITHUB_STEP_SUMMARY=$fixture_dir/summary" "RUNNER_TEMP=$fixture_dir"
  )
  env "${receipt_env[@]}" PUBLISH_TARGET_MODE=all-existing ADVANCE_DURING_PUBLICATION="$receipt_case" \
    GHCR_USERNAME=test-user GHCR_TOKEN=test-token PULL_STATE="$fixture_dir/pull-state" \
    REGISTRY_MARKER="$fixture_dir/registry-marker" bash "$publisher_script"
  diff -u "$artifact_dir/pr-runtime-services.txt" "$fixture_dir/verified-services"
  test ! -e "$fixture_dir/registry-marker"
  receipt_status=0
  closed=false
  [[ "$receipt_case" != comparison-closed ]] || closed=true
  env "${receipt_env[@]}" PUBLISH_PR_CLOSED="$closed" PR_NUMBER="$pr_number" BASE_SHA="$base_sha" HEAD_SHA="$head_sha" MERGE_SHA="$merge_sha" \
    SOURCE_WORKFLOW_ID="$workflow_id" SOURCE_ARTIFACT_ID=900 SOURCE_ARTIFACT_DIGEST="sha256:$(printf '%064d' 1)" \
    GITHUB_WORKFLOW_REF="$repository/.github/workflows/publish-pr-runtime-images.yml@refs/heads/develop" \
    GITHUB_RUN_ID=800 GITHUB_RUN_ATTEMPT=1 bash "$fixture_dir/publication-receipt.sh" \
    2>"$fixture_dir/receipt-error" || receipt_status=$?
  if [[ "$receipt_case" == unchanged ]]; then
    [[ "$receipt_status" == 0 ]]
    jq -e --argjson run "$source_run_id" --argjson attempt "$source_run_attempt" --argjson workflow "$workflow_id" \
      '.producerRunId == $run and .producerAttempt == $attempt and
        .producerWorkflowId == $workflow and .producerArtifactId == 900' \
      "$fixture_dir/exact-pr-runtime-publication.json" >/dev/null
  else
    [[ "$receipt_status" == 1 ]]
    if [[ "$receipt_case" == final-verification ]]; then
      test -e "$fixture_dir/advance-marker"
    else
      grep -Fq 'source pull request is not the current open pull request' "$fixture_dir/receipt-error"
    fi
    test ! -e "$fixture_dir/exact-pr-runtime-publication.json"
    grep -Fq 'withholding the publication receipt' "$fixture_dir/receipt-error"
    while IFS= read -r service; do
      grep -Fxq -- "- \`ghcr.io/benhook1013/$service:pr-merge-$merge_sha\`" "$fixture_dir/summary"
    done < "$fixture_dir/verified-services"
  fi
done

cat > "$fixture_dir/gh" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
[[ "$*" == "api repos/benhook1013/FireMUD/git/ref/heads/$HEAD_BRANCH --jq .object.sha" ]] || exit 2
current_sha="$HEAD_SHA"
prior_reads="$(wc -l < "$RUNTIME_HEAD_READ_LOG")"
if [[ "$RUNTIME_HEAD_MODE" == advance && "$prior_reads" -ge 1 ]] ||
   [[ "$RUNTIME_HEAD_MODE" == advance-before-latest && "$prior_reads" -ge 2 ]]; then
  alias_name=develop
  [[ "$RUNTIME_HEAD_MODE" != advance-before-latest ]] || alias_name=latest
  grep -Fxq "benhook1013/account-service/manifests/$alias_name" "$RUNTIME_MANIFEST_LOG"
  if [[ "$RUNTIME_TARGET_MODE" == alias-different ]]; then
    grep -Fxq "ghcr.io/benhook1013/account-service:$alias_name" "$RUNTIME_INSPECT_LOG"
  fi
  current_sha='bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb'
  : > "$RUNTIME_HEAD_MOVED_MARKER"
fi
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
    assert len(set(inventory.values())) == len(services) == 11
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
expected = []
retained = json.loads(retained)
for service, digest in json.loads(digests).items():
    repository = f"ghcr.io/benhook1013/{service}"
    tags = [] if service in retained else [head]
    tags.append(branch)
    if branch == "develop":
        tags.append("latest")
    expected += [f"buildx imagetools create --prefer-index=false --tag {repository}:{tag} {repository}@{digest}" for tag in tags]
assert Path(writes).read_text().splitlines() == expected
PY_ALIASES
}
expected_account='ghcr.io/benhook1013/account-service'
expected_create='buildx imagetools create --prefer-index=false --tag'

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
assert Counter((root / "runtime-token-log").read_text().splitlines()) == Counter(
    f"scope=repository:{path}:pull" for path in paths
)
assert Counter((root / "runtime-manifest-log").read_text().splitlines()) == Counter(
    f"{path}/manifests/{tag}" for path in paths for tag in [head, head, "develop", "latest"]
)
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

# Admit A at the first promotion read, allow its immutable tag, then observe B
# at the fence immediately before develop/latest. The sink logs even refused
# alias attempts, so its safety guard cannot hide a missing production fence.
rm -f "$fixture_dir/runtime-registry-marker"
movement_status=0
run_runtime missing advance >"$fixture_dir/runtime-head-movement.output" \
  2>"$fixture_dir/runtime-head-movement.error" || movement_status=$?
if [[ "$movement_status" -ne 1 || ! -f "$fixture_dir/runtime-head-moved" ]]; then
  echo "runtime publisher did not reject observed A-to-B branch movement at its publication fence" >&2
  exit 1
fi
grep -Fq "Refusing canonical runtime publication: develop moved from ${head_sha} to ${base_sha}." \
  "$fixture_dir/runtime-head-movement.error"
if [[ "$(cat "$fixture_dir/runtime-head-reads")" != "${head_sha}"$'\n'"${base_sha}" ]]; then
  echo "runtime branch movement fixture must expose A first and B before mutable alias promotion" >&2
  exit 1
fi
if [[ ! -f "$fixture_dir/runtime-registry-marker" || \
      "$(cat "$fixture_dir/runtime-registry-marker")" != "$expected_create ${expected_account}:${head_sha} ${expected_account}@${candidate_digest}" ]]; then
  echo "runtime publisher must permit only the immutable A tag before rejecting movement, never develop/latest after it" >&2
  exit 1
fi

# An existing alias with a different digest requires the same post-read branch check.
rm -f "$fixture_dir/runtime-registry-marker"
movement_status=0
run_runtime alias-different advance >"$fixture_dir/runtime-head-movement.output" \
  2>"$fixture_dir/runtime-head-movement.error" || movement_status=$?
[[ "$movement_status" -eq 1 && -f "$fixture_dir/runtime-head-moved" ]]
grep -Fq "Refusing canonical runtime publication: develop moved from ${head_sha} to ${base_sha}." \
  "$fixture_dir/runtime-head-movement.error"
[[ "$(cat "$fixture_dir/runtime-registry-marker")" == "$expected_create ${expected_account}:${head_sha} ${expected_account}@${candidate_digest}" ]]

# A third-read movement must independently fence the latest alias.
rm -f "$fixture_dir/runtime-registry-marker"
movement_status=0
run_runtime missing advance-before-latest >"$fixture_dir/runtime-head-movement.output" \
  2>"$fixture_dir/runtime-head-movement.error" || movement_status=$?
[[ "$movement_status" -eq 1 && -f "$fixture_dir/runtime-head-moved" ]]
grep -Fq "Refusing canonical runtime publication: develop moved from ${head_sha} to ${base_sha}." \
  "$fixture_dir/runtime-head-movement.error"
[[ "$(cat "$fixture_dir/runtime-head-reads")" == "${head_sha}"$'\n'"${head_sha}"$'\n'"${base_sha}" ]]
[[ "$(cat "$fixture_dir/runtime-registry-marker")" == "$expected_create ${expected_account}:${head_sha} ${expected_account}@${candidate_digest}"$'\n'"$expected_create ${expected_account}:develop ${expected_account}@${candidate_digest}" ]]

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

echo 'PR runtime image publication contract checks passed (live GitHub and registry operations are not run)'
