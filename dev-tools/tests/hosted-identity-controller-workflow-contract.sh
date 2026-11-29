#!/usr/bin/env bash
# shellcheck disable=SC2030,SC2031 # PATH overrides are deliberately confined to fixture subprocesses.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

for required_command in helm jq kubectl node openssl python3; do
  if ! command -v "$required_command" >/dev/null 2>&1; then
    echo "Missing required command: $required_command" >&2
    exit 1
  fi
done

trusted="$ROOT_DIR/.github/workflows/hosted-identity-request.yml"
preview="$ROOT_DIR/.github/workflows/preview.yml"
preview_reconciler="$ROOT_DIR/.github/workflows/preview-reconciler.yml"
dev_demo="$ROOT_DIR/.github/workflows/dev-demo.yml"
runtime="$ROOT_DIR/.github/workflows/runtime-images.yml"
publisher="$ROOT_DIR/.github/workflows/publish-pr-runtime-images.yml"
kubeconfig_action="$ROOT_DIR/.github/actions/write-kubeconfig/action.yml"
helm_action="$ROOT_DIR/.github/actions/setup-helm/action.yml"
workflow_tool_authority="$ROOT_DIR/config/workflow-tool-versions.env"
janitor="$ROOT_DIR/.github/workflows/preview-janitor.yml"
build_gradle="$ROOT_DIR/build.gradle.kts"
controller_build_gradle="$ROOT_DIR/services/hosted-environment-identity-controller/build.gradle.kts"
controller_dockerfile="$ROOT_DIR/services/hosted-environment-identity-controller/Dockerfile"
bootstrap="$ROOT_DIR/dev-tools/hosted/controller/bootstrap-hosted-identity-controller.sh"
controller_smoke="$ROOT_DIR/dev-tools/hosted/controller/smoke-paused-controller-image.sh"
waiter="$ROOT_DIR/dev-tools/hosted/preview/wait-for-hosted-identity.sh"
mode_resolver="$ROOT_DIR/dev-tools/hosted/shared/resolve-certificate-identity-mode.py"
mode_action="$ROOT_DIR/.github/actions/resolve-certificate-identity-mode/action.yml"
artifact_action="$ROOT_DIR/.github/actions/download-validated-preview-artifact/action.yml"
requester="$ROOT_DIR/dev-tools/hosted/shared/request-hosted-identity.sh"
artifact_validator="$ROOT_DIR/dev-tools/hosted/preview/validate-preview-artifact.py"
telnet_port_resolver="$ROOT_DIR/dev-tools/hosted/preview/resolve-preview-telnet-port.sh"
render_preview_values="$ROOT_DIR/dev-tools/hosted/preview/render-preview-values.py"
preview_annotator="$ROOT_DIR/dev-tools/hosted/preview/annotate-preview-namespace.sh"
runtime_rollout_waiter="$ROOT_DIR/dev-tools/hosted/shared/wait-for-hosted-runtime-rollouts.sh"
credential_source="$ROOT_DIR/dev-tools/hosted/preview/provision-runtime-credentials.sh"
push_verified_image="$ROOT_DIR/dev-tools/hosted/shared/push-verified-image.sh"
runner_label_validator="$ROOT_DIR/dev-tools/tests/preview_runner_labels.py"

python3 "$runner_label_validator" --self-test
python3 "$runner_label_validator" "$trusted" "$preview_reconciler" "$janitor"
python3 - "$ROOT_DIR/dev-tools/hosted/preview/revalidate-preview-source-binding.sh" <<'PY_SOURCE_FENCE'
import sys
from pathlib import Path

source = Path(sys.argv[1]).read_text(encoding="utf-8")
comparison = source.index('merge_commit_json="$(gh api')
attempt_fence = source.index('require_current_run_attempt "$6" "$7"')
comparison_after_attempt = source.index(
    'bash "${BASH_SOURCE[0]}"', attempt_fence
)
final_attempt_fence = source.index('require_current_run_attempt "$6" "$7"', comparison_after_attempt)
assert comparison < attempt_fence < comparison_after_attempt < final_attempt_fence
PY_SOURCE_FENCE
python3 - "$preview_reconciler" "$janitor" <<'PY'
import sys
from pathlib import Path

import yaml

for workflow_path in map(Path, sys.argv[1:]):
    workflow = yaml.safe_load(workflow_path.read_text(encoding="utf-8"))
    checkouts = [
        step
        for job in workflow["jobs"].values()
        for step in (job.get("steps") or [])
        if isinstance(step, dict) and step.get("uses", "").startswith("actions/checkout@")
    ]
    if len(checkouts) != 1 or checkouts[0].get("with", {}).get("persist-credentials") is not False:
        raise SystemExit(f"{workflow_path.name} preview checkout must disable persisted credentials")
PY

contains() {
  grep -Fq -- "$2" "$1" || {
    echo "$1 must contain: $2" >&2
    exit 1
  }
}

contains "$runtime" 'services/**'
# shellcheck disable=SC2016 # These assertions intentionally match literal publisher shell.
contains "$publisher" 'source_image_id="$(docker image inspect --format'
# shellcheck disable=SC2016 # This assertion intentionally matches literal publisher shell.
contains "$publisher" 'Required source artifact image for $service has no inspectable image ID: $image.'
contains "$build_gradle" '"buildHostedEnvironmentIdentityControllerImage"'
python3 - "$build_gradle" <<'PY'
import sys
from pathlib import Path

build_gradle = Path(sys.argv[1]).read_text(encoding="utf-8")
aggregate_start = build_gradle.index('tasks.register("buildDockerImages")')
aggregate_end = build_gradle.index(
    'tasks.register("buildHostedEnvironmentIdentityControllerImage")'
)
aggregate = build_gradle[aggregate_start:aggregate_end]
assert '"buildHostedEnvironmentIdentityControllerImage"' in aggregate
assert ':hosted-environment-identity-controller:bootBuildImage' not in aggregate
PY
contains "$controller_build_gradle" 'archiveFileName.set("hosted-environment-identity-controller.jar")'
contains "$controller_dockerfile" 'COPY --chown=firemud:firemud --chmod=644 hosted-environment-identity-controller.jar app.jar'
if grep -Fq -- '*.jar' "$controller_dockerfile"; then
  echo "$controller_dockerfile must copy only the canonical controller artifact" >&2
  exit 1
fi
python3 - "$runtime" "$publisher" <<'PY'
import json
import re
import subprocess
import sys
from pathlib import Path

import yaml

runtime_source = Path(sys.argv[1]).read_text(encoding="utf-8")
workflow = yaml.safe_load(runtime_source)
publisher_workflow = yaml.safe_load(Path(sys.argv[2]).read_text(encoding="utf-8"))


def has_immutable_action_pin(step, action):
    return isinstance(step, dict) and re.fullmatch(
        rf"{re.escape(action)}@[0-9a-f]{{40}}", step.get("uses", "")
    ) is not None


def assert_immutable_action_pin(step, action):
    uses = step.get("uses", "") if isinstance(step, dict) else ""
    assert has_immutable_action_pin(step, action), uses


def fixture_has_target_pin(target_uses, earlier_uses=None):
    steps = []
    if earlier_uses is not None:
        steps.append({"name": "target", "uses": earlier_uses})
    steps.append({"name": "target", "uses": target_uses})
    fixture = yaml.safe_load("jobs:\n  contract:\n    steps:\n" + "".join(
        f"      - name: {step['name']}\n        uses: {step['uses']}\n"
        for step in steps
    ))
    steps_by_name = {
        step.get("name"): step
        for step in fixture["jobs"]["contract"]["steps"]
        if isinstance(step, dict)
    }
    return has_immutable_action_pin(
        steps_by_name["target"], "docker/setup-buildx-action"
    )


changed_pin = "docker/setup-buildx-action@" + "a" * 40
assert fixture_has_target_pin(changed_pin)
assert fixture_has_target_pin(f'"{changed_pin}"')
assert fixture_has_target_pin(f"{changed_pin} # v3.11.0")
for invalid_uses in (
    "docker/setup-buildx-action@v3",
    "docker/setup-buildx-action@" + "a" * 39,
    "docker/other-action@" + "a" * 40,
):
    assert not fixture_has_target_pin(invalid_uses), invalid_uses
assert not fixture_has_target_pin("docker/setup-buildx-action@v3", changed_pin)
assert fixture_has_target_pin(changed_pin, "docker/setup-buildx-action@v3")


for job in workflow["jobs"].values():
    for step in job.get("steps") or []:
        uses = step.get("uses", "")
        for action in ("actions/checkout", "docker/login-action"):
            if uses.startswith(f"{action}@"):
                assert_immutable_action_pin(step, action)

pull_request = workflow[True]["pull_request"]
assert "dev-tools/smoke/**" in pull_request["paths"]
for required_path in (
    ".github/actions/setup-python/**",
    ".python-version",
    "config/python/smoke-requirements.txt",
    "config/python/smoke-requirements.in",
    "services/**",
):
    assert required_path in pull_request["paths"], required_path
image_meta = workflow["jobs"]["image-meta"]
assert image_meta["outputs"]["runtime_smoke_required"] == (
    "${{ steps.smoke_scope.outputs.runtime_smoke_required }}"
)
assert image_meta["outputs"]["controller_smoke_required"] == (
    "${{ steps.smoke_scope.outputs.controller_smoke_required }}"
)
assert image_meta["permissions"]["pull-requests"] == "read"
smoke_scope = next(
    step
    for step in image_meta["steps"]
    if step.get("name") == "Detect PR smoke scopes"
)
assert smoke_scope["id"] == "smoke_scope"
smoke_scope_script = smoke_scope["with"]["script"]
for required in (
    "let runtimeSmokeRequired = true;",
    "let controllerSmokeRequired = true;",
    "github.rest.pulls.listFiles",
    "const pull = context.payload.pull_request",
    "expectedFileCount = pull.changed_files",
    "VERIFIED_BASE_SHA",
    "VERIFIED_MERGE_SHA",
    "GET /repos/{owner}/{repo}/compare/{basehead}",
    "file.previous_filename",
    "services/hosted-environment-identity-controller/",
    "docker/base.Dockerfile",
    "dev-tools/hosted/controller/smoke-paused-controller-image.sh",
    ".github/workflows/runtime-images.yml",
    ".python-version",
    "config/python/smoke-requirements.txt",
    "config/python/smoke-requirements.in",
    "PR smoke scope detection was incomplete; running both local smokes.",
    "PR smoke scope detection failed; running both local smokes:",
    'core.setOutput("runtime_smoke_required", String(runtimeSmokeRequired))',
    'core.setOutput("controller_smoke_required", String(controllerSmokeRequired))',
    "workflowToolAuthorityPath",
    "authorityChanged",
    "nonAuthorityPaths",
):
    assert required in smoke_scope_script, required
for obsolete in (
    "github.rest.repos.getContent",
    "knownWorkflowToolKeys",
    "veleroAuthorityChanged",
    "Workflow tool authority comparison was incomplete; running full-stack smoke:",
):
    assert obsolete not in smoke_scope_script, obsolete

runtime_prefixes_script = smoke_scope_script[
    smoke_scope_script.index("const runtimePrefixes"):
    smoke_scope_script.index("const runtimeFiles")
]
assert not re.search(r'"services/[^"]+/"', runtime_prefixes_script)
assert "dev-tools/smoke/" in runtime_prefixes_script
assert ".github/actions/setup-python/" in runtime_prefixes_script
runtime_scope_predicate = smoke_scope_script[
    smoke_scope_script.index("runtimeSmokeRequired = nonAuthorityPaths.some"):
    smoke_scope_script.index("controllerSmokeRequired = paths.some")
]
normalized_runtime_scope_predicate = "".join(runtime_scope_predicate.split())
assert 'path.startsWith("services/")' in normalized_runtime_scope_predicate
assert (
    '!path.startsWith("services/hosted-environment-identity-controller/")'
    in normalized_runtime_scope_predicate
)

controller_scope_script = smoke_scope_script[
    smoke_scope_script.index("const controllerPrefixes"):
    smoke_scope_script.index("runtimeSmokeRequired = nonAuthorityPaths.some")
]
assert "services/hosted-environment-identity-controller/" in controller_scope_script

assert smoke_scope["env"] == {
    "VERIFIED_BASE_SHA": "${{ steps.meta.outputs.base_sha }}",
    "VERIFIED_MERGE_SHA": "${{ steps.meta.outputs.merge_sha }}",
}

def run_scope(changed_paths, *, changed_file_count=None,
              event_name="pull_request", exact_comparison=True):
    node_source = """
const scopeScript = %s;
const changedFiles = %s;
const apiCalls = [];
const warnings = [];
const outputs = {};
const eventName = %s;
const exactComparison = %s;
const base = "a".repeat(40);
const merge = "c".repeat(40);
process.env.VERIFIED_BASE_SHA = base;
process.env.VERIFIED_MERGE_SHA = merge;
const github = {
  paginate: async () => {
    if (eventName !== "pull_request") throw new Error("dispatch read mutable PR files");
    return changedFiles;
  },
  request: async (route, params) => {
    apiCalls.push([route, params.basehead, params.page, params.per_page]);
    return { data: {
      base_commit: { sha: base },
      merge_base_commit: { sha: exactComparison ? base : "d".repeat(40) },
      status: "ahead",
      files: changedFiles,
    } };
  },
  rest: {
    pulls: { listFiles: async () => undefined },
    repos: {},
  },
};
const context = {
  eventName,
  repo: { owner: "base-owner", repo: "base-repo" },
  payload: {
    repository: { full_name: "base-owner/base-repo" },
    pull_request: {
      number: 2786,
      changed_files: %s,
      base: { sha: "a".repeat(40) },
      head: { sha: "b".repeat(40), repo: { full_name: "fork-owner/fork-repo" } },
    },
  },
};
const core = {
  warning: (message) => warnings.push(message),
  setOutput: (name, value) => { outputs[name] = value; },
};
const runner = new Function(
  "github",
  "context",
  "core",
  "return (async () => {\\n" + scopeScript + "\\n})()"
);
await runner(github, context, core);
process.stdout.write(JSON.stringify({ outputs, warnings, apiCalls }));
""" % (
        json.dumps(smoke_scope_script),
        json.dumps([{"filename": path} for path in changed_paths]),
        json.dumps(event_name),
        json.dumps(exact_comparison),
        json.dumps(
            len(changed_paths)
            if changed_file_count is None
            else changed_file_count
        ),
    )
    result = subprocess.run(
        ["node", "--input-type=module", "-e", node_source],
        check=False,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    assert result.returncode == 0, result
    return json.loads(result.stdout)


authority_path = "config/workflow-tool-versions.env"
authority_change = run_scope([authority_path])
assert authority_change["outputs"] == {
    "runtime_smoke_required": "true",
    "controller_smoke_required": "false",
}
assert authority_change["apiCalls"] == []

incomplete_file_list = run_scope([authority_path], changed_file_count=2)
assert incomplete_file_list["outputs"] == {
    "runtime_smoke_required": "true",
    "controller_smoke_required": "true",
}

dispatch_scope = run_scope([authority_path], changed_file_count=2,
                           event_name="repository_dispatch")
assert dispatch_scope["outputs"] == authority_change["outputs"]
assert dispatch_scope["apiCalls"] == [
    ["GET /repos/{owner}/{repo}/compare/{basehead}", f"{'a' * 40}...{'c' * 40}", 1, 1],
]
wrong_dispatch_scope = run_scope([authority_path], event_name="repository_dispatch",
                                 exact_comparison=False)
assert wrong_dispatch_scope["outputs"] == incomplete_file_list["outputs"]
assert wrong_dispatch_scope["apiCalls"] == dispatch_scope["apiCalls"]

assert run_scope(["services/account-service/src/Example.java"])["outputs"] == {
    "runtime_smoke_required": "true",
    "controller_smoke_required": "false",
}
assert run_scope([
    "services/hosted-environment-identity-controller/src/Example.java"
])["outputs"] == {
    "runtime_smoke_required": "false",
    "controller_smoke_required": "true",
}

runtime_job = workflow["jobs"]["pr-local-smoke"]
assert "needs.image-meta.outputs.runtime_smoke_required" not in runtime_job["if"]
runtime_steps = runtime_job["steps"]
runtime_steps_by_name = {
    step.get("name"): step for step in runtime_steps if isinstance(step, dict)
}
export_step = runtime_steps_by_name["Export fixed-tag preview image artifact"]
upload_step = runtime_steps_by_name["Upload preview image artifact"]
build_runtime_step = runtime_steps_by_name["Build local PR runtime images"]
setup_smoke_python_step = runtime_steps_by_name["Set up canonical Python"]
run_smoke_step = runtime_steps_by_name["Run credential-free full-stack smoke"]
dump_logs_step = runtime_steps_by_name["Dump Docker Compose logs on failure"]
stop_smoke_step = runtime_steps_by_name["Stop smoke stack"]
assert "Build controller image for credential-free local validation" not in runtime_steps_by_name
assert "Smoke controller image entrypoint and paused health" not in runtime_steps_by_name
assert "if" not in build_runtime_step
# A passed job under the bounded PLAY exception must not export images.
# Gate publication on the native smoke outcome, never its continued conclusion.
artifact_gate = (
    "${{ success() && (needs.image-meta.outputs.runtime_smoke_required == 'false' "
    "|| steps.runtime-smoke.outcome == 'success') }}"
)
assert export_step["if"] == artifact_gate
assert upload_step["if"] == artifact_gate
assert runtime_steps_by_name["Summarize secure PR runtime artifact"]["if"] == artifact_gate
assert upload_step["id"] == "runtime-artifact"
assert runtime_job["outputs"]["publishable"] == (
    "${{ steps.runtime-artifact.outcome == 'success' }}"
)
assert run_smoke_step["id"] == "runtime-smoke"
assert run_smoke_step["continue-on-error"] is True
assert run_smoke_step["env"]["FIREMUD_SMOKE_ADMISSION_QUALIFICATION"] == "held"
smoke_gate = "${{ needs.image-meta.outputs.runtime_smoke_required == 'true' }}"
assert setup_smoke_python_step["if"] == smoke_gate
assert setup_smoke_python_step["uses"] == "./.github/actions/setup-python"
assert setup_smoke_python_step["with"] == {"requirements": "smoke"}
assert run_smoke_step["if"] == smoke_gate
assert dump_logs_step["if"] == (
    "${{ always() && steps.runtime-smoke.outcome == 'failure' && "
    "needs.image-meta.outputs.runtime_smoke_required == 'true' "
    "&& steps.minio-source.outputs.server_image_id != '' "
    "&& steps.minio-source.outputs.client_image_id != '' }}"
)
assert stop_smoke_step["if"] == (
    "${{ always() && needs.image-meta.outputs.runtime_smoke_required == 'true' "
    "&& steps.minio-source.outputs.server_image_id != '' "
    "&& steps.minio-source.outputs.client_image_id != '' }}"
)

assert stop_smoke_step["id"] == "runtime-cleanup"
exception_step = runtime_steps_by_name[
    "Known canonical transition PLAY failure with successful authenticated cleanup"
]
assert exception_step["id"] == "canonical-play-transition"
for condition in (
    "always()",
    "github.repository == 'benhook1013/FireMUD'",
    "contains(github.event.pull_request.labels.*.name, 'canonical-play-transition')",
    "needs.image-meta.outputs.runtime_smoke_required == 'true'",
    "steps.runtime-smoke.outcome == 'failure'",
    "steps.runtime-smoke.outputs.known_play_failure == 'direct-backend-play-entitlement-unavailable-after-login'",
    "steps.runtime-cleanup.outcome == 'success'",
):
    assert condition in exception_step["if"], condition
guard = runtime_steps_by_name["Require successful runtime smoke and authenticated cleanup"]
assert guard["if"] == "${{ always() }}"
assert guard["env"] == {
    "RUNTIME_SMOKE_REQUIRED": "${{ needs.image-meta.outputs.runtime_smoke_required }}",
    "RUNTIME_SMOKE_OUTCOME": "${{ steps.runtime-smoke.outcome }}",
    "RUNTIME_CLEANUP_OUTCOME": "${{ steps.runtime-cleanup.outcome }}",
    "KNOWN_PLAY_EXCEPTION_OUTCOME": "${{ steps.canonical-play-transition.outcome }}",
}
# Executed success/failure, skipped, cancelled and malformed-outcome guard cases
# are exercised by pr-required-gate-context-contract.sh.
assert "needs.pr-local-smoke.outputs.publishable == 'true'" in (
    workflow["jobs"]["dispatch-pr-runtime-publication"]["if"]
)

controller_job = workflow["jobs"]["pr-controller-smoke"]
assert controller_job["needs"] == ["image-meta"]
assert controller_job["cache-mode"] == "read"
assert "needs.image-meta.outputs.controller_smoke_required == 'true'" in (
    controller_job["if"]
)
assert controller_job["permissions"] == {"contents": "read", "pull-requests": "read"}
assert controller_job["env"]["BASE_IMAGE"] == "${{ needs.image-meta.outputs.base_image }}"
assert controller_job["env"]["CONTROLLER_IMAGE"] == (
    "firemud-hosted-identity-controller-local:"
    "${{ needs.image-meta.outputs.image_tag }}"
)
controller_steps = controller_job["steps"]
controller_steps_by_name = {
    step.get("name"): step for step in controller_steps if isinstance(step, dict)
}
controller_checkout = controller_steps_by_name["Checkout PR merge"]
assert controller_checkout["with"]["persist-credentials"] is False
buildx_step = controller_steps_by_name["Set up Docker Buildx"]
base_step = controller_steps_by_name["Build exact local runtime base image"]
build_step = controller_steps_by_name[
    "Build controller image for credential-free local validation"
]
smoke_step = controller_steps_by_name["Smoke controller image entrypoint and paused health"]
assert controller_steps.index(buildx_step) < controller_steps.index(base_step)
assert controller_steps.index(base_step) < controller_steps.index(build_step) < controller_steps.index(smoke_step)
assert_immutable_action_pin(buildx_step, "docker/setup-buildx-action")
assert_immutable_action_pin(base_step, "docker/build-push-action")
assert base_step["with"] == {
    "context": ".",
    "file": "docker/base.Dockerfile",
    "push": False,
    "load": True,
    "tags": "${{ env.BASE_IMAGE }}",
    "cache-from": "type=gha,scope=pr-controller-smoke",
}
assert "docker/login-action@" not in str(controller_job)
assert "GITHUB_TOKEN" not in str(controller_job)
assert '--build-arg BASE_IMAGE="$BASE_IMAGE"' in build_step["run"]
smoke_run = smoke_step["run"]
assert smoke_run == (
    "set -euo pipefail\n"
    "bash ./dev-tools/hosted/controller/smoke-paused-controller-image.sh "
    '"$CONTROLLER_IMAGE" >/dev/null\n'
)
assert "actions/upload-artifact@" not in str(controller_job)
export_run = export_step["run"]
assert "hosted-environment-identity-controller" not in export_run
assert "account-service" in export_run
assert 'service_manifest=/tmp/pr-runtime-services.txt' in export_run
assert 'printf \'%s\\n\' "$service" >> "$service_manifest"' in export_run
assert '/tmp/pr-runtime-services.txt' in upload_step["with"]["path"]

runtime_services_match = re.search(
    r"for service in \\\n(?P<services>(?:\s+[a-z0-9-]+ \\\n)*\s+[a-z0-9-]+); do",
    export_run,
)
assert runtime_services_match, "runtime artifact service allowlist is not parseable"
runtime_services = [
    line.removesuffix(" \\").strip()
    for line in runtime_services_match.group("services").splitlines()
]
assert "hosted-environment-identity-controller" not in runtime_services
publisher_steps = publisher_workflow["jobs"]["publish"]["steps"]
publisher_run = next(
    step["run"]
    for step in publisher_steps
    if step.get("name") == "Publish fixed PR image tags"
)
assert 'services=()' in publisher_run
assert not re.search(
    r"^\s*services=\(\n(?P<services>(?:\s+[a-z0-9-]+\n)+)\s*\)$",
    publisher_run,
    re.MULTILINE,
)
assert 'docker image ls --format' not in publisher_run
PY

# shellcheck disable=SC2016 # These assertions intentionally match literal helper shell.
for required in \
  'readonly timeout_seconds="${FIREMUD_CONTROLLER_SMOKE_TIMEOUT_SECONDS:-300}"' \
  'container_name="hosted-identity-controller-smoke-${GITHUB_RUN_ID:-local}-${GITHUB_RUN_ATTEMPT:-0}-$$-${RANDOM}"' \
  'trap cleanup EXIT' \
  'docker run --detach' \
  '--env FIREMUD_HOSTED_IDENTITY_ACTIVATION_MODE=paused' \
  'deadline=$((SECONDS + timeout_seconds))' \
  'while ((SECONDS < deadline)); do' \
  "docker inspect --format '{{.State.Running}}'" \
  'request_timeout=$((deadline - SECONDS))' \
  '((request_timeout <= 5)) || request_timeout=5' \
  '--connect-timeout 2 --max-time "$request_timeout"' \
  'http://127.0.0.1:8081/actuator/health/liveness' \
  'jq -e '\''.status == "UP"'\'' <<<"$health"' \
  'docker logs "$container_name" >&2 || true' \
  'docker rm --force "$container_name"' \
  "docker inspect --format '{{.Image}}'"; do
  contains "$controller_smoke" "$required"
done
for forbidden in GITHUB_TOKEN GHCR 'docker login' 'docker push' kubectl KUBECONFIG; do
  if grep -Fq -- "$forbidden" "$controller_smoke"; then
    echo "$controller_smoke must remain credential-free: $forbidden" >&2
    exit 1
  fi
done

nested_status_health='{"components":{"controller":{"status":"UP"}}}'
if jq -e '.status == "UP"' <<<"$nested_status_health" >/dev/null 2>&1; then
  echo "controller health proof accepted a nested-only UP status" >&2
  exit 1
fi
jq -e '.status == "UP"' <<<'{"status":"UP","components":{"controller":{"status":"DOWN"}}}' \
  >/dev/null

# The shared kubeconfig action is the only workflow credential-file writer.
# shellcheck disable=SC2016 # These assertions intentionally match literal action source.
for required in \
  'description: Write a validated kubeconfig to a private runner file and write KUBECONFIG to GITHUB_ENV by default' \
  'export-to-github-env:' \
  "default: 'true'" \
  'using: composite' \
  'EXPORT_TO_GITHUB_ENV: ${{ inputs.export-to-github-env }}' \
  'umask 077' \
  '[[ -n "$KUBECONFIG_CONTENT" ]]' \
  'command -v kubectl >/dev/null 2>&1 || {' \
  '[[ "$EXPORT_TO_GITHUB_ENV" == true || "$EXPORT_TO_GITHUB_ENV" == false ]] || {' \
  'mkdir -p -- "$destination_directory"' \
  'temporary_path="$(mktemp -- "$destination_directory/.${destination_name}.XXXXXX")"' \
  'trap cleanup EXIT' \
  'kubectl --kubeconfig "$temporary_path" config view --minify >/dev/null' \
  'mv -fT -- "$temporary_path" "$KUBECONFIG_PATH"'; do
  contains "$kubeconfig_action" "$required"
done
# shellcheck disable=SC2016 # These assertions intentionally match literal action source.
for required in \
  'using: composite' \
  'uses: ./.github/actions/load-workflow-tool-versions' \
  'id: versions' \
  'uses: actions/cache@' \
  'path: ${{ runner.temp }}/firemud-helm/v${{ steps.versions.outputs.helm-version }}/helm.tar.gz' \
  'key: firemud-helm-${{ runner.os }}-${{ runner.arch }}-v${{ steps.versions.outputs.helm-version }}' \
  'HELM_VERSION: v${{ steps.versions.outputs.helm-version }}' \
  'RUNNER_OS' \
  'RUNNER_ARCH' \
  'RUNNER_TEMP' \
  'helm_root="${RUNNER_TEMP:?}/firemud-helm/${helm_version}"' \
  'https://get.helm.sh/${expected_archive_name}.sha256sum' \
  'verify-publisher-checksum.sh' \
  'manifest "$checksum_path"' \
  '[[ ! -f "$archive_path" ]]' \
  'temporary_archive="$(mktemp -- "${helm_root}/helm.tar.gz.XXXXXX")"' \
  'mv -fT -- "$temporary_archive" "$archive_path"' \
  'curl -fsSL --retry 3 --retry-delay 2 --retry-max-time 30' \
  'echo "$install_dir" >> "$GITHUB_PATH"' \
  'version --template' \
  'Helm version mismatch' \
  'Expected ${helm_version}, but the installed Helm binary reported ${reported_version}.'; do
  contains "$helm_action" "$required"
done
contains "$workflow_tool_authority" 'HELM_VERSION='
if grep -Fq 'HELM_LINUX_AMD64_SHA256=' "$workflow_tool_authority"; then
  echo "$workflow_tool_authority must not retain a repository-frozen Helm checksum" >&2
  exit 1
fi
if [[ "$(grep -Fc 'verify-publisher-checksum.sh' "$helm_action")" -lt 3 ]]; then
  echo "$helm_action must verify both restored and downloaded Helm archives" >&2
  exit 1
fi
# shellcheck disable=SC2016 # These assertions intentionally match literal shell source.
for forbidden in \
  'if command -v helm' \
  'installed_helm="$(command -v helm)"' \
  'Using already-installed Helm'; do
  if grep -Fq -- "$forbidden" "$helm_action"; then
    echo "$helm_action must not reuse an arbitrary PATH Helm binary: $forbidden" >&2
    exit 1
  fi
done
if grep -Fq -- '--retry-all-errors' "$helm_action"; then
  echo "$helm_action must not retry non-transient curl failures" >&2
  exit 1
fi
python3 - "$helm_action" <<'PY'
import os
import re
import subprocess
import sys

import yaml

with open(sys.argv[1], encoding="utf-8") as action_file:
    action = yaml.safe_load(action_file)

steps = action["runs"]["steps"]
step_by_name = {step["name"]: step for step in steps}
validation = step_by_name["Validate supported runner"]
restore = step_by_name["Restore pinned Helm archive"]
install = step_by_name["Install pinned Helm"]
assert steps.index(validation) < steps.index(restore) < steps.index(install)
assert re.fullmatch(r"actions/cache@[0-9a-f]{40}", restore.get("uses", "")), restore

validation_run = validation["run"]
for runner_os, runner_arch, expected_returncode in (
    ("Linux", "X64", 0),
    ("Windows", "X64", 1),
    ("Linux", "ARM64", 1),
):
    environment = os.environ.copy()
    environment.update(RUNNER_OS=runner_os, RUNNER_ARCH=runner_arch)
    result = subprocess.run(
        ["bash", "-c", validation_run],
        check=False,
        env=environment,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    assert result.returncode == expected_returncode, (runner_os, runner_arch, result)

install_run = install["run"]
remove_index = install_run.index('rm -rf -- "$extraction_dir"')
recreate_index = install_run.index('mkdir -p -- "$extraction_dir"')
extract_index = install_run.index(
    'tar -xzf "$archive_path" -C "$extraction_dir" -- linux-amd64/helm'
)
install_index = install_run.index(
    'install -m 0755 "$extraction_dir/linux-amd64/helm" "$install_dir/helm"'
)
assert remove_index < recreate_index < extract_index < install_index
assert 'tar -xzf "$archive_path" -C "$extraction_dir"\n' not in install_run
PY
contains "$trusted" 'uses: ./.github/actions/write-kubeconfig'
if grep -Fq 'KUBECONFIG_PATH=' "$trusted"; then
  echo "$trusted must delegate protected kubeconfig writes to the shared composite action" >&2
  exit 1
fi

# Controller bootstrap stays digest-pinned, trusted-operator-only, and paused by default.
for required in \
  FIREMUD_HOSTED_IDENTITY_TRUSTED_OPERATOR \
  --server-side \
  --field-manager \
  --bundle-from-oci \
  --signer-workflow \
  --source-ref \
  --predicate-type \
  --deny-self-hosted-runners \
  --grpc-trust-anchor-sha256 \
  'ACTIVATION_MODE="paused"' \
  'paused|observe|active' \
  '@sha256:[0-9a-f]{64}'; do
  contains "$bootstrap" "$required"
done
for attestation_source in \
  "$bootstrap" \
  "$ROOT_DIR/k8s/hosted-identity-controller/README.md"; do
  if grep -Fq -- '--cert-identity' "$attestation_source"; then
    echo "$attestation_source must not combine --cert-identity with --signer-workflow" >&2
    exit 1
  fi
done
python3 - "$bootstrap" <<'PY'
import sys
from pathlib import Path

source = Path(sys.argv[1]).read_text(encoding="utf-8")
start = source.index("controller_activation_mode() {")
end = source.index("\n}\n\nextract_named_yaml_document()", start)
probe = source[start:end]
assert "sed " not in probe
for required in (
    "yaml.safe_load_all",
    'document.get("kind") == "Deployment"',
    'document["metadata"].get("name") == deployment_name',
    'container.get("name") == "controller"',
    'entry.get("name") == "FIREMUD_HOSTED_IDENTITY_ACTIVATION_MODE"',
    "len(deployments) != 1",
    "len(controller_containers) != 1",
    "len(activation_entries) != 1",
    'operation == "read"',
    'operation == "replace"',
):
    assert required in probe, required
assert source.count("controller_activation_mode read") == 2
assert (
    'controller_activation_mode replace \\\n'
    '    "$initial_activation_mode" "$ACTIVATION_MODE"'
) in source
assert "/FIREMUD_HOSTED_IDENTITY_ACTIVATION_MODE/{n;" not in source
PY

# Shared lifecycle helpers retain the complete controller projection boundary.
contains "$waiter" '.status.observedGeneration'
contains "$waiter" '--retired'
contains "$waiter" '--ignore-not-found'
# shellcheck disable=SC2016 # Match the literal generation comparison in waiter source.
contains "$waiter" '"$ready_generation" == "$generation"'
contains "$waiter" '.status.conditions[]? | select(.type == "Ready")'
contains "$waiter" '.status.ingress.revision'
contains "$waiter" '.status.telnet.revision'
contains "$waiter" '.status.grpc.revision'
contains "$waiter" '.status.gatewayInternalWs.revision'
contains "$waiter" '.status.tcpProxyBridge.revision'
contains "$waiter" '--projections'
contains "$waiter" 'dev-demo identity requires the dev runtime namespace'
# shellcheck disable=SC2016 # Match the literal namespace-mismatch diagnostic.
contains "$waiter" 'PR identity ${identity_name} requires matching runtime namespace ${identity_name}'
contains "$waiter" 'firemud.dev/managed-by'
contains "$waiter" 'firemud.dev/requested-preview-head-sha'
contains "$waiter" 'firemud.dev/last-preview-head-sha'
contains "$waiter" 'all_projections_ready=true'
contains "$waiter" 'projection_attempted=false'
contains "$waiter" 'projection_attempted=true'
# shellcheck disable=SC2016 # Match the literal timeout classification branch.
contains "$waiter" 'if [[ "$projection_attempted" == true ]]; then'
contains "$waiter" 'Skipped waiting for complete controller projection'
contains "$waiter" 'tls.crt,tls.key,ca.crt,client.crt,client.key'
contains "$waiter" 'publication_workloads=('
# shellcheck disable=SC2016 # Match literal shell source in the waiter.
contains "$waiter" 'firemud-grpc-${workload}|grpc-publication-${workload}|tls.crt,tls.key,ca.crt'
contains "$waiter" 'firemud-grpc-account-service|grpc-account-service|tls.crt,tls.key,ca.crt'
contains "$waiter" 'firemud-grpc-game-session-service|grpc-game-session-service|tls.crt,tls.key,ca.crt'
contains "$waiter" 'firemud-grpc-social-groups-service|grpc-social-groups-service|tls.crt,tls.key,ca.crt'
contains "$waiter" 'firemud-grpc-spring-cloud-gateway|grpc-spring-cloud-gateway|tls.crt,tls.key,ca.crt'
for workload in \
  game-design-service \
  world-management-service \
  entity-management-service \
  game-logic-service \
  automation-scripting-service; do
  contains "$waiter" "    $workload"
done
# shellcheck disable=SC2016 # Match literal shell source in the waiter.
contains "$waiter" 'get secret "$secret_name" --ignore-not-found -o json'
# shellcheck disable=SC2016 # Match literal shell source in the waiter.
contains "$waiter" 'get namespace "$runtime_namespace" --ignore-not-found -o json'
# shellcheck disable=SC2016 # Match literal shell source in the waiter.
contains "$waiter" 'get hostedenvironmentidentity "$identity_name" --ignore-not-found -o json'
contains "$waiter" 'Unable to determine controller projection'
contains "$waiter" 'Unable to determine runtime namespace'
contains "$waiter" 'Unable to determine HostedEnvironmentIdentity'
for phase in \
  Pending Provisioning WaitingForCertificate RuntimeAbsent Syncing Verifying \
  Blocked Degraded Retiring Retired; do
  contains "$waiter" "$phase"
done
contains "$mode_resolver" 'UniqueKeyLoader'
contains "$mode_resolver" 'ALLOWED_MODES = frozenset({"standalone", "hosted-controller"})'
contains "$mode_resolver" 'found duplicate certificateIdentity.mode through YAML merge'
if grep -Fq -- 'found duplicate previewStack.certificateIdentity.mode through YAML merge' "$mode_resolver"; then
  echo "$mode_resolver must use a location-neutral duplicate merge diagnostic" >&2
  exit 1
fi
# shellcheck disable=SC2016 # Match the literal desired-state interpolation in the helper.
contains "$requester" 'desiredState: ${desired_state}'
contains "$trusted" 'actions: read # Inspect the completed source workflow and its artifacts.'
contains "$trusted" 'contents: read # Check out the trusted default-branch workflow implementation.'
[[ -x "$runtime_rollout_waiter" ]] || {
  echo "$runtime_rollout_waiter must be executable" >&2
  exit 1
}
# shellcheck disable=SC2016 # These assertions intentionally match literal helper source.
contains "$runtime_rollout_waiter" 'usage: $0 <namespace> <per_deployment_timeout_seconds>'
contains "$runtime_rollout_waiter" 'runtime namespace must match dev or pr-[1-9][0-9]{0,50}'
contains "$runtime_rollout_waiter" 'per_deployment_timeout_seconds must be an integer between 1 and 3600'
contains "$runtime_rollout_waiter" 'This bound applies independently to each deployment rollout.'

# Dev-demo is the prerequisite's only active consumer integration. It preserves
# standalone operation and gates controller requests/waits on resolved mode.
contains "$dev_demo" 'uses: ./.github/actions/resolve-certificate-identity-mode'
contains "$dev_demo" "steps.certificate-identity.outputs.mode == 'hosted-controller'"
contains "$dev_demo" 'request-hosted-identity.sh dev-demo Active'
contains "$dev_demo" 'request-hosted-identity.sh dev-demo Retired'
# shellcheck disable=SC2016 # This assertion intentionally matches literal workflow interpolation.
contains "$dev_demo" '--projections dev-demo "${{ needs.dev-demo-plan.outputs.namespace }}" 900'
contains "$dev_demo" 'wait-for-hosted-identity.sh'
contains "$dev_demo" 'ensure-grpc-tls-secret.sh'
contains "$dev_demo" 'ensure-standalone-grpc-certificates.sh'
contains "$dev_demo" 'TRUSTED_HOSTED_STANDALONE_CERTIFICATE_KUBECONFIG'
contains "$dev_demo" "steps.certificate-identity.outputs.mode == 'standalone'"
for required in \
  '--discover-api' \
  'kubectl api-resources' \
  '--api-group=platform.firemud.dev' \
  '--namespaced=true' \
  '--cached=false' \
  '-o name' \
  'hostedenvironmentidentities.platform.firemud.dev' \
  'malformed resource output' \
  'expected_resource_count <= 1' \
  'served=false' \
  'served=true'; do
  contains "$requester" "$required"
done

python3 - "$trusted" "$preview" "$preview_annotator" "$dev_demo" "$publisher" "$credential_source" "$janitor" "$mode_action" "$runtime" "$artifact_action" "$push_verified_image" "$waiter" "$telnet_port_resolver" "$ROOT_DIR/dev-tools/hosted/dev-demo/deploy-staged-dev-demo.sh" <<'PY'
import os
import re
import subprocess
import sys
import tempfile
import hashlib
import json
from pathlib import Path

import yaml

trusted_source = Path(sys.argv[1]).read_text(encoding="utf-8")
workflow = yaml.safe_load(trusted_source)
preview_workflow = yaml.safe_load(Path(sys.argv[2]).read_text(encoding="utf-8"))
preview_annotator = Path(sys.argv[3]).read_text(encoding="utf-8")
dev_demo_workflow = yaml.safe_load(Path(sys.argv[4]).read_text(encoding="utf-8"))
publisher_workflow = yaml.safe_load(Path(sys.argv[5]).read_text(encoding="utf-8"))
credential_source_text = Path(sys.argv[6]).read_text(encoding="utf-8")
repository_root = Path(sys.argv[1]).parents[2]
janitor_workflow = yaml.safe_load(Path(sys.argv[7]).read_text(encoding="utf-8"))
mode_action = yaml.safe_load(Path(sys.argv[8]).read_text(encoding="utf-8"))
runtime_workflow = yaml.safe_load(Path(sys.argv[9]).read_text(encoding="utf-8"))
artifact_action = yaml.safe_load(Path(sys.argv[10]).read_text(encoding="utf-8"))


def assert_immutable_action_pin(step, action):
    uses = step.get("uses", "")
    assert re.fullmatch(rf"{re.escape(action)}@[0-9a-f]{{40}}", uses), uses


for job in runtime_workflow["jobs"].values():
    for step in job.get("steps") or []:
        uses = step.get("uses", "")
        for action in ("actions/checkout", "docker/login-action"):
            if uses.startswith(f"{action}@"):
                assert_immutable_action_pin(step, action)

push_verified_image = Path(sys.argv[11])
push_verified_image_text = push_verified_image.read_text(encoding="utf-8")
assert push_verified_image.is_file()
assert push_verified_image.stat().st_mode & 0o111
waiter = Path(sys.argv[12])
telnet_port_resolver = Path(sys.argv[13])
staged_dev_demo_rollout = Path(sys.argv[14]).read_text(encoding="utf-8")

canonical_python = {"name": "Set up canonical Python", "uses": "./.github/actions/setup-python"}
expected_caller_python = {
    "validate-target": [],
    "prepare-runtime": [],
    "deploy-runtime": [canonical_python],
}
for job_name, expected_steps in expected_caller_python.items():
    caller_python_steps = [
        step for step in workflow["jobs"][job_name]["steps"]
        if step.get("uses") == "./.github/actions/setup-python"
    ]
    assert caller_python_steps == expected_steps, (job_name, caller_python_steps)
assert any(
    step.get("uses") == "./.github/actions/resolve-certificate-identity-mode"
    for step in workflow["jobs"]["validate-target"]["steps"]
)
for job_name in ("prepare-runtime", "deploy-runtime"):
    assert any(
        step.get("uses") == "./.github/actions/download-validated-preview-artifact"
        for step in workflow["jobs"][job_name]["steps"]
    )

expected_mode_step = {
    "name": "Resolve certificate identity mode",
    "id": "certificate-identity",
    "uses": "./.github/actions/resolve-certificate-identity-mode",
    "with": {
        "values-file": "k8s/helm/firemud/values-hosted-shared.example.yaml",
    },
}


def assert_mode_step(step: dict, owner: str) -> None:
    assert step == expected_mode_step, (owner, step)


assert set(mode_action["inputs"]) == {"values-file"}
assert mode_action["inputs"]["values-file"]["required"] is True
assert set(mode_action["outputs"]) == {"mode"}
assert mode_action["outputs"]["mode"]["value"] == "${{ steps.resolve.outputs.mode }}"
assert mode_action["runs"]["using"] == "composite"
assert len(mode_action["runs"]["steps"]) == 2
assert mode_action["runs"]["steps"][0] == {
    "name": "Set up canonical Python",
    "uses": "./.github/actions/setup-python",
    "with": {"requirements": "yaml"},
}
resolve_step = mode_action["runs"]["steps"][1]
assert resolve_step["id"] == "resolve"
assert resolve_step["shell"] == "bash"
assert resolve_step["env"] == {"VALUES_FILE": "${{ inputs['values-file'] }}"}
resolve_run = resolve_step["run"]
assert '[[ -n "$VALUES_FILE" ]]' in resolve_run
assert (
    '"$GITHUB_ACTION_PATH/../../../dev-tools/hosted/shared/'
    'resolve-certificate-identity-mode.py"'
) in resolve_run
assert "$GITHUB_WORKSPACE" not in resolve_run
assert 'case "$mode" in' in resolve_run
assert "standalone|hosted-controller) ;;" in resolve_run
assert "Resolver output must be exactly standalone or hosted-controller." in resolve_run
assert resolve_run.index('case "$mode" in') < resolve_run.index(
    "printf 'mode=%s\\n' \"$mode\" >> \"$GITHUB_OUTPUT\""
)

expected_artifact_inputs = {
    "artifact-directory",
    "artifact-id",
    "source-run-id",
    "source-run-attempt",
    "github-token",
    "repository",
    "pr-number",
    "base-sha",
    "head-sha",
    "merge-sha",
    "image-tag",
    "preview-hostname",
    "certificate-identity-mode",
}
assert set(artifact_action["inputs"]) == expected_artifact_inputs
assert all(
    artifact_action["inputs"][input_name]["required"] is True
    for input_name in expected_artifact_inputs
)
assert artifact_action["runs"]["using"] == "composite"
artifact_action_steps = artifact_action["runs"]["steps"]
assert [step["name"] for step in artifact_action_steps] == [
    "Download exact source render artifact",
    "Set up canonical Python",
    "Verify artifact provenance, checksum, and closed object set",
]
artifact_download = artifact_action_steps[0]
assert_immutable_action_pin(artifact_download, "actions/download-artifact")
assert artifact_download["with"] == {
    "artifact-ids": "${{ inputs['artifact-id'] }}",
    "path": "${{ inputs['artifact-directory'] }}",
    "github-token": "${{ inputs['github-token'] }}",
    "run-id": "${{ inputs['source-run-id'] }}",
}
artifact_setup_python = artifact_action_steps[1]
assert artifact_setup_python == {
    "name": "Set up canonical Python",
    "uses": "./.github/actions/setup-python",
    "with": {"requirements": "yaml"},
}
artifact_validation = artifact_action_steps[2]
assert artifact_validation["shell"] == "bash"
assert artifact_validation["env"] == {
    "ARTIFACT_DIRECTORY": "${{ inputs['artifact-directory'] }}",
    "SOURCE_REPOSITORY": "${{ inputs.repository }}",
    "SOURCE_RUN_ID": "${{ inputs['source-run-id'] }}",
    "SOURCE_RUN_ATTEMPT": "${{ inputs['source-run-attempt'] }}",
    "PR_NUMBER": "${{ inputs['pr-number'] }}",
    "BASE_SHA": "${{ inputs['base-sha'] }}",
    "HEAD_SHA": "${{ inputs['head-sha'] }}",
    "MERGE_SHA": "${{ inputs['merge-sha'] }}",
    "IMAGE_TAG": "${{ inputs['image-tag'] }}",
    "PREVIEW_HOSTNAME": "${{ inputs['preview-hostname'] }}",
    "CERTIFICATE_IDENTITY_MODE": "${{ inputs['certificate-identity-mode'] }}",
}
artifact_validation_run = artifact_validation["run"]
assert "set -euo pipefail" in artifact_validation_run
assert (
    'python3 "$GITHUB_ACTION_PATH/../../../dev-tools/hosted/preview/'
    'validate-preview-artifact.py"'
) in artifact_validation_run
assert "$GITHUB_WORKSPACE" not in artifact_validation_run
for validation_argument in (
    '"$ARTIFACT_DIRECTORY/preview-metadata.json"',
    '"$ARTIFACT_DIRECTORY/preview-rendered-sanitized.yaml"',
    '"$SOURCE_REPOSITORY"',
    '"$SOURCE_RUN_ID"',
    '"$PR_NUMBER"',
    '"$BASE_SHA"',
    '"$HEAD_SHA"',
    '"$MERGE_SHA"',
    '"$IMAGE_TAG"',
    '"$PREVIEW_HOSTNAME"',
    '"$CERTIFICATE_IDENTITY_MODE"',
    '"$SOURCE_RUN_ATTEMPT"',
):
    assert artifact_validation_run.count(validation_argument) == 1, validation_argument
triggers = workflow.get("on", workflow.get(True))
assert list(triggers) == ["workflow_run", "pull_request_target"], triggers
assert triggers["workflow_run"] == {
    "workflows": ["PR Preview Environment"],
    "types": ["completed"],
}
assert triggers["pull_request_target"] == {"types": ["closed"]}
assert workflow["permissions"] == {
    "actions": "read",
    "contents": "read",
}

jobs = workflow["jobs"]
expected_gates = {
    "prepare-runtime": "needs.validate-target.outputs.action == 'deploy'",
    "publish-preparation-failure": "needs.validate-target.outputs.action == 'deploy'",
    "deploy-runtime": "needs.validate-target.outputs.action == 'deploy'",
    "verify-runtime": "needs.validate-target.outputs.action == 'deploy'",
    "publish-preview-proof": "needs.validate-target.outputs.action == 'deploy'",
    "destroy-runtime": "needs.validate-target.outputs.action == 'destroy'",
    "retire-identity": "needs.validate-target.outputs.action == 'destroy'",
}
assert set(jobs) == {"validate-target", *expected_gates}, jobs.keys()
for job_name, required_gate in expected_gates.items():
    condition = jobs[job_name].get("if", "")
    assert required_gate in condition, (job_name, condition)

validate_job = jobs["validate-target"]
assert validate_job["outputs"]["certificate_identity_mode"] == (
    "${{ steps.certificate-identity.outputs.mode }}"
)
assert validate_job["outputs"]["exposure_mode"] == (
    "${{ steps.target.outputs.exposure_mode }}"
)
mode_step = next(
    step for step in validate_job["steps"] if step.get("id") == "certificate-identity"
)
assert_mode_step(mode_step, "hosted identity request")
target_step = next(step for step in validate_job["steps"] if step.get("id") == "target")
assert "Unsupported lifecycle event" in target_step["run"]
assert "RETIRE_IDENTITY=true" in target_step["run"]
assert "RETIRE_IDENTITY=false" in target_step["run"]
assert "pulls/${PR_NUMBER}/files?per_page=100" in target_step["run"]
assert "v2_schema_migration_change=${V2_SCHEMA_MIGRATION_CHANGE}" in target_step["run"]
assert validate_job["outputs"]["v2_schema_migration_change"] == (
    "${{ steps.target.outputs.v2_schema_migration_change }}"
)
for job_name in ("prepare-runtime", "deploy-runtime", "verify-runtime"):
    assert "needs.validate-target.outputs.action == 'deploy'" in jobs[job_name]["if"], job_name
assert "needs.deploy-runtime.outputs.allocation_status == 'allocated'" in jobs["verify-runtime"]["if"]
assert jobs["destroy-runtime"]["if"] == (
    "${{ needs.validate-target.outputs.action == 'destroy' }}"
)
assert jobs["retire-identity"]["if"] == (
    "${{ needs.validate-target.outputs.action == 'destroy' && "
    "needs.validate-target.outputs.retire_identity == 'true' && "
    "needs.destroy-runtime.result == 'success' }}"
)
for job_name in ("destroy-runtime", "retire-identity"):
    assert "certificate_identity_mode" not in jobs[job_name]["if"], job_name
assert validate_job["if"] == (
    "${{ (github.event_name == 'workflow_run' && "
    "github.event.workflow_run.conclusion == 'success' && "
    "github.event.workflow_run.head_repository.full_name == github.repository && "
    "(github.event.workflow_run.event == 'pull_request' || "
    "github.event.workflow_run.event == 'repository_dispatch')) || "
    "(github.event_name == 'pull_request_target' && "
    "github.event.action == 'closed' && "
    "github.event.pull_request.head.repo.full_name == github.repository) }}"
)
assert validate_job["permissions"] == {
    "actions": "read",
    "contents": "read",
    "pull-requests": "read",
}
assert validate_job["timeout-minutes"] == 10
assert jobs["prepare-runtime"]["permissions"] == {
    "actions": "read",
    "contents": "read",
    "pull-requests": "read",
}
assert jobs["publish-preparation-failure"]["permissions"] == {
    "actions": "read",
    "contents": "read",
    "issues": "write",
    "pull-requests": "read",
}
assert jobs["deploy-runtime"]["permissions"] == {
    "actions": "read",
    "contents": "read",
    "issues": "write",
    "pull-requests": "read",
}
assert jobs["verify-runtime"]["permissions"] == {
    "contents": "read",
    "pull-requests": "read",
    "issues": "write",
}
assert jobs["destroy-runtime"]["permissions"] == {
    "contents": "read",
    "pull-requests": "read",
    "issues": "write",
}
assert jobs["retire-identity"]["permissions"] == {
    "contents": "read",
    "issues": "write",
    "pull-requests": "read",
}
for job_name in ("verify-runtime", "destroy-runtime", "retire-identity"):
    assert jobs[job_name]["timeout-minutes"] == 60, job_name
assert jobs["prepare-runtime"]["timeout-minutes"] == 45
assert jobs["deploy-runtime"]["timeout-minutes"] == 45
assert jobs["deploy-runtime"]["outputs"] == {
    "runtime_namespace_uid": "${{ steps.record-runtime-namespace-uid.outputs.uid }}",
    "allocation_status": "${{ steps.allocate-capacity.outputs.allocation_status }}",
}
for job_name, step_name in (
    ("destroy-runtime", "Revalidate preview cleanup target before runtime deletion"),
    ("retire-identity", "Revalidate preview cleanup target before identity retirement"),
):
    cleanup_step = next(
        step for step in jobs[job_name]["steps"] if step.get("name") == step_name
    )
    cleanup_run = cleanup_step["run"].strip()
    if job_name == "destroy-runtime":
        assert "--open-cleanup" in cleanup_run
        assert '--cleanup "$PR_NUMBER" "$EXPECTED_HEAD_SHA"' in cleanup_run
        continue
    assert cleanup_run == (
        "bash ./dev-tools/hosted/preview/revalidate-preview-deploy.sh \\\n"
        '  --cleanup "$PR_NUMBER" "$EXPECTED_HEAD_SHA"'
    )

publisher_steps = publisher_workflow["jobs"]["publish"]["steps"]
publisher_script = next(
    step["run"]
    for step in publisher_steps
    if step.get("name") == "Publish fixed PR image tags"
)
missing_image_check = 'source_image_id="$(docker image inspect --format'
assert 'service_manifest="$PR_RUNTIME_ARTIFACT_DIR/pr-runtime-services.txt"' in publisher_script
assert 'declare -A seen_services=()' in publisher_script
assert 'Malformed PR runtime service inventory entry' in publisher_script
assert 'Duplicate PR runtime service inventory entry' in publisher_script
assert 'PR runtime service inventory is empty; nothing was published.' in publisher_script
assert re.search(r"services=\(\s+account-service", publisher_script) is None
assert missing_image_check in publisher_script
assert publisher_script.count(
    'echo "Required source artifact image for $service has no inspectable image ID: $image." >&2'
) == 1
inventory_index = publisher_script.index(
    'service_manifest="$PR_RUNTIME_ARTIFACT_DIR/pr-runtime-services.txt"'
)
source_id_index = publisher_script.index(
    'declare -A source_image_ids=()'
)
existing_scan_index = publisher_script.index(
    'existing_services=()'
)
publish_index = publisher_script.index(
    'if docker push "$image"; then'
)
assert inventory_index < source_id_index < existing_scan_index < publish_index
assert 'verify_existing_target "$service"' in publisher_script
assert 'does not match the validated source artifact' in publisher_script
for obsolete_optional_controller_fragment in (
    "hosted-environment-identity-controller; do",
    "hosted-environment-identity-controller\\n",
    'if [[ "$service" == hosted-environment-identity-controller ]]; then',
    "Optional controller image unavailable",
    "firemud-hosted-identity-controller-image-unavailable",
    "Source artifact does not contain optional",
):
    assert obsolete_optional_controller_fragment not in publisher_script

def run_inventory_rejection(service_inventory, expected_message):
    with tempfile.TemporaryDirectory() as inventory_fixture_dir:
        fixture_root = Path(inventory_fixture_dir)
        docker_calls = fixture_root / "docker-calls"
        fake_docker = fixture_root / "docker"
        manifest_path = fixture_root / "pr-runtime-services.txt"
        manifest_path.write_text(service_inventory, encoding="utf-8")
        fake_docker.write_text(
            """#!/usr/bin/env bash
printf '%s\\n' "$*" >> "$DOCKER_CALLS"
exit 99
""",
            encoding="utf-8",
        )
        fake_docker.chmod(0o755)
        fixture_env = os.environ.copy()
        fixture_env.update(
            DOCKER_CALLS=str(docker_calls),
            IMAGE_TAG="fixture-head",
            PR_RUNTIME_ARTIFACT_DIR=str(fixture_root),
            PATH=f"{fixture_root}:{fixture_env['PATH']}",
        )
        result = subprocess.run(
            [
                "bash",
                "-c",
                publisher_script,
            ],
            check=False,
            env=fixture_env,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
        assert result.returncode == 1, result
        assert expected_message in result.stderr
        assert not docker_calls.exists()

run_inventory_rejection(
    "account-service\naccount-service\n",
    "Duplicate PR runtime service inventory entry",
)
run_inventory_rejection(
    "Bad_Service\n",
    "Malformed PR runtime service inventory entry",
)
run_inventory_rejection(
    "",
    "PR runtime service inventory is empty; nothing was published.",
)

with tempfile.TemporaryDirectory() as publisher_fixture_dir:
    fixture_root = Path(publisher_fixture_dir)
    docker_calls = fixture_root / "docker-calls"
    manifest_path = fixture_root / "pr-runtime-services.txt"
    manifest_path.write_text("account-service\n", encoding="utf-8")
    fake_docker = fixture_root / "docker"
    fake_docker.write_text(
        """#!/usr/bin/env bash
printf '%s\\n' "$*" >> "$DOCKER_CALLS"
if [[ "$1 $2" == "image inspect" ]]; then
  exit 1
fi
if [[ "$1 $2" == "manifest inspect" ]]; then
  exit 1
fi
if [[ "$1" == push ]]; then
  exit 0
fi
exit 99
""",
        encoding="utf-8",
    )
    fake_docker.chmod(0o755)
    fixture_env = os.environ.copy()
    fixture_env.update(
        DOCKER_CALLS=str(docker_calls),
        IMAGE_TAG="fixture-head",
        PR_RUNTIME_ARTIFACT_DIR=str(fixture_root),
        PATH=f"{fixture_root}:{fixture_env['PATH']}",
    )
    result = subprocess.run(
        [
            "bash",
            "-c",
                publisher_script,
        ],
        check=False,
        env=fixture_env,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    assert result.returncode == 1, result
    assert "account-service has no inspectable image ID" in result.stderr
    calls = docker_calls.read_text(encoding="utf-8").splitlines()
    assert len([call for call in calls if call.startswith("image inspect ")]) == 1
    assert not any(call.startswith("manifest inspect ") for call in calls)
    assert not any(call.startswith("push ") for call in calls)

def install_pinned_publisher_source(fixture_root):
    (fixture_root / "pr-runtime-validation.py").write_text(
        "import sys\nassert sys.argv[1:] == ['--fence']\n",
        encoding="utf-8",
    )
    return {"RUNNER_TEMP": str(fixture_root)}


with tempfile.TemporaryDirectory() as partial_publish_fixture_dir:
    fixture_root = Path(partial_publish_fixture_dir)
    docker_calls = fixture_root / "docker-calls"
    summary = fixture_root / "summary"
    manifest_path = fixture_root / "pr-runtime-services.txt"
    manifest_path.write_text(
        "account-service\nentity-management-service\nsocial-groups-service\n",
        encoding="utf-8",
    )
    fake_docker = fixture_root / "docker"
    fake_sleep = fixture_root / "sleep"
    fake_docker.write_text(
        """#!/usr/bin/env bash
printf '%s\\n' "$*" >> "$DOCKER_CALLS"
if [[ "$1 $2" == "image inspect" ]]; then
  printf 'sha256:source-image\n'
  exit 0
fi
if [[ "$1 $2" == "manifest inspect" ]]; then
  case "$3" in
    *account-service*|*entity-management-service*) exit 0 ;;
    *) exit 1 ;;
  esac
fi
if [[ "$1" == pull ]]; then
  exit 0
fi
if [[ "$1" == push ]]; then
  exit 1
fi
exit 99
""",
        encoding="utf-8",
    )
    fake_sleep.write_text("#!/usr/bin/env bash\nexit 0\n", encoding="utf-8")
    fake_docker.chmod(0o755)
    fake_sleep.chmod(0o755)
    fake_curl = fixture_root / "curl"
    fake_curl.write_text(
        """#!/usr/bin/env bash
set -euo pipefail
if [[ "$*" == *"https://ghcr.io/token"* ]]; then
  printf '{"token":"fixture-token"}\n'
elif [[ "$*" == *"account-service"* || "$*" == *"entity-management-service"* ]]; then
  printf '200'
else
  printf '404'
fi
""",
        encoding="utf-8",
    )
    fake_curl.chmod(0o755)
    fixture_env = os.environ.copy()
    fixture_env.update(install_pinned_publisher_source(fixture_root))
    fixture_env.update(
        DOCKER_CALLS=str(docker_calls),
        GHCR_USERNAME="fixture-user",
        GHCR_TOKEN="fixture-token",
        GITHUB_STEP_SUMMARY=str(summary),
        IMAGE_TAG="fixture-head",
        PR_RUNTIME_ARTIFACT_DIR=str(fixture_root),
        PATH=f"{fixture_root}:{fixture_env['PATH']}",
    )
    result = subprocess.run(
        [
            "bash",
            "-c",
                publisher_script,
        ],
        check=False,
        env=fixture_env,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    assert result.returncode == 1, result
    summary_text = summary.read_text(encoding="utf-8")
    assert "Partial PR runtime image publication" in summary_text
    available_section, unpublished_section = summary_text.split(
        "Fixed tags not verified available at stop:", maxsplit=1
    )
    assert "Verified available fixed tags before stop:" in available_section
    assert [line for line in available_section.splitlines() if line.startswith("- ")] == [
        "- `ghcr.io/benhook1013/account-service:fixture-head`",
        "- `ghcr.io/benhook1013/entity-management-service:fixture-head`",
    ]
    assert [line for line in unpublished_section.splitlines() if line.startswith("- ")] == [
        "- `ghcr.io/benhook1013/social-groups-service:fixture-head`",
    ]

with tempfile.TemporaryDirectory() as publication_race_fixture_dir:
    fixture_root = Path(publication_race_fixture_dir)
    docker_calls = fixture_root / "docker-calls"
    manifest_calls = fixture_root / "manifest-calls"
    summary = fixture_root / "summary"
    manifest_path = fixture_root / "pr-runtime-services.txt"
    manifest_path.write_text("account-service\n", encoding="utf-8")
    fake_docker = fixture_root / "docker"
    fake_sleep = fixture_root / "sleep"
    fake_docker.write_text(
        """#!/usr/bin/env bash
printf '%s\\n' "$*" >> "$DOCKER_CALLS"
if [[ "$1 $2" == "image inspect" ]]; then
  printf 'sha256:source-image\n'
  exit 0
fi
if [[ "$1 $2" == "manifest inspect" ]]; then
  count=0
  if [[ -f "$MANIFEST_CALLS" ]]; then
    count="$(<"$MANIFEST_CALLS")"
  fi
  count=$((count + 1))
  printf '%s' "$count" > "$MANIFEST_CALLS"
  if ((count <= 3)); then
    exit 1
  fi
  exit 0
fi
if [[ "$1" == push ]]; then
  exit 1
fi
if [[ "$1" == pull ]]; then
  exit 0
fi
exit 99
""",
        encoding="utf-8",
    )
    fake_sleep.write_text("#!/usr/bin/env bash\nexit 0\n", encoding="utf-8")
    fake_curl = fixture_root / "curl"
    fake_curl.write_text(
        """#!/usr/bin/env bash
set -euo pipefail
if [[ "$*" == *"https://ghcr.io/token"* ]]; then
  printf '{"token":"fixture-token"}\n'
  exit 0
fi
count=0
if [[ -f "${MANIFEST_CALLS:?}" ]]; then
  count="$(<"$MANIFEST_CALLS")"
fi
count=$((count + 1))
printf '%s' "$count" >"$MANIFEST_CALLS"
if ((count <= 2)); then
  printf '404'
else
  printf '200'
fi
""",
        encoding="utf-8",
    )
    fake_curl.chmod(0o755)
    fake_docker.chmod(0o755)
    fake_sleep.chmod(0o755)
    fixture_env = os.environ.copy()
    fixture_env.update(install_pinned_publisher_source(fixture_root))
    fixture_env.update(
        DOCKER_CALLS=str(docker_calls),
        GHCR_USERNAME="fixture-user",
        GHCR_TOKEN="fixture-token",
        GITHUB_STEP_SUMMARY=str(summary),
        IMAGE_TAG="fixture-head",
        MANIFEST_CALLS=str(manifest_calls),
        PR_RUNTIME_ARTIFACT_DIR=str(fixture_root),
        PATH=f"{fixture_root}:{fixture_env['PATH']}",
    )
    result = subprocess.run(
        [
            "bash",
            "-c",
                publisher_script,
        ],
        check=False,
        env=fixture_env,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
        text=True,
    )
    assert result.returncode == 0, result
    calls = docker_calls.read_text(encoding="utf-8").splitlines()
    assert len([call for call in calls if call.startswith("push ")]) == 2
    assert len([call for call in calls if call.startswith("pull ")]) == 1
    assert not summary.exists()

runtime_jobs = runtime_workflow["jobs"]
trusted_build = runtime_jobs["build-runtime-images"]
base_job = runtime_jobs["build-base-image"]
base_build_steps = [
    step for step in base_job["steps"]
    if step.get("uses", "").startswith("docker/build-push-action@")
]
assert len(base_build_steps) == 2
assert all(step["with"].get("push") is True for step in base_build_steps)
assert base_build_steps[0]["id"] == "build_base_image_first"
assert base_build_steps[1]["id"] == "build_base_image_retry"
assert "digest" in base_job["outputs"]
digest_capture_steps = [
    step for step in base_job["steps"]
    if "build_base_image_first.outputs.digest" in str(step)
    or "build_base_image_retry.outputs.digest" in str(step)
]
assert digest_capture_steps
assert any("sha256:[0-9a-f]" in str(step) for step in digest_capture_steps)
digest_selector = next(step for step in base_job["steps"] if step.get("id") == "select_base_image_digest")
digest_selector_run = digest_selector["run"]
assert "published_digests" in digest_selector_run
assert "FIRST_DIGEST" in digest_selector["env"]
assert "RETRY_DIGEST" in digest_selector["env"]
assert "sha256:[0-9a-f]" in digest_selector_run
assert "${#published_digests[@]}" in digest_selector_run
assert 'echo "digest=' in digest_selector_run
assert "github.event_name != 'pull_request'" in trusted_build["if"]
matrix_entries = trusted_build["strategy"]["matrix"]["service"]
assert matrix_entries == (
    "${{ fromJSON(needs.select-protected-runtime-digests.outputs.missing_services) }}"
)
runtime_registry_path = (
    Path(sys.argv[9]).resolve().parents[2]
    / "dev-tools/hosted/shared/protected-runtime-image-registry.sh"
)
runtime_registry = runtime_registry_path.read_text(encoding="utf-8")
runtime_services_match = re.search(
    r"^services=\(\n(?P<services>(?:\s+[a-z0-9-]+\n)+)\)$",
    runtime_registry,
    re.MULTILINE,
)
assert runtime_services_match, "trusted runtime selector service list is not parseable"
runtime_services = [
    line.strip() for line in runtime_services_match.group("services").splitlines()
]
assert "hosted-environment-identity-controller" not in runtime_services
controller_build_job = runtime_jobs["build-hosted-identity-controller"]
assert controller_build_job["needs"] == ["image-meta", "build-base-image"]
assert controller_build_job["timeout-minutes"] == 25
assert "github.event_name != 'pull_request'" in controller_build_job["if"]
assert "needs.image-meta.outputs.head_branch == 'develop'" in controller_build_job["if"]
assert "needs.image-meta.outputs.head_branch == 'main'" in controller_build_job["if"]
assert controller_build_job["permissions"] == {
    "contents": "read",
    "packages": "read",
}
assert controller_build_job["permissions"].get("packages") != "write"
assert all(
    permission not in controller_build_job["permissions"]
    for permission in ("id-token", "attestations")
)
assert controller_build_job["outputs"]["image_id"] == "${{ steps.smoke.outputs.image_id }}"
controller_build_steps = controller_build_job["steps"]
checkout = next(step for step in controller_build_steps if step.get("uses", "").startswith("actions/checkout@"))
assert_immutable_action_pin(checkout, "actions/checkout")
assert checkout["with"]["persist-credentials"] is False
assert checkout["with"]["ref"] == "${{ needs.image-meta.outputs.checkout_ref }}"
assert controller_build_job["env"]["CONTROLLER_IMAGE"] == (
    "ghcr.io/benhook1013/firemud-hosted-identity-controller:${{ needs.image-meta.outputs.image_tag }}"
)
build_index = next(i for i, step in enumerate(controller_build_steps) if step.get("name") == "Build controller JAR and image locally")
login_index = next(i for i, step in enumerate(controller_build_steps) if step.get("name") == "Login to GHCR")
smoke_index = next(i for i, step in enumerate(controller_build_steps) if step.get("name") == "Smoke exact controller image")
export_index = next(i for i, step in enumerate(controller_build_steps) if step.get("name") == "Export exact verified controller image artifact")
upload_index = next(i for i, step in enumerate(controller_build_steps) if step.get("name") == "Upload exact verified controller image artifact")
assert login_index < build_index < smoke_index < export_index < upload_index
assert_immutable_action_pin(controller_build_steps[login_index], "docker/login-action")
assert controller_build_steps[login_index]["with"] == {
    "registry": "ghcr.io",
    "username": "${{ github.actor }}",
    "password": "${{ secrets.GITHUB_TOKEN }}",
}
assert "--tag \"$CONTROLLER_IMAGE\"" in controller_build_steps[build_index]["run"]
assert "ghcr.io/benhook1013/firemud-base@${{ needs.build-base-image.outputs.digest }}" in controller_build_steps[build_index]["run"]
trusted_smoke_run = controller_build_steps[smoke_index]["run"]
for required in (
    'smoked_image_id="$(bash ./dev-tools/hosted/controller/smoke-paused-controller-image.sh "$CONTROLLER_IMAGE")"',
    'local_image_id="$(docker image inspect --format',
    '[[ "$smoked_image_id" == "$local_image_id" ]]',
    'echo "image_id=$local_image_id" >> "$GITHUB_OUTPUT"',
):
    assert required in trusted_smoke_run, required
assert 'for _ in {1..300}; do' not in trusted_smoke_run
assert '[[ "$health" == *' not in trusted_smoke_run
assert "docker run" not in trusted_smoke_run
assert "health/liveness" not in trusted_smoke_run
assert "docker push" not in str(controller_build_job)
assert "actions/attest@" not in str(controller_build_job)
export_run = controller_build_steps[export_index]["run"]
assert controller_build_steps[export_index]["env"] == {
    "VERIFIED_IMAGE_ID": "${{ steps.smoke.outputs.image_id }}",
}
assert 'docker save "$CONTROLLER_IMAGE" | gzip -1 > "$RUNNER_TEMP/hosted-identity-controller.tar.gz"' in export_run
assert 'current_image_id="$(docker image inspect --format' in export_run
assert '[[ "$current_image_id" == "$VERIFIED_IMAGE_ID" ]]' in export_run
assert_immutable_action_pin(
    controller_build_steps[upload_index], "actions/upload-artifact"
)
assert controller_build_steps[upload_index]["with"] == {
    "name": "hosted-identity-controller-${{ needs.image-meta.outputs.image_tag }}",
    "path": "${{ runner.temp }}/hosted-identity-controller.tar.gz",
    "if-no-files-found": "error",
    "retention-days": 1,
}

controller_publish_job = runtime_jobs["publish-hosted-identity-controller"]
assert controller_publish_job["needs"] == [
    "image-meta",
    "build-base-image",
    "build-hosted-identity-controller",
]
assert controller_publish_job["timeout-minutes"] == 25
assert "always()" in controller_publish_job["if"]
assert "github.event_name != 'pull_request'" in controller_publish_job["if"]
assert "needs.image-meta.outputs.head_branch == 'develop'" in controller_publish_job["if"]
assert "needs.image-meta.outputs.head_branch == 'main'" in controller_publish_job["if"]
assert "needs.image-meta.result == 'success'" in controller_publish_job["if"]
assert "needs.build-base-image.result == 'success'" in controller_publish_job["if"]
assert "needs.build-hosted-identity-controller.result == 'success'" in controller_publish_job["if"]
assert controller_publish_job["permissions"] == {
    "contents": "read",
    "packages": "write",
    "id-token": "write",
    "attestations": "write",
}
assert controller_publish_job["env"] == controller_build_job["env"]
controller_publish_steps = controller_publish_job["steps"]
checkout_index = next(i for i, step in enumerate(controller_publish_steps) if step.get("name") == "Checkout trusted publication commit")
download_index = next(i for i, step in enumerate(controller_publish_steps) if step.get("name") == "Download exact verified controller image artifact")
load_index = next(i for i, step in enumerate(controller_publish_steps) if step.get("name") == "Load and verify exact controller image")
login_index = next(i for i, step in enumerate(controller_publish_steps) if step.get("name") == "Login to GHCR")
publish_index = next(i for i, step in enumerate(controller_publish_steps) if step.get("name") == "Publish exact verified controller image")
assert checkout_index < download_index < load_index < login_index < publish_index
assert_immutable_action_pin(controller_publish_steps[checkout_index], "actions/checkout")
assert controller_publish_steps[checkout_index]["with"] == {
    "ref": "${{ needs.image-meta.outputs.checkout_ref }}",
    "persist-credentials": False,
}
assert_immutable_action_pin(
    controller_publish_steps[download_index], "actions/download-artifact"
)
assert controller_publish_steps[download_index]["with"] == {
    "name": "hosted-identity-controller-${{ needs.image-meta.outputs.image_tag }}",
    "path": "${{ runner.temp }}/hosted-identity-controller-artifact",
}
load_run = controller_publish_steps[load_index]["run"]
assert controller_publish_steps[load_index]["env"] == {
    "CONTROLLER_ARCHIVE": "${{ runner.temp }}/hosted-identity-controller-artifact/hosted-identity-controller.tar.gz",
    "VERIFIED_IMAGE_ID": "${{ needs.build-hosted-identity-controller.outputs.image_id }}",
}
for required in (
    'gzip -dc "$CONTROLLER_ARCHIVE" | docker load',
    'loaded_image_id="$(docker image inspect --format',
    '[[ "$loaded_image_id" == "$VERIFIED_IMAGE_ID" ]]',
):
    assert required in load_run, required
publish_run = controller_publish_steps[publish_index]["run"]
assert "./gradlew" not in str(controller_publish_steps)
assert "docker build" not in str(controller_publish_steps)
assert "docker run" not in str(controller_publish_steps)
assert "health/liveness" not in str(controller_publish_steps)
assert 'bash ./dev-tools/hosted/shared/push-verified-image.sh "$CONTROLLER_IMAGE"' in publish_run
assert 'docker push "$CONTROLLER_IMAGE"' not in publish_run
assert "docker manifest inspect" not in publish_run
assert "current_image_id" in publish_run
assert "docker buildx imagetools inspect" not in publish_run
for required in (
    'max_push_attempts=3',
    'push_output=""',
    'docker push "$image" 2>&1',
    'backoff_seconds=$((5 * 2 ** (push_attempt - 1)))',
    'sleep "$backoff_seconds"',
    'pushed_digests=()',
    'if ((${#pushed_digests[@]} != 1)); then',
    'sha256:[0-9a-f]{64}',
    'echo "digest=$pushed_digest" >> "${GITHUB_OUTPUT:?GITHUB_OUTPUT must point to a step output file}"',
):
    assert required in push_verified_image_text, required
assert 'done\n\npushed_digests=()' in push_verified_image_text
attest_step = next(
    step
    for step in controller_publish_steps
    if step.get("name") == "Attest trusted controller image provenance"
)
assert_immutable_action_pin(attest_step, "actions/attest")
assert attest_step["with"]["subject-name"] == "${{ env.CONTROLLER_IMAGE_NAME }}"
assert attest_step["with"]["subject-digest"] == "${{ steps.publish.outputs.digest }}"
assert controller_publish_steps.index(attest_step) > publish_index
assert attest_step["with"]["subject-name"] == "${{ env.CONTROLLER_IMAGE_NAME }}"
assert attest_step["with"]["push-to-registry"] is True
assert attest_step["with"]["create-storage-record"] is False
assert controller_publish_steps[publish_index]["id"] == "publish"
assert "hosted-environment-identity-controller" not in publisher_script
janitor_steps = janitor_workflow["jobs"]["prune-stale-preview-namespaces"]["steps"]
janitor_mode_step = next(
    step for step in janitor_steps if step.get("id") == "certificate-identity"
)
assert_mode_step(janitor_mode_step, "preview janitor")
janitor_prune_step = next(
    step for step in janitor_steps if step.get("name") == "Prune stale preview namespaces"
)
janitor_runtime_writer = next(
    step
    for step in janitor_steps
    if step.get("name") == "Write trusted namespace-manager kubeconfig"
)
janitor_requester_step = next(
    step
    for step in janitor_steps
    if step.get("name") == "Write hosted identity requester kubeconfig"
)
janitor_verify_step = next(
    step for step in janitor_steps if step.get("name") == "Verify preview cluster access"
)
janitor_cleanup_step = next(
    step
    for step in janitor_steps
    if step.get("name") == "Remove hosted identity requester kubeconfig"
)
janitor_runtime_cleanup_step = next(
    step
    for step in janitor_steps
    if step.get("name") == "Remove preview runtime kubeconfig"
)
assert janitor_requester_step["with"] == {
    "content": "${{ secrets.TRUSTED_HOSTED_IDENTITY_REQUESTER_KUBECONFIG }}",
    "path": "${{ runner.temp }}/hosted-identity-requester.kubeconfig",
    "export-to-github-env": "false",
}
assert janitor_prune_step["env"]["HOSTED_IDENTITY_REQUESTER_KUBECONFIG"] == (
    "${{ runner.temp }}/hosted-identity-requester.kubeconfig"
)
assert janitor_runtime_writer["uses"] == "./.github/actions/write-kubeconfig"
assert janitor_runtime_writer["with"] == {
    "content": "${{ secrets.TRUSTED_HOSTED_PREVIEW_NAMESPACE_MANAGER_KUBECONFIG }}",
    "path": "${{ runner.temp }}/preview-namespace-manager.kubeconfig",
    "export-to-github-env": "false",
}
janitor_runtime_path_expression = "${{ runner.temp }}/preview-namespace-manager.kubeconfig"
for consumer in (janitor_verify_step, janitor_prune_step):
    assert consumer["env"]["KUBECONFIG"] == janitor_runtime_path_expression
    assert "${{ runner.temp }}/preview-kubeconfig.yaml" not in str(consumer)
assert "export HOSTED_IDENTITY_REQUESTER_KUBECONFIG=" not in janitor_prune_step["run"]
assert "${{ runner.temp }}/hosted-identity-requester.kubeconfig" not in janitor_prune_step["run"]
assert not any(
    step.get("name") == "Restore preview kubeconfig" for step in janitor_steps
)
assert janitor_steps.index(janitor_runtime_writer) < janitor_steps.index(
    janitor_verify_step
) < janitor_steps.index(janitor_mode_step) < janitor_steps.index(
    janitor_requester_step
) < janitor_steps.index(janitor_prune_step)
janitor_simple_prune_step = next(
    step for step in janitor_steps if step.get("name") == "Prune stale preview namespaces without certificate tooling"
)
assert janitor_verify_step["id"] == "cluster-access"
janitor_python_step = next(step for step in janitor_steps if step.get("id") == "canonical-python")
assert janitor_python_step["uses"] == "./.github/actions/setup-python"
assert janitor_python_step["with"] == {"requirements": "yaml"}
assert janitor_steps.index(janitor_python_step) < janitor_steps.index(janitor_verify_step)
assert not any(step.get("uses") == "./.github/actions/setup-helm" for step in janitor_steps)
assert janitor_requester_step["id"] == "requester-kubeconfig"
assert janitor_simple_prune_step["if"] == (
    "${{ failure() && steps.cluster-access.outcome == 'success' "
    "&& steps.canonical-python.outcome == 'success' && "
    "(steps.certificate-identity.outcome == 'failure' || steps.requester-kubeconfig.outcome == 'failure') }}"
)
assert set(janitor_simple_prune_step["env"]) == {"KUBECONFIG", "GH_TOKEN", "DEFAULT_BRANCH"}
assert janitor_simple_prune_step["env"]["KUBECONFIG"] == janitor_runtime_path_expression
assert janitor_simple_prune_step["run"].strip() == (
    "bash ./dev-tools/hosted/preview/prune-stale-preview-namespaces.sh --apply --retire-proof-retries"
)
assert janitor_steps.index(janitor_prune_step) < janitor_steps.index(
    janitor_simple_prune_step
) < janitor_steps.index(janitor_runtime_cleanup_step)
assert janitor_steps.index(janitor_cleanup_step) > janitor_steps.index(janitor_prune_step)
assert janitor_cleanup_step.get("if") == "${{ always() }}"
assert janitor_cleanup_step.get("run") == (
    'rm -f -- "$RUNNER_TEMP/hosted-identity-requester.kubeconfig"'
)
assert janitor_runtime_cleanup_step.get("if") == "${{ always() }}"
assert janitor_runtime_cleanup_step.get("run") == (
    'rm -f -- "$RUNNER_TEMP/preview-namespace-manager.kubeconfig"'
)
target_step = next(step for step in validate_job["steps"] if step.get("id") == "target")
target_script = target_step["run"]
assert target_script.count("validate-preview-artifact.py") == 3
assert target_script.count(
    'python3 ./dev-tools/hosted/preview/validate-preview-artifact.py'
) == 3
retry_rejection_step = next(
    step for step in validate_job["steps"]
    if step.get("name", "").startswith("Trusted preview retry rejected stale-head nonce-")
)
assert retry_rejection_step["name"] == (
    "Trusted preview retry rejected stale-head nonce-${{ steps.target.outputs.stale_head_retry_nonce }}"
)
assert retry_rejection_step["if"] == (
    "${{ steps.target.outputs.action == 'none' && steps.target.outputs.stale_head_retry_nonce != '' }}"
)
comparison_rejection_step = next(
    step for step in validate_job["steps"]
    if step.get("name", "").startswith("Trusted preview retry rejected stale-comparison nonce-")
)
assert comparison_rejection_step["name"] == (
    "Trusted preview retry rejected stale-comparison nonce-${{ steps.target.outputs.stale_comparison_retry_nonce }}"
)
assert comparison_rejection_step["if"] == (
    "${{ steps.target.outputs.action == 'none' && steps.target.outputs.stale_comparison_retry_nonce != '' }}"
)
ineligible_rejection_step = next(
    step for step in validate_job["steps"]
    if step.get("name", "").startswith("Trusted preview retry rejected ineligible nonce-")
)
assert ineligible_rejection_step["name"] == (
    "Trusted preview retry rejected ineligible nonce-${{ steps.target.outputs.ineligible_retry_nonce }}"
)
assert ineligible_rejection_step["if"] == (
    "${{ steps.target.outputs.action == 'none' && steps.target.outputs.ineligible_retry_nonce != '' }}"
)
assert '"$ARTIFACT_DIRECTORY/preview-metadata.json"' in target_script
assert '"$ARTIFACT_DIRECTORY/preview-rendered-sanitized.yaml"' in target_script
assert 'exposure-mode "$ARTIFACT_DIRECTORY/preview-rendered-sanitized.yaml"' in target_script
assert 'case "$exposure_mode" in' in target_script
assert 'private|public) ;;' in target_script
assert 'Private bridge proof requires hosted-controller identity.' in target_script
assert '"${{ steps.certificate-identity.outputs.mode }}"' in target_script
validator_invocations = [
    line.strip()
    for line in re.sub(r"[ \t]*\\\n[ \t]*", " ", target_script).splitlines()
    if line.strip().startswith(
        'python3 ./dev-tools/hosted/preview/validate-preview-artifact.py "$ARTIFACT_DIRECTORY/preview-metadata.json" '
    )
]
assert validator_invocations == [
    'python3 ./dev-tools/hosted/preview/validate-preview-artifact.py '
    '"$ARTIFACT_DIRECTORY/preview-metadata.json" '
    '"$ARTIFACT_DIRECTORY/preview-rendered-sanitized.yaml" '
    '"$GITHUB_REPOSITORY" "$SOURCE_RUN_ID" "$PR_NUMBER" "$base_sha" '
    '"$current_head_sha" "$merge_sha" "$effective_image_tag" '
    '"pr-${PR_NUMBER}.preview.firedevops.net" '
    '"${{ steps.certificate-identity.outputs.mode }}" "$SOURCE_RUN_ATTEMPT"'
], validator_invocations
assert target_script.count('download_source_artifact "$ARTIFACT_ID" "$ARTIFACT_KIND"') == 1
assert target_script.count('metadata_event="$(jq -r') == 1
workflow_run_start = target_script.index('if [[ "$EVENT_NAME" == workflow_run ]]; then')
destroy_branch_start = target_script.index(
    'elif [[ "$EVENT_NAME" == pull_request_target ]]; then', workflow_run_start
)
workflow_branch_end = target_script.index("\nfi\n", destroy_branch_start)
shared_head_guard = '[[ "$current_head_sha" == "$EXPECTED_HEAD_SHA" ]] || emit_no_action'
assert target_script.count(shared_head_guard) == 1
assert target_script.index(shared_head_guard) > workflow_branch_end
for label_fragment in (
    'labels_json="$(jq -c',
    'label_metadata="$(python3',
    '--operation deploy --state "$state"',
):
    label_index = target_script.index(label_fragment)
    assert workflow_run_start < label_index, label_fragment
for fragment in (
    '[[ -n "$WORKFLOW_RUN_ID" ]] || {',
    'workflow_run_json="$(gh api "repos/${GITHUB_REPOSITORY}/actions/runs/${SOURCE_RUN_ID}")"',
    "require_source_field path '.github/workflows/preview.yml'",
    'require_source_field conclusion success',
    'require_source_field repository "$GITHUB_REPOSITORY"',
    'require_source_field head-branch "$DEFAULT_BRANCH"',
    'expected_artifact_name="preview-${ARTIFACT_KIND}-pr-${PR_NUMBER}-${EXPECTED_HEAD_SHA}"',
    'canonical_artifacts="$(jq -c',
    'select(.expired == false)',
    'preview-render-pr-[1-9][0-9]{0,50}-[0-9a-fA-F]{40}-attempt-[1-9][0-9]*$',
    'and endswith("-attempt-" + $attempt)',
    'expected_artifact_name+="-attempt-${SOURCE_RUN_ATTEMPT}"',
    '--run-attempt "$SOURCE_RUN_ID" "$SOURCE_RUN_ATTEMPT" "after validating the pinned render artifact"',
    "[[ \"$(jq 'length' <<<\"$canonical_artifacts\")\" == 1 ]]",
    'mergeable="$(jq -r',
    'if (.mergeable | type) == "boolean" then (.mergeable | tostring) else "invalid" end',
    'if (.mergeable_state | type) == "string" then .mergeable_state else "invalid" end',
    'Ignoring lifecycle event because the current pull request is conflicting.',
    '[[ "$mergeable" == true && -n "$mergeable_state" && "$mergeable_state" != unknown && "$mergeable_state" != invalid ]] || emit_no_action',
    '--operation deploy --state "$state"',
    '[[ "$state" == closed ]] || emit_no_action',
    'Ignoring closed pull request because it has been reopened.',
    '[[ "$current_head_sha" == "$EXPECTED_HEAD_SHA" ]] || emit_no_action',
    'Ignoring stale lifecycle event for an earlier PR head.',
):
    assert fragment in target_script, fragment
assert 'if [[ "$ACTION" == deploy ]]' in target_script
assert not any(step.get("id") == "source" for step in validate_job["steps"])
source_script = target_script
assert 'render_run_id="${SOURCE_RUN_ID}"' not in source_script
assert 'if [[ -z "$render_run_id" ]]' not in source_script
assert 'actions/workflows/preview.yml/runs?' not in source_script
assert 'test -n "$render_run_id"' not in source_script
assert 'Missing workflow run id' in source_script
for source_field, expected in (
    ("conclusion", "success"),
    ("path", "'.github/workflows/preview.yml'"),
    ("repository", '"$GITHUB_REPOSITORY"'),
):
    assert f"require_source_field {source_field} {expected}" in source_script
assert "Expected %q; actual %q." in source_script

assert "resources/db/migration/.+\\\\.sql" in target_step["run"]
assert "java/db/migration/.+\\\\.java" in target_step["run"]
assert "kotlin/db/migration/.+\\\\.kt" in target_step["run"]

deploy_steps = jobs["deploy-runtime"]["steps"]
deploy_by_name = {
    step.get("name"): step for step in deploy_steps if isinstance(step, dict)
}
expected_artifact_call = {
    "name": "Download and validate source render artifact",
    "uses": "./.github/actions/download-validated-preview-artifact",
    "with": {
        "artifact-directory": "${{ runner.temp }}/preview-artifact",
        "artifact-id": "${{ needs.validate-target.outputs.artifact_id }}",
        "source-run-id": "${{ needs.validate-target.outputs.render_run_id }}",
        "source-run-attempt": "${{ needs.validate-target.outputs.render_run_attempt }}",
        "github-token": "${{ github.token }}",
        "repository": "${{ github.repository }}",
        "pr-number": "${{ needs.validate-target.outputs.pr_number }}",
        "base-sha": "${{ needs.validate-target.outputs.base_sha }}",
        "head-sha": "${{ needs.validate-target.outputs.head_sha }}",
        "merge-sha": "${{ needs.validate-target.outputs.merge_sha }}",
        "image-tag": "${{ needs.validate-target.outputs.image_tag }}",
        "preview-hostname": "${{ needs.validate-target.outputs.hostname }}",
        "certificate-identity-mode": "${{ needs.validate-target.outputs.certificate_identity_mode }}",
    },
}
for artifact_job_name in ("prepare-runtime", "deploy-runtime"):
    artifact_job_steps = jobs[artifact_job_name]["steps"]
    artifact_call = next(
        step
        for step in artifact_job_steps
        if step.get("name") == "Download and validate source render artifact"
    )
    expected_call = dict(expected_artifact_call)
    if artifact_job_name == "deploy-runtime":
        expected_call["if"] = "${{ steps.recheck-proof-retry.outputs.proceed == 'true' }}"
    assert artifact_call == expected_call, artifact_job_name
    trusted_checkout = next(
        step
        for step in artifact_job_steps
        if step.get("uses", "").startswith("actions/checkout@")
    )
    assert_immutable_action_pin(trusted_checkout, "actions/checkout")
    assert trusted_checkout["with"] == {
        "ref": "${{ github.event.repository.default_branch }}",
        "persist-credentials": False,
    }
    assert artifact_job_steps.index(trusted_checkout) < artifact_job_steps.index(
        artifact_call
    )
    if artifact_job_name == "deploy-runtime":
        assert (
            deploy_steps.index(trusted_checkout)
            < deploy_steps.index(canonical_python)
            < deploy_steps.index(deploy_by_name["Validate kubectl client/server skew"])
            < deploy_steps.index(deploy_by_name["Revalidate open PR before privileged deployment"])
            < deploy_steps.index(deploy_by_name["Recheck proof retry under the preview allocation lock"])
            < deploy_steps.index(artifact_call)
        )
assert trusted_source.count("./.github/actions/download-validated-preview-artifact") == 2
assert "actions/download-artifact@" not in trusted_source
active_request = deploy_by_name["Apply canonical Active request"]
assert active_request["run"] == (
    'bash ./dev-tools/hosted/shared/request-hosted-identity.sh "$IDENTITY_NAME" Active'
)
deploy_manager_write = deploy_by_name["Write trusted namespace-manager kubeconfig"]
assert deploy_manager_write["uses"] == "./.github/actions/write-kubeconfig"
assert deploy_manager_write["with"] == {
    "content": "${{ secrets.TRUSTED_HOSTED_PREVIEW_NAMESPACE_MANAGER_KUBECONFIG }}",
    "path": "${{ runner.temp }}/preview-namespace-manager.kubeconfig",
    "export-to-github-env": "false",
}
deploy_runtime_write = deploy_by_name["Write runtime kubeconfig"]
deploy_requester_write = deploy_by_name["Write requester kubeconfig"]
assert deploy_runtime_write["with"]["path"] == (
    "${{ runner.temp }}/preview-runtime.kubeconfig"
)
assert deploy_runtime_write["with"]["content"] == (
    "${{ secrets.TRUSTED_HOSTED_PREVIEW_RUNTIME_KUBECONFIG }}"
)
assert deploy_runtime_write["with"]["export-to-github-env"] == "false"
deploy_writer_write = deploy_by_name["Write standalone certificate-writer kubeconfig"]
assert deploy_writer_write["with"] == {
    "content": "${{ secrets.TRUSTED_HOSTED_STANDALONE_CERTIFICATE_KUBECONFIG }}",
    "path": "${{ runner.temp }}/standalone-certificate-writer.kubeconfig",
    "export-to-github-env": "false",
}
assert deploy_requester_write["with"] == {
    "content": "${{ secrets.TRUSTED_HOSTED_IDENTITY_REQUESTER_KUBECONFIG }}",
    "path": "${{ runner.temp }}/hosted-identity-requester.kubeconfig",
    "export-to-github-env": "false",
}
assert deploy_by_name["Apply canonical Active request"]["env"] == {
    "IDENTITY_NAME": "pr-${{ needs.validate-target.outputs.pr_number }}",
    "KUBECONFIG": "${{ runner.temp }}/hosted-identity-requester.kubeconfig",
}
assert (
    deploy_steps.index(deploy_manager_write)
    < deploy_steps.index(deploy_runtime_write)
    < deploy_steps.index(deploy_requester_write)
    < deploy_steps.index(active_request)
)
assert (
    deploy_steps.index(deploy_manager_write)
    < deploy_steps.index(deploy_by_name["Bind scoped runtime and certificate roles"])
    < deploy_steps.index(deploy_runtime_write)
)
deploy_requester_cleanup = deploy_by_name["Remove requester kubeconfig"]
assert deploy_requester_cleanup["if"] == "${{ always() }}"
assert deploy_requester_cleanup["run"] == (
    'rm -f -- "$RUNNER_TEMP/hosted-identity-requester.kubeconfig"'
)
assert deploy_steps.index(active_request) < deploy_steps.index(deploy_requester_cleanup)
assert "Remember preview runtime kubeconfig" not in deploy_by_name
assert "Restore preview runtime kubeconfig" not in deploy_by_name
runtime_kubeconfig_path = "${{ runner.temp }}/preview-runtime.kubeconfig"
runtime_kubeconfig_cleanup = 'rm -f -- "$RUNNER_TEMP/preview-runtime.kubeconfig"\n'
runtime_kubeconfig_marker = '"$RUNNER_TEMP/preview-runtime.kubeconfig"'
manager_kubeconfig_path = "${{ runner.temp }}/preview-namespace-manager.kubeconfig"
manager_kubeconfig_cleanup = 'rm -f -- "$RUNNER_TEMP/preview-namespace-manager.kubeconfig"'
manager_kubeconfig_marker = '"$RUNNER_TEMP/preview-namespace-manager.kubeconfig"'
runtime_kubeconfig_jobs = set()
for job_name, job in jobs.items():
    steps = job.get("steps", [])
    writes = [
        step
        for step in steps
        if isinstance(step, dict)
        and isinstance(step.get("with"), dict)
        and step["with"].get("path") == runtime_kubeconfig_path
    ]
    if not writes:
        continue
    runtime_kubeconfig_jobs.add(job_name)
    assert len(writes) == 1, job_name
    cleanup = next(step for step in steps if step.get("name") == "Remove runtime kubeconfig")
    assert cleanup["if"] == "${{ always() }}", job_name
    if job_name == "deploy-runtime":
        assert runtime_kubeconfig_marker in cleanup["run"], job_name
        assert manager_kubeconfig_marker in cleanup["run"], job_name
    else:
        assert cleanup["run"] == runtime_kubeconfig_cleanup, job_name
    assert steps[-1] == cleanup, job_name
assert runtime_kubeconfig_jobs == {"deploy-runtime", "verify-runtime"}
manager_kubeconfig_jobs = set()
for job_name, job in jobs.items():
    steps = job.get("steps", [])
    writes = [
        step
        for step in steps
        if isinstance(step, dict)
        and isinstance(step.get("with"), dict)
        and step["with"].get("path") == manager_kubeconfig_path
    ]
    if not writes:
        continue
    manager_kubeconfig_jobs.add(job_name)
    cleanup = next(
        step for step in steps if step.get("name") == "Remove runtime kubeconfig"
    )
    assert cleanup["if"] == "${{ always() }}", job_name
    if job_name == "destroy-runtime":
        assert cleanup["run"] == manager_kubeconfig_cleanup, job_name
    else:
        assert manager_kubeconfig_marker in cleanup["run"], job_name
assert manager_kubeconfig_jobs == {
    "deploy-runtime", "publish-preview-proof", "destroy-runtime"
}
assert "Set up Helm" not in deploy_by_name
assert not any(
    "migration" in step.get("name", "").lower() for step in deploy_steps
)
assert jobs["deploy-runtime"]["needs"] == ["validate-target", "prepare-runtime"]
assert "needs.prepare-runtime.result == 'success'" in jobs["deploy-runtime"]["if"]
prune_stale_step_index = next(
    index
    for index, step in enumerate(deploy_steps)
    if step.get("name") == "Prune stale runtime namespaces"
)
capacity_reclaim_step_index = next(
    index
    for index, step in enumerate(deploy_steps)
    if step.get("name") == "Enforce priority-aware preview capacity"
)
clean_delete_step_index = next(
    index
    for index, step in enumerate(deploy_steps)
    if step.get("name") == "Delete exact preview runtime namespace before recreate"
)
requested_step_index = next(
    index
    for index, step in enumerate(deploy_steps)
    if step.get("name") == "Create and annotate exact preview runtime namespace"
)
assert (
    prune_stale_step_index
    < capacity_reclaim_step_index
    < clean_delete_step_index
    < requested_step_index
)
clean_revalidate_step_index = next(
    index
    for index, step in enumerate(deploy_steps)
    if step.get("name") == "Revalidate exact PR target before clean runtime redeploy"
)
allocate_port_step_index = next(
    index
    for index, step in enumerate(deploy_steps)
    if step.get("name") == "Allocate stable preview Telnet port"
)
apply_step_index = next(
    index
    for index, step in enumerate(deploy_steps)
    if step.get("name") == "Apply validated PR runtime artifact"
)
deployed_step_index = next(
    index
    for index, step in enumerate(deploy_steps)
    if step.get("name") == "Record exact deployed preview tuple"
)
assert (
    allocate_port_step_index
    < clean_revalidate_step_index
    < clean_delete_step_index
    < requested_step_index
    < apply_step_index
    < deployed_step_index
)
clean_revalidate = deploy_by_name[
    "Revalidate exact PR target before clean runtime redeploy"
]
assert clean_revalidate["env"] == {
    "GH_TOKEN": "${{ github.token }}",
    "SOURCE_RUN_ID": "${{ needs.validate-target.outputs.render_run_id }}",
    "SOURCE_RUN_ATTEMPT": "${{ needs.validate-target.outputs.render_run_attempt }}",
    "PR_NUMBER": "${{ needs.validate-target.outputs.pr_number }}",
    "EXPECTED_HEAD_SHA": "${{ needs.validate-target.outputs.head_sha }}",
    "EXPECTED_BASE_SHA": "${{ needs.validate-target.outputs.base_sha }}",
    "EXPECTED_MERGE_SHA": "${{ needs.validate-target.outputs.merge_sha }}",
}
clean_revalidate_run = clean_revalidate["run"]
assert clean_revalidate_run.index(
    "bash ./dev-tools/hosted/preview/revalidate-preview-deploy.sh"
) < clean_revalidate_run.index(
    "bash ./dev-tools/hosted/preview/revalidate-preview-source-binding.sh"
)
proof_retry_recheck = deploy_by_name["Recheck proof retry under the preview allocation lock"]
assert proof_retry_recheck["id"] == "recheck-proof-retry"
assert proof_retry_recheck["env"]["RETRY_NAMESPACE_UID"] == (
    "${{ needs.validate-target.outputs.proof_retry_namespace_uid }}"
)
assert "check-preview-proof-retry.sh" in proof_retry_recheck["run"]
for guarded_step in (
    "Revalidate exact PR source binding before privileged mutations",
    "Prune stale runtime namespaces",
    "Enforce priority-aware preview capacity",
):
    assert list(deploy_by_name).index(proof_retry_recheck["name"]) < list(
        deploy_by_name
    ).index(guarded_step)
    assert deploy_by_name[guarded_step]["if"] == (
        "${{ steps.recheck-proof-retry.outputs.proceed == 'true' }}"
    )
assert list(deploy_by_name).index(
    "Revalidate exact PR source binding before privileged mutations"
) < list(deploy_by_name).index("Prune stale runtime namespaces")
clean_delete = deploy_by_name["Delete exact preview runtime namespace before recreate"]
assert clean_delete["env"] == {
    "KUBECONFIG": "${{ runner.temp }}/preview-namespace-manager.kubeconfig",
    "PREVIEW_EXPECTED_NAMESPACE_UID": "${{ needs.validate-target.outputs.proof_retry_namespace_uid }}",
    "RUNTIME_NAMESPACE": "${{ needs.validate-target.outputs.namespace }}",
    "PR_NUMBER": "${{ needs.validate-target.outputs.pr_number }}",
}
assert '[[ "$RUNTIME_NAMESPACE" == "pr-${PR_NUMBER}" ]] || {' in clean_delete[
    "run"
]
assert (
    'bash ./dev-tools/hosted/shared/delete-hosted-namespace.sh \\\n'
    '  "$RUNTIME_NAMESPACE" "$RUNTIME_NAMESPACE"'
) in clean_delete["run"]
create_step = deploy_by_name["Create and annotate exact preview runtime namespace"]
# If the locked recheck reports proceed=false, capacity allocation never runs.
# Its absent allocation output must also block both Namespace mutations.
for namespace_mutation in (clean_delete, create_step):
    assert namespace_mutation["if"] == "${{ steps.allocate-capacity.outputs.allocation_status == 'allocated' }}"
assert create_step["env"]["ALLOCATED_TELNET_PORT"] == (
    "${{ steps.allocate-telnet-port.outputs.port }}"
)
assert create_step["env"]["ALLOCATION_TIMESTAMP"] == (
    "${{ steps.allocate-capacity.outputs.allocation_timestamp }}"
)
assert "proof_retry_" not in create_step["run"]
assert "Capture exact proof-retry record before namespace recreation" not in deploy_by_name
standalone_grpc_shared = deploy_by_name["Prepare standalone shared gRPC TLS secret"]
standalone_grpc_certificates = deploy_by_name["Prepare standalone gRPC certificates"]
standalone_grpc = deploy_by_name["Prepare standalone gRPC TLS secret"]
standalone_certificates = deploy_by_name["Prepare standalone transport certificates"]
standalone_secret_wait = deploy_by_name["Wait for standalone transport Secret projections"]
assert standalone_grpc_shared["env"] == {
    "KUBECONFIG": "${{ runner.temp }}/preview-runtime.kubeconfig",
    "RUNTIME_NAMESPACE": "${{ needs.validate-target.outputs.namespace }}"
}
assert standalone_grpc_shared["run"].splitlines() == [
    "set -euo pipefail",
    'bash ./dev-tools/hosted/shared/ensure-grpc-tls-secret.sh --shared-only "$RUNTIME_NAMESPACE"',
]
assert standalone_grpc_certificates["env"] == {
    "KUBECONFIG": "${{ runner.temp }}/standalone-certificate-writer.kubeconfig",
    "RUNTIME_NAMESPACE": "${{ needs.validate-target.outputs.namespace }}"
}
assert standalone_grpc_certificates["run"].splitlines() == [
    "set -euo pipefail",
    'bash ./dev-tools/hosted/shared/ensure-standalone-grpc-certificates.sh "$RUNTIME_NAMESPACE"',
]
assert standalone_grpc["if"] == (
    "${{ needs.validate-target.outputs.certificate_identity_mode == 'standalone' && "
    "steps.allocate-capacity.outputs.allocation_status == 'allocated' }}"
)
assert standalone_grpc["env"] == {
    "KUBECONFIG": "${{ runner.temp }}/preview-runtime.kubeconfig",
    "RUNTIME_NAMESPACE": "${{ needs.validate-target.outputs.namespace }}"
}
assert standalone_certificates["env"] == {
    "KUBECONFIG": "${{ runner.temp }}/standalone-certificate-writer.kubeconfig",
    "RUNTIME_NAMESPACE": "${{ needs.validate-target.outputs.namespace }}"
}
assert standalone_grpc["run"].splitlines() == [
    "set -euo pipefail",
    'bash ./dev-tools/hosted/shared/ensure-grpc-tls-secret.sh "$RUNTIME_NAMESPACE"',
]
assert standalone_certificates["run"].splitlines() == [
    "set -euo pipefail",
    'bash ./dev-tools/hosted/preview/ensure-standalone-transport-certificates.sh "$RUNTIME_NAMESPACE"',
]
assert standalone_secret_wait["if"] == (
    "${{ needs.validate-target.outputs.certificate_identity_mode == 'standalone' && "
    "steps.allocate-capacity.outputs.allocation_status == 'allocated' }}"
)
assert standalone_secret_wait["env"] == {
    "KUBECONFIG": "${{ runner.temp }}/preview-runtime.kubeconfig",
    "RUNTIME_NAMESPACE": "${{ needs.validate-target.outputs.namespace }}"
}
assert standalone_secret_wait["run"].splitlines() == [
    "set -euo pipefail",
    "bash ./dev-tools/hosted/preview/ensure-standalone-transport-certificates.sh \\",
    "  --wait \"$RUNTIME_NAMESPACE\"",
]
assert (
    requested_step_index
    < deploy_steps.index(standalone_grpc_shared)
    < deploy_steps.index(standalone_grpc_certificates)
    < deploy_steps.index(standalone_grpc)
    < deploy_steps.index(standalone_certificates)
    < deploy_steps.index(standalone_secret_wait)
    < apply_step_index
)
apply_step = deploy_steps[apply_step_index]
deployed_step = deploy_steps[deployed_step_index]
assert apply_step["id"] == "deploy-runtime-artifact"
assert deployed_step["if"] == (
    "${{ steps.allocate-capacity.outputs.allocation_status == 'allocated' && "
    "steps.deploy-runtime-artifact.outcome == 'success' }}"
)
assert "firemud.dev/last-preview-head-sha=${HEAD_SHA}" in deployed_step["run"]
runtime_uid_step = deploy_by_name["Record exact deployed runtime Namespace UID"]
runtime_uid_step_index = deploy_steps.index(runtime_uid_step)
assert runtime_uid_step["id"] == "record-runtime-namespace-uid"
assert runtime_uid_step["if"] == (
    "${{ steps.allocate-capacity.outputs.allocation_status == 'allocated' && "
    "steps.deploy-runtime-artifact.outcome == 'success' }}"
)
assert runtime_uid_step["env"] == {
    "KUBECONFIG": "${{ runner.temp }}/preview-namespace-manager.kubeconfig",
    "RUNTIME_NAMESPACE": "${{ needs.validate-target.outputs.namespace }}",
    "PR_NUMBER": "${{ needs.validate-target.outputs.pr_number }}",
    "EXPECTED_BASE_SHA": "${{ needs.validate-target.outputs.base_sha }}",
    "EXPECTED_HEAD_SHA": "${{ needs.validate-target.outputs.head_sha }}",
    "EXPECTED_MERGE_SHA": "${{ needs.validate-target.outputs.merge_sha }}",
    "EXPECTED_IMAGE_TAG": "${{ needs.validate-target.outputs.image_tag }}",
}
assert deployed_step_index < runtime_uid_step_index
runtime_uid_run = runtime_uid_step["run"]
for required in (
    'kubectl get namespace "$RUNTIME_NAMESPACE" --ignore-not-found -o json',
    '"firemud.dev/preview"',
    '"firemud.dev/pr-number"',
    '"firemud.dev/requested-preview-base-sha"',
    '"firemud.dev/requested-preview-head-sha"',
    '"firemud.dev/requested-preview-merge-sha"',
    '"firemud.dev/requested-preview-image-tag"',
    '"firemud.dev/last-preview-base-sha"',
    '"firemud.dev/last-preview-head-sha"',
    '"firemud.dev/last-preview-merge-sha"',
    '"firemud.dev/last-preview-image-tag"',
    'echo "uid=$runtime_uid" >> "$GITHUB_OUTPUT"',
):
    assert required in runtime_uid_run, required
privileged_validation_guards = {
    "Allocate stable preview Telnet port": (
        ('[[ "$port" =~ ^32(00[0-9]|01[0-5])$ ]] || {', "Invalid allocated Telnet port"),
    ),
    "Create and annotate exact preview runtime namespace": (
        ('[[ "$RUNTIME_NAMESPACE" == "pr-${PR_NUMBER}" ]] || {', "Invalid preview runtime namespace"),
        (
            '[[ "$ALLOCATION_TIMESTAMP" =~ ^[0-9]{4}-[0-9]{2}-[0-9]{2}T[^[:space:]]+Z$ ]] || {',
            "Invalid allocation timestamp",
        ),
    ),
    "Record exact deployed preview tuple": (
        ('[[ "$RUNTIME_NAMESPACE" == "pr-${PR_NUMBER}" ]] || {', "Invalid preview runtime namespace"),
        ('for sha_name in BASE_SHA HEAD_SHA MERGE_SHA; do', "Invalid preview ${sha_label} SHA"),
        ('[[ "$IMAGE_TAG" =~ ^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$ ]] || {', "Invalid preview image tag"),
    ),
}
for step_name, guards in privileged_validation_guards.items():
    step_run = deploy_by_name[step_name]["run"]
    for predicate, error_title in guards:
        assert predicate in step_run
        assert f"::error title={error_title}::" in step_run
deployed_tuple_run = deploy_by_name["Record exact deployed preview tuple"]["run"]
assert 'sha_label="${sha_name%_SHA}"' in deployed_tuple_run
assert 'sha_label="${sha_label,,}"' in deployed_tuple_run
inject_step = deploy_by_name["Inject trusted allocated Telnet port"]["run"]
assert '"$RUNTIME_NAMESPACE" "$TELNET_PORT"' in inject_step
assert '"${{ needs.validate-target.outputs.certificate_identity_mode }}"' in inject_step
assert '"${{ needs.validate-target.outputs.exposure_mode }}"' in inject_step
assert '"$EXPOSURE_MODE"' in inject_step
telnet_port_resolver_call = (
    'bash ./dev-tools/hosted/preview/resolve-preview-telnet-port.sh \\\n'
    '  "$EXPOSURE_MODE" "$ALLOCATED_TELNET_PORT"'
)
for step_name in (
    "Create and annotate exact preview runtime namespace",
    "Inject trusted allocated Telnet port",
    "Apply validated PR runtime artifact",
):
    assert deploy_by_name[step_name]["run"].count(telnet_port_resolver_call) == 1
assert telnet_port_resolver.is_file()
assert telnet_port_resolver.stat().st_mode & 0o111
assert subprocess.run(
    ["bash", str(telnet_port_resolver), "private", ""],
    capture_output=True,
    text=True,
    check=True,
).stdout == "0\n"
assert subprocess.run(
    ["bash", str(telnet_port_resolver), "public", "32015"],
    capture_output=True,
    text=True,
    check=True,
).stdout == "32015\n"
for arguments, expected_error in (
    (("untrusted", "32000"), "Invalid preview exposure mode"),
    (("public", "31999"), "Invalid allocated Telnet port"),
    (("public", "32016"), "Invalid allocated Telnet port"),
):
    result = subprocess.run(
        ["bash", str(telnet_port_resolver), *arguments],
        capture_output=True,
        text=True,
    )
    assert result.returncode != 0
    assert expected_error in result.stderr
for step_name in ("Allocate stable preview Telnet port",):
    assert "actual value was ${" in deploy_by_name[step_name]["run"]
assert "Validate trusted preview runtime target" not in deploy_by_name
assert "Final revalidate open PR before server dry-run and apply" not in deploy_by_name
apply_run = apply_step["run"]
target_validation = (
    'runtime-target "$ARTIFACT_PATH" "$RUNTIME_NAMESPACE" "$TELNET_PORT"'
)
revalidate_target = "bash ./dev-tools/hosted/preview/revalidate-preview-deploy.sh"
assert apply_step["env"]["GH_TOKEN"] == "${{ github.token }}"
assert apply_step["env"]["PR_NUMBER"] == "${{ needs.validate-target.outputs.pr_number }}"
assert apply_step["env"]["EXPECTED_HEAD_SHA"] == "${{ needs.validate-target.outputs.head_sha }}"
assert apply_step["env"]["EXPECTED_BASE_SHA"] == "${{ needs.validate-target.outputs.base_sha }}"
assert apply_step["env"]["EXPECTED_MERGE_SHA"] == "${{ needs.validate-target.outputs.merge_sha }}"
assert apply_run.count(target_validation) == 1
assert '"${{ needs.validate-target.outputs.certificate_identity_mode }}"' in apply_run
assert '"${{ needs.validate-target.outputs.exposure_mode }}"' in apply_run
assert apply_run.count(revalidate_target) == 1, apply_run.count(revalidate_target)
source_binding_helper = (
    "bash ./dev-tools/hosted/preview/revalidate-preview-source-binding.sh"
)
assert trusted_source.count(source_binding_helper) == 10
assert create_step["run"].index(source_binding_helper) < create_step["run"].index("kubectl create namespace")
assert '"before recreating the preview namespace" "$SOURCE_RUN_ID" "$SOURCE_RUN_ATTEMPT"' in create_step["run"]
assert trusted_source.count('pull_request_json="$(gh api "repos/${GITHUB_REPOSITORY}/pulls/${PR_NUMBER}")"') == 1
assert "current_pull_request_json" not in trusted_source
assert "(.head.repo.full_name == $repository)" not in trusted_source
for stage in (
    "before privileged runtime mutation",
    "before clean runtime redeploy",
    "before the identity request",
):
    assert stage in trusted_source
dry_run = "kubectl apply --dry-run=server"
actual_apply = "kubectl apply --server-side"
validation_position = apply_run.index(target_validation)
first_revalidation = apply_run.index(revalidate_target)
dry_run_position = apply_run.index(dry_run)
final_eligible_binding = apply_run.index(source_binding_helper + " --deploy-eligibility")
actual_apply_position = apply_run.index(actual_apply)
first_source_binding = apply_run.index(source_binding_helper)
assert (
    validation_position
    < first_source_binding
    < dry_run_position
    < final_eligible_binding
    < apply_run.index('"immediately before applying the preview runtime" "$SOURCE_RUN_ID" "$SOURCE_RUN_ATTEMPT"')
    < actual_apply_position
)
apply_lines = []
for line in apply_run.splitlines():
    stripped = line.strip()
    if stripped == revalidate_target + " \\":
        apply_lines.append(stripped)
    elif stripped == '"$PR_NUMBER" "$EXPECTED_HEAD_SHA"':
        apply_lines.append(stripped)
    elif dry_run in stripped:
        apply_lines.append(dry_run)
    elif actual_apply in stripped:
        apply_lines.append(actual_apply)
dry_run_line = next(index for index, line in enumerate(apply_lines) if dry_run in line)
actual_apply_line = next(index for index, line in enumerate(apply_lines) if actual_apply in line)
assert apply_lines[dry_run_line - 2] == revalidate_target + " \\"
assert apply_lines[dry_run_line - 1] == '"$PR_NUMBER" "$EXPECTED_HEAD_SHA"'
assert actual_apply_line == dry_run_line + 1
assert apply_run.count(source_binding_helper) == 2
assert apply_run.splitlines()[-2].strip() == (
    '"immediately before applying the preview runtime" "$SOURCE_RUN_ID" "$SOURCE_RUN_ATTEMPT"'
)
for fence_name in (
    "Revalidate exact PR source binding before privileged mutations",
    "Enforce priority-aware preview capacity",
    "Revalidate exact PR target before clean runtime redeploy",
    "Create and annotate exact preview runtime namespace",
    "Revalidate open PR before Active request",
    "Apply validated PR runtime artifact",
):
    fence = deploy_by_name[fence_name]
    assert fence["env"]["SOURCE_RUN_ID"] == "${{ needs.validate-target.outputs.render_run_id }}"
    assert fence["env"]["SOURCE_RUN_ATTEMPT"] == "${{ needs.validate-target.outputs.render_run_attempt }}"
    assert '"$SOURCE_RUN_ID" "$SOURCE_RUN_ATTEMPT"' in fence["run"]
assert apply_run.count('current_pull_request_json') == 0

capacity_unavailable = next(
    step
    for step in deploy_steps
    if step.get("name") == "Publish trusted preview unavailable capacity"
)
assert capacity_unavailable["id"] == "publish-capacity-unavailable"
assert capacity_unavailable["if"] == (
    "${{ steps.allocate-capacity.outputs.allocation_status == 'unavailable' }}"
)

deploy_failure = next(
    step
    for step in deploy_steps
    if step.get("name") == "Publish trusted preview deployment failure"
)
assert deploy_failure["if"] == (
    "${{ !cancelled() && failure() && steps.deploy-checkout.outcome == 'success' && "
    "steps.recheck-deployment-failure.outputs.suppress_failure != 'true' && "
    "(needs.validate-target.outputs.proof_retry_namespace_uid == '' || "
    "steps.recheck-proof-retry.outputs.proceed == 'true' || "
    "steps.recheck-deployment-failure.outputs.proceed == 'true' || "
    "(steps.setup-deployment-gh.outcome == 'failure' || "
    "steps.setup-deployment-kubectl.outcome == 'failure' || "
    "steps.write-deployment-kubeconfig.outcome == 'failure')) && "
    "(steps.allocate-capacity.outputs.allocation_status != 'unavailable' || "
    "steps.publish-capacity-unavailable.outcome == 'failure') }}"
), deploy_failure["if"]
assert_immutable_action_pin(deploy_failure, "actions/github-script")
assert deploy_failure["env"] == {
    "PREVIEW_PROOF_UNKNOWN": (
        "${{ steps.recheck-deployment-failure.outputs.proof_unknown == 'true' || "
        "(steps.recheck-deployment-failure.outcome != 'success' && "
        "(steps.setup-deployment-gh.outcome == 'failure' || "
        "steps.setup-deployment-kubectl.outcome == 'failure' || "
        "steps.write-deployment-kubeconfig.outcome == 'failure')) }}"
    ),
    "SOURCE_RUN_ID": "${{ needs.validate-target.outputs.render_run_id }}",
    "SOURCE_RUN_ATTEMPT": "${{ needs.validate-target.outputs.render_run_attempt }}",
    "PREVIEW_PR_NUMBER": "${{ needs.validate-target.outputs.pr_number }}",
    "PREVIEW_HEAD_SHA": "${{ needs.validate-target.outputs.head_sha }}",
    "PREVIEW_BASE_SHA": "${{ needs.validate-target.outputs.base_sha }}",
    "PREVIEW_MERGE_SHA": "${{ needs.validate-target.outputs.merge_sha }}",
    "PREVIEW_IMAGE_TAG": "${{ needs.validate-target.outputs.image_tag }}",
    "PREVIEW_HOSTNAME": "${{ needs.validate-target.outputs.hostname }}",
    "PREVIEW_EXPOSURE_MODE": "${{ needs.validate-target.outputs.exposure_mode }}",
}
deploy_failure_script = deploy_failure["with"]["script"]
for fragment in (
    'mode: "failure"',
    'markerPolicy: process.env.PREVIEW_PROOF_UNKNOWN === "true" ? "preparation-diagnostic" : "replace"',
    'statePolicy: "expected-open"',
    'telnetPort: "unavailable"',
    'failureStage: "deploy-runtime"',
    'requireCurrentSourceAttempt: true',
):
    assert fragment in deploy_failure_script, fragment

runtime_rollout_call = (
    'bash ./dev-tools/hosted/shared/wait-for-hosted-runtime-rollouts.sh'
)
rollout_steps = jobs["verify-runtime"]["steps"]
rollout_step = next(
    step for step in rollout_steps if step.get("name") == "Wait for runtime rollouts"
)
assert rollout_step["run"].count(runtime_rollout_call) == 1
assert '"$RUNTIME_NAMESPACE" 120' in rollout_step["run"]
assert "for deployment in" not in rollout_step["run"]
assert "rollout status" not in rollout_step["run"]

assert "concurrency" not in jobs["prepare-runtime"]
assert "concurrency" not in jobs["verify-runtime"]
for job_name in (
    "deploy-runtime", "publish-preparation-failure", "publish-preview-proof", "destroy-runtime", "retire-identity"
):
    assert jobs[job_name]["concurrency"] == {
        "group": "preview-allocation-lifecycle",
        "cancel-in-progress": False,
        "queue": "max",
    }
assert (
    "# destroy-runtime releases this lifecycle lock; retire-identity reacquires it "
    "and rechecks identity before retirement."
) in trusted_source
prepare_by_name = {
    step.get("name"): step
    for step in jobs["prepare-runtime"]["steps"]
    if isinstance(step, dict)
}
prepare_steps = jobs["prepare-runtime"]["steps"]
prepare_migration_gate = prepare_by_name[
    "Block unproven PR schema migration before image preparation"
]
assert prepare_migration_gate["if"] == (
    "${{ needs.validate-target.outputs.v2_schema_migration_change == 'true' }}"
)
assert "Stop before waiting for or reclaiming preview capacity" in prepare_migration_gate[
    "run"
]
prepare_migration_gate_index = prepare_steps.index(prepare_migration_gate)
image_wait_index = next(
    index
    for index, step in enumerate(prepare_steps)
    if step.get("name") == "Wait for tested PR merge runtime images"
)
base_image_wait_index = next(
    index
    for index, step in enumerate(prepare_steps)
    if step.get("name") == "Wait for immutable base runtime images"
)
prepare_source_binding = prepare_by_name["Revalidate exact PR source binding before image wait"]
assert prepare_source_binding["env"]["SOURCE_RUN_ID"] == "${{ needs.validate-target.outputs.render_run_id }}"
assert prepare_source_binding["env"]["SOURCE_RUN_ATTEMPT"] == "${{ needs.validate-target.outputs.render_run_attempt }}"
assert '--deploy-eligibility' in prepare_source_binding["run"]
assert '--run-attempt "$SOURCE_RUN_ID" "$SOURCE_RUN_ATTEMPT"' in prepare_source_binding["run"]
assert prepare_steps.index(prepare_source_binding) < min(image_wait_index, base_image_wait_index)
assert prepare_migration_gate_index < image_wait_index
assert prepare_migration_gate_index < base_image_wait_index
assert "Wait for tested PR merge runtime images" in prepare_by_name
assert "Wait for tested PR merge runtime images" not in deploy_by_name
assert "Wait for exact controller identity readiness" not in deploy_by_name
assert "Wait for runtime rollouts before operator validation" not in deploy_by_name

preparation_failure = jobs["publish-preparation-failure"]
assert preparation_failure["needs"] == ["validate-target", "prepare-runtime"]
assert preparation_failure["if"] == (
    "${{ !cancelled() && needs.validate-target.outputs.action == 'deploy' "
    "&& needs.prepare-runtime.result == 'failure' }}"
)
preparation_failure_steps = {
    step.get("name"): step for step in preparation_failure["steps"]
}
preparation_failure_check = preparation_failure_steps[
    "Recheck proof retry before publishing preparation failure"
]
preparation_failure_comment = preparation_failure_steps[
    "Publish trusted preview preparation failure"
]
assert list(preparation_failure_steps).index(preparation_failure_check["name"]) < list(
    preparation_failure_steps
).index(preparation_failure_comment["name"])
assert "check-preview-proof-retry.sh" in preparation_failure_check["run"]
assert "proof-missing) echo 'proceed=true'" in preparation_failure_check["run"]
assert "proof-complete|namespace-changed)" in preparation_failure_check["run"]
assert preparation_failure_check["env"]["RETRY_NAMESPACE_UID"] == (
    "${{ needs.validate-target.outputs.proof_retry_namespace_uid }}"
)
assert preparation_failure["concurrency"]["group"] == "preview-allocation-lifecycle"
assert "if" not in preparation_failure_check
assert preparation_failure["steps"][0]["id"] == "preparation-failure-checkout"
assert preparation_failure_steps["Set up kubectl for preparation failure proof check"]["id"] == (
    "preparation-failure-kubectl"
)
assert preparation_failure_steps["Write namespace-manager kubeconfig for preparation failure proof check"]["id"] == (
    "preparation-failure-kubeconfig"
)
setup_failure = (
    "steps.preparation-failure-kubectl.outcome == 'failure' || "
    "steps.preparation-failure-kubeconfig.outcome == 'failure'"
)
assert preparation_failure_comment["if"] == (
    "${{ !cancelled() && steps.preparation-failure-checkout.outcome == 'success' && "
    "(steps.recheck-preparation-failure.outputs.proceed == 'true' || " + setup_failure + ") }}"
)
assert "proof_unknown=true" in preparation_failure_check["run"]
assert preparation_failure_comment["env"]["PREVIEW_PROOF_UNKNOWN"] == (
    "${{ steps.recheck-preparation-failure.outputs.proof_unknown == 'true' || " + setup_failure + " }}"
)
assert '"preparation-diagnostic" : "replace"' in preparation_failure_comment["with"]["script"]
assert preparation_failure_comment["name"] not in prepare_by_name
assert_immutable_action_pin(preparation_failure_comment, "actions/github-script")
for source_input in ("SOURCE_RUN_ID", "SOURCE_RUN_ATTEMPT"):
    assert preparation_failure_comment["env"][source_input] == deploy_failure["env"][source_input]
for fragment in (
    'mode: "failure"',
    'statePolicy: "expected-open"',
    'failureStage: "prepare-runtime"',
    'requireCurrentSourceAttempt: true',
):
    assert fragment in preparation_failure_comment["with"]["script"], fragment

verify_steps = jobs["verify-runtime"]["steps"]
verify_by_name = {
    step.get("name"): step for step in verify_steps if isinstance(step, dict)
}
proof_steps = jobs["publish-preview-proof"]["steps"]
proof_by_name = {
    step.get("name"): step for step in proof_steps if isinstance(step, dict)
}
for publisher in (
    preparation_failure_comment,
    deploy_by_name["Publish trusted preview unavailable capacity"],
    deploy_by_name["Publish trusted preview deployment failure"],
    verify_by_name["Publish trusted preview deployment state"],
    proof_by_name["Publish trusted preview success"],
    verify_by_name["Publish trusted preview verification failure"],
):
    assert publisher["env"]["PREVIEW_BASE_SHA"] == (
        "${{ needs.validate-target.outputs.base_sha }}"
    )
    assert publisher["env"]["PREVIEW_MERGE_SHA"] == (
        "${{ needs.validate-target.outputs.merge_sha }}"
    )
verify_head_step_index = next(
    index
    for index, step in enumerate(verify_steps)
    if step.get("name") == "Revalidate open PR before runtime verification"
)
capture_uid_step_index = next(
    index
    for index, step in enumerate(verify_steps)
    if step.get("name") == "Capture exact runtime Namespace UID before verification"
)
capture_uid_step = verify_by_name[
    "Capture exact runtime Namespace UID before verification"
]
assert capture_uid_step_index == verify_head_step_index + 1
assert capture_uid_step["id"] == "capture-runtime-namespace"
assert capture_uid_step["env"] == {
    "PR_NUMBER": "${{ needs.validate-target.outputs.pr_number }}",
    "EXPECTED_BASE_SHA": "${{ needs.validate-target.outputs.base_sha }}",
    "EXPECTED_HEAD_SHA": "${{ needs.validate-target.outputs.head_sha }}",
    "EXPECTED_MERGE_SHA": "${{ needs.validate-target.outputs.merge_sha }}",
    "EXPECTED_IMAGE_TAG": "${{ needs.validate-target.outputs.image_tag }}",
    "RUNTIME_NAMESPACE": "${{ needs.validate-target.outputs.namespace }}",
    "EXPECTED_DEPLOYED_RUNTIME_NAMESPACE_UID": (
        "${{ needs.deploy-runtime.outputs.runtime_namespace_uid }}"
    ),
}
capture_uid_run = capture_uid_step["run"]
for required in (
    'kubectl get namespace "$RUNTIME_NAMESPACE" --ignore-not-found -o json',
    '"firemud.dev/preview"',
    '"firemud.dev/pr-number"',
    '"firemud.dev/requested-preview-base-sha"',
    '"firemud.dev/requested-preview-head-sha"',
    '"firemud.dev/requested-preview-merge-sha"',
    '"firemud.dev/requested-preview-image-tag"',
    '"firemud.dev/last-preview-base-sha"',
    '"firemud.dev/last-preview-head-sha"',
    '"firemud.dev/last-preview-merge-sha"',
    '"firemud.dev/last-preview-image-tag"',
    '"$runtime_uid" == "$EXPECTED_DEPLOYED_RUNTIME_NAMESPACE_UID"',
    'echo "uid=$runtime_uid" >> "$GITHUB_OUTPUT"',
):
    assert required in capture_uid_run, required
runtime_port_run = verify_by_name["Read allocated TCP port"]["run"]
assert verify_by_name["Read allocated TCP port"]["if"] == (
    "${{ needs.validate-target.outputs.exposure_mode == 'public' }}"
)
assert "::error title=Invalid runtime Telnet port::" in runtime_port_run
assert "actual value was ${port:-empty}." in runtime_port_run
verify_success_index = next(
    index
    for index, step in enumerate(proof_steps)
    if step.get("name") == "Publish trusted preview success"
)
verify_failure_index = next(
    index
    for index, step in enumerate(verify_steps)
    if step.get("name") == "Publish trusted preview verification failure"
)
verify_success = proof_steps[verify_success_index]
assert verify_success["if"] == "${{ success() }}"
assert "needs.validate-target.outputs.exposure_mode == 'public'" in verify_by_name[
    "Smoke hosted preview over TCP"
]["if"]
controller_wait = verify_by_name["Wait for exact controller identity projection"]
assert controller_wait["if"] == (
    "${{ needs.validate-target.outputs.certificate_identity_mode == 'hosted-controller' }}"
)
assert '"${{ needs.validate-target.outputs.exposure_mode }}"' in controller_wait["run"]
final_uid_step_index = next(
    index
    for index, step in enumerate(proof_steps)
    if step.get("name")
    == "Revalidate exact source binding and runtime Namespace UID before proof publication"
)
final_uid_step = proof_by_name[
    "Revalidate exact source binding and runtime Namespace UID before proof publication"
]
assert final_uid_step_index + 1 == verify_success_index
assert final_uid_step["env"] == {
    "GH_TOKEN": "${{ github.token }}",
    "KUBECONFIG": "${{ runner.temp }}/preview-namespace-manager.kubeconfig",
    "PR_NUMBER": "${{ needs.validate-target.outputs.pr_number }}",
    "EXPECTED_HEAD_SHA": "${{ needs.validate-target.outputs.head_sha }}",
    "EXPECTED_BASE_SHA": "${{ needs.validate-target.outputs.base_sha }}",
    "EXPECTED_MERGE_SHA": "${{ needs.validate-target.outputs.merge_sha }}",
    "EXPECTED_IMAGE_TAG": "${{ needs.validate-target.outputs.image_tag }}",
    "RUNTIME_NAMESPACE": "${{ needs.validate-target.outputs.namespace }}",
    "EXPECTED_DEPLOYED_RUNTIME_NAMESPACE_UID": (
        "${{ needs.deploy-runtime.outputs.runtime_namespace_uid }}"
    ),
    "CAPTURED_RUNTIME_NAMESPACE_UID": (
        "${{ needs.verify-runtime.outputs.runtime_namespace_uid }}"
    ),
}
final_uid_run = final_uid_step["run"]
source_revalidation_position = final_uid_run.index(source_binding_helper)
namespace_lookup_position = final_uid_run.index(
    'kubectl get namespace "$RUNTIME_NAMESPACE" --ignore-not-found -o json'
)
uid_comparison_position = final_uid_run.index(
    'IFS=\'|\' read -r namespace_uid namespace_resource_version <<<"$namespace_identity"'
)
assert source_revalidation_position < namespace_lookup_position < uid_comparison_position
for required in (
    '"firemud.dev/preview"',
    '"firemud.dev/pr-number"',
    '"firemud.dev/requested-preview-head-sha"',
    '"firemud.dev/last-preview-head-sha"',
    '"$CAPTURED_RUNTIME_NAMESPACE_UID" == "$EXPECTED_DEPLOYED_RUNTIME_NAMESPACE_UID"',
    '::error title=Missing deployed preview Namespace UID::The deploy job did not publish its Namespace UID.',
    '::error title=Preview runtime proof fence failed::',
):
    assert required in final_uid_run, required
proof_tuple_step = proof_by_name[
    "Revalidate exact source binding and runtime Namespace UID before proof publication"
]
assert proof_tuple_step["env"] == {
    "KUBECONFIG": "${{ runner.temp }}/preview-namespace-manager.kubeconfig",
    "GH_TOKEN": "${{ github.token }}",
    "PR_NUMBER": "${{ needs.validate-target.outputs.pr_number }}",
    "EXPECTED_BASE_SHA": "${{ needs.validate-target.outputs.base_sha }}",
    "EXPECTED_HEAD_SHA": "${{ needs.validate-target.outputs.head_sha }}",
    "EXPECTED_MERGE_SHA": "${{ needs.validate-target.outputs.merge_sha }}",
    "EXPECTED_IMAGE_TAG": "${{ needs.validate-target.outputs.image_tag }}",
    "RUNTIME_NAMESPACE": "${{ needs.validate-target.outputs.namespace }}",
    "EXPECTED_DEPLOYED_RUNTIME_NAMESPACE_UID": (
        "${{ needs.deploy-runtime.outputs.runtime_namespace_uid }}"
    ),
    "CAPTURED_RUNTIME_NAMESPACE_UID": (
        "${{ needs.verify-runtime.outputs.runtime_namespace_uid }}"
    ),
}
proof_tuple_run = proof_tuple_step["run"]
for required in (
    'kubectl get namespace "$RUNTIME_NAMESPACE" --ignore-not-found -o json',
    'select($metadata.uid == $expected_namespace_uid)',
    '"firemud.dev/proof-preview-base-sha=${EXPECTED_BASE_SHA}"',
    '"firemud.dev/proof-preview-head-sha=${EXPECTED_HEAD_SHA}"',
    '"firemud.dev/proof-preview-merge-sha=${EXPECTED_MERGE_SHA}"',
    '"firemud.dev/proof-preview-image-tag=${EXPECTED_IMAGE_TAG}"',
    '"firemud.dev/proof-preview-namespace-uid=${namespace_uid}"',
    '--resource-version "$namespace_resource_version"',
):
    assert required in proof_tuple_run, required
verify_failure = verify_steps[verify_failure_index]
assert verify_failure["if"] == "${{ !cancelled() && failure() }}"
assert verify_failure["env"] == {
    "PREVIEW_PR_NUMBER": "${{ needs.validate-target.outputs.pr_number }}",
    "PREVIEW_HEAD_SHA": "${{ needs.validate-target.outputs.head_sha }}",
    "PREVIEW_BASE_SHA": "${{ needs.validate-target.outputs.base_sha }}",
    "PREVIEW_MERGE_SHA": "${{ needs.validate-target.outputs.merge_sha }}",
    "PREVIEW_IMAGE_TAG": "${{ needs.validate-target.outputs.image_tag }}",
    "PREVIEW_HOSTNAME": "${{ needs.validate-target.outputs.hostname }}",
    "PREVIEW_EXPOSURE_MODE": "${{ needs.validate-target.outputs.exposure_mode }}",
    "RUNTIME_NAMESPACE": "${{ needs.validate-target.outputs.namespace }}",
    "EXPECTED_DEPLOYED_RUNTIME_NAMESPACE_UID": (
        "${{ needs.deploy-runtime.outputs.runtime_namespace_uid }}"
    ),
}
failure_script = verify_failure["with"]["script"]
for fragment in (
    'const { execFileSync } = require("node:child_process");',
    '"--ignore-not-found"',
    "JSON.parse(namespaceJson)",
    "observedUid !== process.env.EXPECTED_DEPLOYED_RUNTIME_NAMESPACE_UID",
    "Skipping stale preview verification failure publication",
    "core.warning(",
):
    assert fragment in failure_script, fragment
assert 'mode: "failure"' in failure_script
assert 'markerPolicy: "replace"' in failure_script
assert 'statePolicy: "expected-open"' in failure_script
assert 'telnetPort: "unavailable"' in failure_script
assert 'failureStage: "verify-runtime"' in failure_script
assert verify_failure["uses"] == verify_success["uses"]

destroy_steps = jobs["destroy-runtime"]["steps"]
destroy_by_name = {
    step.get("name"): step for step in destroy_steps if isinstance(step, dict)
}
destroy_success = destroy_by_name["Publish trusted preview removal"]
destroy_failure = destroy_by_name["Publish trusted preview removal failure"]
assert destroy_success["if"] == "${{ success() }}"
assert destroy_failure["if"] == "${{ !cancelled() && failure() }}"
assert destroy_failure["uses"] == destroy_success["uses"]
assert destroy_failure["env"] == {
    "PREVIEW_PR_NUMBER": "${{ needs.validate-target.outputs.pr_number }}",
    "PREVIEW_HEAD_SHA": "${{ needs.validate-target.outputs.head_sha }}",
    "PREVIEW_IMAGE_TAG": "${{ needs.validate-target.outputs.image_tag }}",
    "PREVIEW_HOSTNAME": "${{ needs.validate-target.outputs.hostname }}",
    "PREVIEW_STATE_POLICY": "${{ needs.validate-target.outputs.cleanup_state == 'open' && 'expected-open' || 'expected-closed' }}",
}
destroy_failure_script = destroy_failure["with"]["script"]
for fragment in (
    "publishPreviewComment",
    'mode: "failure"',
    'markerPolicy: "replace"',
    "statePolicy: process.env.PREVIEW_STATE_POLICY",
    'telnetPort: "unavailable"',
    'failureStage: "destroy-runtime"',
    'staleDescription: "trusted preview removal failure"',
):
    assert fragment in destroy_failure_script, fragment

retire_steps = jobs["retire-identity"]["steps"]
retire_by_name = {
    step.get("name"): step for step in retire_steps if isinstance(step, dict)
}
retire_failure = retire_by_name["Publish trusted identity retirement failure"]
assert retire_failure["if"] == "${{ !cancelled() && failure() }}"
assert retire_failure["env"] == {
    "PREVIEW_PR_NUMBER": "${{ needs.validate-target.outputs.pr_number }}",
    "PREVIEW_HEAD_SHA": "${{ needs.validate-target.outputs.head_sha }}",
    "PREVIEW_IMAGE_TAG": "${{ needs.validate-target.outputs.image_tag }}",
    "PREVIEW_HOSTNAME": "${{ needs.validate-target.outputs.hostname }}",
}
for fragment in (
    "publishPreviewComment",
    'mode: "failure"',
    'markerPolicy: "replace"',
    'statePolicy: "expected-closed"',
    'telnetPort: "unavailable"',
    'failureStage: "retire-identity"',
    'staleDescription: "trusted identity retirement failure"',
):
    assert fragment in retire_failure["with"]["script"], fragment
assert retire_steps.index(
    retire_by_name["Observe terminal retirement and delete request"]
) < retire_steps.index(retire_failure)
assert destroy_steps.index(destroy_success) < destroy_steps.index(destroy_failure)
assert destroy_steps.index(destroy_failure) < destroy_steps.index(
    destroy_by_name["Remove runtime kubeconfig"]
)

dev_demo_steps = dev_demo_workflow["jobs"]["dev-demo-deploy"]["steps"]
dev_demo_by_name = {
    step.get("name"): step
    for step in dev_demo_steps
    if isinstance(step, dict)
}
dev_demo_render_index = next(
    index
    for index, step in enumerate(dev_demo_steps)
    if step.get("name") == "Validate dev-demo chart render"
)
dev_demo_deploy_index = next(
    index
    for index, step in enumerate(dev_demo_steps)
    if step.get("name") == "Deploy dev-demo release"
)
dev_demo_rollout_index = next(
    index
    for index, step in enumerate(dev_demo_steps)
    if step.get("name") == "Wait for dev-demo runtime rollouts"
)
dev_demo_ready_index = next(
    index
    for index, step in enumerate(dev_demo_steps)
    if step.get("name") == "Wait for exact dev-demo controller readiness"
)
dev_demo_operator_index = next(
    index
    for index, step in enumerate(dev_demo_steps)
    if step.get("name") == "Validate controller-projected dev-demo identity"
)
dev_demo_smoke_index = next(
    index
    for index, step in enumerate(dev_demo_steps)
    if step.get("name") == "Smoke dev-demo over TCP"
)
assert (
    dev_demo_render_index
    < dev_demo_deploy_index
    < dev_demo_rollout_index
    < dev_demo_ready_index
    < dev_demo_operator_index
    < dev_demo_smoke_index
)
assert dev_demo_workflow["jobs"]["dev-demo-deploy"]["timeout-minutes"] == 150
dev_demo_rollout_step = dev_demo_by_name["Wait for dev-demo runtime rollouts"]
assert dev_demo_rollout_step["run"].count(runtime_rollout_call) == 1
assert "for deployment in" not in dev_demo_rollout_step["run"]
assert "rollout status" not in dev_demo_rollout_step["run"]
dev_demo_render_step = dev_demo_by_name["Validate dev-demo chart render"]
dev_demo_render_run = dev_demo_render_step["run"]
dev_demo_manager_write = dev_demo_by_name["Write trusted namespace-manager kubeconfig"]
assert dev_demo_manager_write["uses"] == "./.github/actions/write-kubeconfig"
assert dev_demo_manager_write["with"] == {
    "content": "${{ secrets.TRUSTED_HOSTED_PREVIEW_NAMESPACE_MANAGER_KUBECONFIG }}",
    "path": "${{ runner.temp }}/dev-demo-namespace-manager.kubeconfig",
    "export-to-github-env": "false",
}
dev_demo_runtime_write = dev_demo_by_name["Write dev-demo runtime credentials"]
assert dev_demo_runtime_write["uses"] == "./.github/actions/write-kubeconfig"
assert dev_demo_runtime_write["with"] == {
    "content": "${{ secrets.TRUSTED_HOSTED_PREVIEW_RUNTIME_KUBECONFIG }}",
    "path": "${{ runner.temp }}/dev-demo-runtime.kubeconfig",
    "export-to-github-env": "false",
}
dev_demo_requester_write = dev_demo_by_name["Write hosted identity requester kubeconfig"]
assert dev_demo_requester_write["uses"] == "./.github/actions/write-kubeconfig"
assert dev_demo_requester_write["with"] == {
    "content": "${{ secrets.TRUSTED_HOSTED_IDENTITY_REQUESTER_KUBECONFIG }}",
    "path": "${{ runner.temp }}/hosted-identity-requester.kubeconfig",
    "export-to-github-env": "false",
}
assert dev_demo_by_name["Apply fixed dev-demo Active request"]["env"] == {
    "KUBECONFIG": "${{ runner.temp }}/hosted-identity-requester.kubeconfig"
}
assert "Restore dev-demo runtime kubeconfig after Active request" not in dev_demo_by_name
assert dev_demo_render_step["env"]["CERTIFICATE_IDENTITY_MODE"] == (
    "${{ steps.certificate-identity.outputs.mode }}"
)
dev_demo_preflight = dev_demo_render_run
hosted_mode_guard = (
    'if [[ "$CERTIFICATE_IDENTITY_MODE" '
    '== "hosted-controller" ]]; then'
)
assert dev_demo_preflight.count(hosted_mode_guard) == 1
assert dev_demo_preflight.count(
    "python3 ./dev-tools/deploy/preflight.py hosted-bridge"
) == 1
preflight_start = dev_demo_preflight.index(hosted_mode_guard)
preflight_end = dev_demo_preflight.index("\nfi\n", preflight_start)
preflight_command_start = dev_demo_preflight.index(
    "FIREMUD_PREFLIGHT_CONTEXT=ci-static \\", preflight_start
)
assert preflight_start < preflight_command_start < preflight_end
preflight_lines = [line.strip() for line in dev_demo_preflight.splitlines()]
preflight_line_start = preflight_lines.index("FIREMUD_PREFLIGHT_CONTEXT=ci-static \\")
assert preflight_lines[preflight_line_start : preflight_line_start + 7] == [
    "FIREMUD_PREFLIGHT_CONTEXT=ci-static \\",
    "python3 ./dev-tools/deploy/preflight.py hosted-bridge \\",
    "/tmp/dev-demo-rendered.yaml \\",
    '"${{ needs.dev-demo-plan.outputs.namespace }}" \\',
    '"${{ needs.dev-demo-plan.outputs.release_name }}" \\',
    "--expected-hosted-telnet-node-port \\",
    '"${{ needs.dev-demo-plan.outputs.telnet_port }}"',
]
render_position = dev_demo_preflight.index(">/tmp/dev-demo-rendered.yaml")
dry_run_position = dev_demo_preflight.index("kubectl apply --dry-run=server")
assert render_position < preflight_command_start < dry_run_position
assert "dev-tools/hosted/dev-demo/deploy-staged-dev-demo.sh" in dev_demo_by_name["Deploy dev-demo release"]["run"]
assert staged_dev_demo_rollout.count("helm upgrade --install") == 2

operator_step = dev_demo_by_name["Validate controller-projected dev-demo identity"]
assert operator_step["if"] == (
    "${{ steps.cluster-access.outputs.available == 'true' && "
    "steps.deploy-release.outcome == 'success' && "
    "steps.certificate-identity.outputs.mode == 'hosted-controller' && "
    "steps.requester-credentials.outputs.available == 'true' && "
    "steps.identity-api.outputs.served == 'true' }}"
)
operator_run = operator_step["run"]
assert "FIREMUD_PREFLIGHT_CONTEXT=operator" in operator_run
assert "python3 ./dev-tools/deploy/preflight.py hosted-bridge" in operator_run
assert operator_run.count("--expected-hosted-telnet-node-port") == 1
assert operator_run.count("needs.dev-demo-plan.outputs.telnet_port") == 1

preview_plan_steps = preview_workflow["jobs"]["preview-plan"]["steps"]
preview_plan_outputs = preview_workflow["jobs"]["preview-plan"]["outputs"]
obsolete_plan_step = next(
    step for step in preview_plan_steps
    if step.get("name", "").startswith("Preview retry no handoff stale-comparison nonce-")
)
assert obsolete_plan_step["name"] == (
    "Preview retry no handoff stale-comparison nonce-${{ steps.derive.outputs.obsolete_retry_nonce }}"
)
assert obsolete_plan_step["if"] == "${{ steps.derive.outputs.obsolete_retry_nonce != '' }}"
for step_id in ("target-metadata", "eligibility"):
    step = next(step for step in preview_plan_steps if step.get("id") == step_id)
    assert step["if"] == "${{ steps.derive.outputs.obsolete_retry_nonce == '' }}"
preview_plan_checkouts = [
    step
    for step in preview_plan_steps
    if step.get("uses", "").startswith("actions/checkout@")
]
assert len(preview_plan_checkouts) == 1
assert preview_plan_checkouts[0]["with"] == {
    "ref": "${{ github.event.repository.default_branch }}",
    "persist-credentials": False,
}
assert set(preview_workflow["jobs"]) == {
    "preview-plan",
    "preview-runtime-base-refresh",
    "preview-render",
    "preview-destroy-intent",
}
refresh_job = preview_workflow["jobs"]["preview-runtime-base-refresh"]
assert refresh_job["needs"] == "preview-plan"
assert "github.event_name == 'repository_dispatch'" in refresh_job["if"]
assert "base_refresh_required == 'true'" in refresh_job["if"]
assert "needs.preview-plan.outputs.proof_retry_namespace_uid == ''" in refresh_job["if"]
assert "image_tag != needs.preview-plan.outputs.base_sha" in refresh_job["if"]
assert refresh_job["permissions"] == {"contents": "write", "pull-requests": "read"}
refresh_step = next(
    step
    for step in refresh_job["steps"]
    if step.get("name") == "Dispatch exact current-base runtime refresh when event metadata is stale"
)
assert "createDispatchEvent" in refresh_step["with"]["script"]
assert "git.getRef" in refresh_step["with"]["script"]
assert "parents[0]" in refresh_step["with"]["script"]
assert "parents[1]" in refresh_step["with"]["script"]
render_job = preview_workflow["jobs"]["preview-render"]
assert render_job["needs"] == ["preview-plan", "preview-runtime-base-refresh"]
assert "always()" in render_job["if"]
assert "needs.preview-plan.outputs.eligible == 'true'" in render_job["if"]
assert "close_certificate_identity_mode" not in preview_plan_outputs
assert "certificate_identity_mode" not in preview_plan_outputs
preview_derive_step = next(
    step for step in preview_plan_steps if step.get("id") == "derive"
)
preview_derive_run = preview_derive_step["run"]
for payload_name, env_name in (
    ("action", "CLIENT_ACTION"),
    ("head_sha", "CLIENT_HEAD_SHA"),
    ("base_ref", "CLIENT_BASE_REF"),
    ("base_sha", "CLIENT_BASE_SHA"),
    ("merge_sha", "CLIENT_MERGE_SHA"),
    ("image_tag", "CLIENT_IMAGE_TAG"),
    ("preview_domain", "CLIENT_PREVIEW_DOMAIN"),
    ("pr_number", "CLIENT_PR_NUMBER"),
):
    assert preview_derive_step["env"][env_name] == f"${{{{ github.event.client_payload.{payload_name} }}}}"
assert "${{ inputs." not in preview_derive_run
assert "set -euo pipefail" in preview_derive_run
pr_number_validation = '[[ ! "$PR_NUMBER" =~ ^[1-9][0-9]{0,50}$ ]]'
action_validation = '[[ "$ACTION" != deploy && "$ACTION" != destroy ]]'
assert pr_number_validation in preview_derive_run
assert action_validation in preview_derive_run
assert '[[ ! "$HEAD_SHA" =~ ^[0-9A-Fa-f]{40}$ ]]' in preview_derive_run
assert '[[ "$ACTION" == deploy && ! "$BASE_SHA" =~ ^[0-9A-Fa-f]{40}$ ]]' in preview_derive_run
assert 'HEAD_SHA="${HEAD_SHA,,}"' in preview_derive_run
assert 'BASE_SHA="${BASE_SHA,,}"' in preview_derive_run
assert 'PR_NUMBER="$CLIENT_PR_NUMBER"' in preview_derive_run
assert 'HEAD_SHA="$CLIENT_HEAD_SHA"' in preview_derive_run
assert 'if [[ "$CLIENT_ACTION" != "$ACTION" ]]' in preview_derive_run
assert "CLIENT_IMAGE_TAG" in preview_derive_run
assert 'PREVIEW_DOMAIN="$CLIENT_PREVIEW_DOMAIN"' in preview_derive_run
assert preview_derive_run.index('HEAD_SHA="${HEAD_SHA,,}"') < preview_derive_run.index(
    'resolve-preview-image-tag.sh'
)
assert 'resolve-preview-image-tag.sh' in preview_derive_run
assert 'IMAGE_TAG="$HEAD_SHA"' in preview_derive_run
assert 'EXPECTED_MERGE_IMAGE_TAG="pr-merge-${MERGE_SHA}"' in preview_derive_run
assert 'IMAGE_TAG" != "$EXPECTED_MERGE_IMAGE_TAG"' in preview_derive_run
image_tag_validation = '[[ "$IMAGE_TAG" != "$EXPECTED_MERGE_IMAGE_TAG" && "$IMAGE_TAG" != "$BASE_SHA" ]]'
assert image_tag_validation in preview_derive_run
assert "Invalid preview domain" in preview_derive_run
assert preview_derive_run.count(
    'gh api "repos/${GITHUB_REPOSITORY}/pulls/${PR_NUMBER}"'
) == 2
image_resolution = preview_derive_run.index('if ! IMAGE_TAG="$(bash ')
retry_recheck = preview_derive_run.index('if [[ -n "$PROOF_RETRY_NONCE" ]]', image_resolution)
retry_pr_read = preview_derive_run.index('gh api "repos/${GITHUB_REPOSITORY}/pulls/${PR_NUMBER}"', retry_recheck)
retry_obsolete = preview_derive_run.index("record_obsolete_retry open", retry_pr_read)
assert image_resolution < retry_recheck < retry_pr_read < retry_obsolete
assert "PULL_REQUEST_JSON=" in preview_derive_run
assert ".head.sha" in preview_derive_run
assert ".base.ref" in preview_derive_run
assert "git/ref/heads/${CURRENT_BASE_REF}" in preview_derive_run
assert ".object.sha" in preview_derive_run
assert ".parents[0].sha" in preview_derive_run
assert ".parents[1].sha" in preview_derive_run
assert ".mergeable" in preview_derive_run
assert ".mergeable_state" in preview_derive_run
assert "MERGE_RETRY_LIMIT=5" in preview_derive_run
assert "BASE_REFRESH_REQUIRED=true" in preview_derive_run
assert "Preview merge conflict" in preview_derive_run
assert "Preview merge computation unavailable" in preview_derive_run
assert "EVENT_MERGE_SHA" not in preview_derive_step["env"]
for output in (
    'gh api "repos/${GITHUB_REPOSITORY}/pulls/${PR_NUMBER}"',
    'echo "hostname=${PREVIEW_HOSTNAME}"',
    'echo "image_tag=${IMAGE_TAG}"',
):
    assert preview_derive_run.index(pr_number_validation) < preview_derive_run.index(output)
    assert preview_derive_run.index(action_validation) < preview_derive_run.index(output)
for output in ('echo "hostname=${PREVIEW_HOSTNAME}"', 'echo "image_tag=${IMAGE_TAG}"'):
    assert preview_derive_run.index(image_tag_validation) < preview_derive_run.index(output)
    assert preview_derive_run.index("Invalid preview domain") < preview_derive_run.index(output)
for job_name in ("dev-demo-deploy", "dev-demo-destroy"):
    dev_demo_mode_step = next(
        step
        for step in dev_demo_workflow["jobs"][job_name]["steps"]
        if step.get("id") == "certificate-identity"
    )
    assert_mode_step(dev_demo_mode_step, job_name)
for annotation in (
    "firemud.dev/requested-preview-base-sha=${base_sha}",
    "firemud.dev/requested-preview-head-sha=${head_sha}",
    "firemud.dev/requested-preview-merge-sha=${merge_sha}",
    "firemud.dev/requested-preview-image-tag=${image_tag}",
):
    assert annotation in preview_annotator
for annotation in (
    "firemud.dev/last-preview-base-sha=${base_sha}",
    "firemud.dev/last-preview-head-sha=${head_sha}",
    "firemud.dev/last-preview-merge-sha=${merge_sha}",
    "firemud.dev/last-preview-image-tag=${image_tag}",
):
    assert annotation not in preview_annotator
assert preview_annotator.index(
    '"firemud.dev/requested-preview-head-sha=${head_sha}"'
) < preview_annotator.index('"firemud.dev/requested-preview-image-tag=${image_tag}"')

projection_wait = next(
    step["run"]
    for step in deploy_steps
    if step.get("name") == "Wait for all controller identity projections"
)
projection_lines = [line.strip() for line in projection_wait.splitlines()]
assert projection_lines == [
    "bash ./dev-tools/hosted/preview/wait-for-hosted-identity.sh \\",
    '--projections "$IDENTITY_NAME" "$RUNTIME_NAMESPACE" 900',
]
assert "kubectl" not in projection_wait
assert "deadline=" not in projection_wait
assert "[private|public]" in Path(waiter).read_text(encoding="utf-8")
assert 'exposure_mode="${5:-public}"' in Path(waiter).read_text(encoding="utf-8")
assert 'namespace_telnet_port=0' in Path(waiter).read_text(encoding="utf-8")
assert 'profile_telnet_port" != 0' in Path(waiter).read_text(encoding="utf-8")

retirement_wait = next(
    step["run"]
    for step in jobs["retire-identity"]["steps"]
    if step.get("name") == "Observe terminal retirement and delete request"
)
assert '--retired "$IDENTITY_NAME" 600' in retirement_wait
requester_credentials = retire_by_name["Check Hosted identity requester credentials"]
assert "id" not in requester_credentials
assert requester_credentials["env"] == {
    "REQUESTER_KUBECONFIG": "${{ secrets.TRUSTED_HOSTED_IDENTITY_REQUESTER_KUBECONFIG }}"
}
for required in (
    '[[ -z "$REQUESTER_KUBECONFIG" ]]',
    '::error title=Missing Hosted identity requester credentials::Cannot retire hosted identity without the trusted requester kubeconfig.',
    'exit 1',
):
    assert required in requester_credentials["run"]
assert 'available=true' not in requester_credentials["run"]
assert 'available=false' not in requester_credentials["run"]
assert "skipping identity retirement" not in requester_credentials["run"]
requester_writer = retire_by_name["Write requester kubeconfig"]
assert "if" not in requester_writer
assert requester_writer["with"]["export-to-github-env"] == "false"
requester_kubectl_validation = retire_by_name["Validate kubectl client/server skew"]
assert "if" not in requester_kubectl_validation
identity_api = retire_by_name["Discover HostedEnvironmentIdentity API"]
assert identity_api["id"] == "identity-api"
assert "if" not in identity_api
assert identity_api["env"] == {
    "KUBECONFIG": "${{ runner.temp }}/hosted-identity-requester.kubeconfig"
}
assert identity_api["run"] == (
    'set -euo pipefail\n'
    'bash ./dev-tools/hosted/shared/request-hosted-identity.sh --discover-api \\\n'
    '  >> "$GITHUB_OUTPUT"\n'
)
revalidate_cleanup = retire_by_name[
    "Revalidate preview cleanup target before identity retirement"
]
assert revalidate_cleanup["if"] == "${{ steps.identity-api.outputs.served == 'true' }}"
identity_existence = next(
    step
    for step in jobs["retire-identity"]["steps"]
    if step.get("name") == "Check HostedEnvironmentIdentity existence before retirement"
)
assert identity_existence["id"] == "identity-existence"
assert identity_existence["if"] == "${{ steps.identity-api.outputs.served == 'true' }}"
assert identity_existence["env"]["KUBECONFIG"] == (
    "${{ runner.temp }}/hosted-identity-requester.kubeconfig"
)
assert '--ignore-not-found -o json' in identity_existence["run"]
assert 'exists=false' in identity_existence["run"]
assert 'exists=true' in identity_existence["run"]
for step_name in ("Apply canonical Retired request", "Observe terminal retirement and delete request"):
    gated_step = next(
        step for step in jobs["retire-identity"]["steps"] if step.get("name") == step_name
    )
    assert gated_step["if"] == (
        "${{ steps.identity-api.outputs.served == 'true' && "
        "steps.identity-existence.outputs.exists == 'true' }}"
    )
    assert gated_step["env"]["KUBECONFIG"] == (
        "${{ runner.temp }}/hosted-identity-requester.kubeconfig"
    )
retired_request = next(
    step
    for step in jobs["retire-identity"]["steps"]
    if step.get("name") == "Apply canonical Retired request"
)
assert retired_request["run"] == (
    'bash ./dev-tools/hosted/shared/request-hosted-identity.sh "$IDENTITY_NAME" Retired'
)
retire_requester_cleanup = retire_by_name["Remove requester kubeconfig"]
assert retire_requester_cleanup["if"] == "${{ always() }}"
assert retire_requester_cleanup["run"] == (
    'rm -f -- "$RUNNER_TEMP/hosted-identity-requester.kubeconfig"'
)
assert retire_steps.index(
    retire_by_name["Observe terminal retirement and delete request"]
) < retire_steps.index(retire_failure) < retire_steps.index(retire_requester_cleanup)

credential_step = next(
    step
    for step in deploy_steps
    if step.get("name") == "Create canonical non-identity runtime credentials"
)
assert credential_step["run"] == (
    "bash ./dev-tools/hosted/preview/provision-runtime-credentials.sh"
)
for fragment in (
    'read_secret_if_present firemud-secret',
    'read_secret_if_present minio-credentials',
    'read_secret_if_present jwt-signing-keys',
    'read_configmap_if_present jwt-jwks',
    'validate_secret_shape firemud-secret',
    'validate_secret_shape minio-credentials',
    'validate_secret_shape jwt-signing-keys',
    '"expected exactly the canonical keys"',
    'validate_configmap_shape jwt-jwks',
    'validate_diagnostic_jwks "$signing_key_sha256"',
    '[[ "$postgres_user" != firemud ]]',
    'Recycle the disposable preview namespace before retrying',
    'postgres_password="$(openssl rand -hex 32)"',
    'asset_store_access_key="$(openssl rand -hex 16)"',
    'asset_store_secret_key="$(openssl rand -hex 32)"',
    'umask 077',
    'Canonical Base64 round-trip validation uses GNU coreutils --decode and --wrap=0',
    'supported on its Linux preview runner only',
    'for required_command in jq base64 openssl sha256sum; do',
    'command -v "$required_command"',
    'base64 --wrap=0 2>/dev/null',
    'base64 --decode 2>/dev/null',
    'base64 --wrap=0 support is required',
    'base64 --decode support is required',
    '[[ -z "${RUNNER_TEMP:-}" || ! -d "$RUNNER_TEMP" ]]',
    'RUNNER_TEMP must name an existing directory',
    'credential_files_dir="$(mktemp -d -- "${RUNNER_TEMP}/firemud-runtime-credentials.XXXXXX")"',
    'trap cleanup_credential_files EXIT',
    'chmod 700 "$credential_files_dir"',
    'chmod 600 "$credential_files_dir/$file_name"',
    '--from-file="ASSET_STORE_ACCESS_KEY=${credential_files_dir}/ASSET_STORE_ACCESS_KEY"',
    '--from-file="ASSET_STORE_SECRET_KEY=${credential_files_dir}/ASSET_STORE_SECRET_KEY"',
    '--from-file="accessKey=${credential_files_dir}/accessKey"',
    '--from-file="secretKey=${credential_files_dir}/secretKey"',
    '--from-file="current.key=${credential_files_dir}/current.key"',
    '--from-file="jwks.json=${credential_files_dir}/jwks.json"',
    'kubectl -n "$RUNTIME_NAMESPACE" apply -f -',
    'signing_key_sha256="$(printf \'%s\' "$signing_key" | sha256sum',
    'jq -nc --arg fingerprint "$signing_key_sha256"',
    'keys:[]',
    'purpose:"shared-hmac-secret-path-fingerprint"',
    'sha256:$fingerprint',
):
    assert fragment in credential_source_text, fragment
assert credential_source_text.index(
    'for required_command in jq base64 openssl sha256sum; do'
) < credential_source_text.index('credential_files_dir=""')
assert credential_source_text.index('credential_files_dir=""') < credential_source_text.index(
    "validate_secret_shape()"
)
for explicit_result_flow in (
    'firemud_secret_json="$(read_secret_if_present firemud-secret)"',
    'minio_secret_json="$(read_secret_if_present minio-credentials)"',
    'jwt_signing_secret_json="$(read_secret_if_present jwt-signing-keys)"',
    'jwt_jwks_json="$(read_configmap_if_present jwt-jwks)"',
    'postgres_user="$(decode_secret_key firemud-secret FIREMUD_POSTGRES_USER "$secret_json")"',
    'validate_diagnostic_jwks "$signing_key_sha256" "$jwt_jwks_json"',
):
    assert explicit_result_flow in credential_source_text, explicit_result_flow
assert credential_source_text.count('decode_secret_key ') == 7
assert credential_source_text.count('" || return 1') >= 7
assert credential_source_text.count('load_firemud_secret "$firemud_secret_json" || exit 1') == 2
assert credential_source_text.count('load_minio_secret "$minio_secret_json" || exit 1') == 2
assert credential_source_text.count('load_jwt_signing_secret "$jwt_signing_secret_json" || exit 1') == 2
renderer_cases = (
    (
        "dev-tools/hosted/preview/render-preview-values.py",
        ("123", "pr-123", "pr-123", "pr-123.preview.firedevops.net", "fixture", "32000"),
    ),
    (
        "dev-tools/hosted/dev-demo/render-dev-demo-values.py",
        ("dev", "dev", "dev.preview.firedevops.net", "fixture", "32016"),
    ),
)
for renderer_name, renderer_args in renderer_cases:
    with tempfile.TemporaryDirectory() as temp_dir:
        rendered_values_path = Path(temp_dir) / "hosted-values.yaml"
        subprocess.run(
            [
                sys.executable,
                str(repository_root / renderer_name),
                str(repository_root / "k8s/helm/firemud/values-hosted-shared.example.yaml"),
                str(rendered_values_path),
                *renderer_args,
            ],
            check=True,
            capture_output=True,
            text=True,
        )
        rendered_values = yaml.safe_load(rendered_values_path.read_text(encoding="utf-8"))
    jwt_values = rendered_values["previewStack"]["jwt"]
    signing_key = jwt_values["signingKey"]
    diagnostic_jwks = json.loads(jwt_values["jwksJson"])
    expected_diagnostic_jwks = {
        "keys": [],
        "firemudDiagnostic": {
            "purpose": "shared-hmac-secret-path-fingerprint",
            "sha256": hashlib.sha256(signing_key.encode("utf-8")).hexdigest(),
        },
    }
    if diagnostic_jwks != expected_diagnostic_jwks:
        raise SystemExit(f"{renderer_name} emitted noncanonical diagnostic JWKS")
    if signing_key in jwt_values["jwksJson"]:
        raise SystemExit(f"{renderer_name} included signing material in diagnostic JWKS")
assert 'report_existing_secret_rejection "$secret_name" "key ${key} is empty or malformed"' in credential_source_text
for ambient_result_flow in (
    "if read_secret_if_present",
    "if read_configmap_if_present",
    'postgres_user="$decoded_secret_value"',
):
    assert ambient_result_flow not in credential_source_text, ambient_result_flow
assert "canonical non-empty keys" not in credential_source_text
assert credential_source_text.count(
    '"$asset_store_access_key" != "$minio_access_key"'
) == 1
assert credential_source_text.count(
    '"$asset_store_secret_key" != "$minio_secret_key"'
) == 1
assert (
    'if [[ "$firemud_secret_exists" == true && "$minio_secret_exists" == true ]]; then\n'
    "  validate_matching_minio_credentials\n"
    "fi"
) in credential_source_text
for forbidden in (
    '--from-literal',
    '--from-literal=FIREMUD_POSTGRES_PASSWORD=firemud',
    '--from-literal=accessKey=minio',
    '--from-literal=secretKey=minio123',
    'openssl base64',
    'kty:"oct"',
    'k:$key',
    '--arg key "$signing_key"',
):
    assert forbidden not in credential_source_text, forbidden
PY

fixture_signing_key="0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
actual_signing_key_sha256="$(printf '%s' "$fixture_signing_key" | sha256sum | awk '{print $1}')"
diagnostic_jwks="$(
  jq -nc --arg fingerprint "$actual_signing_key_sha256" \
    '{keys:[],firemudDiagnostic:{purpose:"shared-hmac-secret-path-fingerprint",sha256:$fingerprint}}'
)"
python3 - "$fixture_signing_key" "$diagnostic_jwks" <<'PY'
import base64
import hashlib
import json
import sys

signing_key = sys.argv[1].encode("ascii")
jwks = json.loads(sys.argv[2])
expected_fingerprint = hashlib.sha256(signing_key).hexdigest()
expected_secret_jwk = base64.urlsafe_b64encode(signing_key).decode("ascii").rstrip("=")

if jwks.get("keys") != []:
    raise SystemExit("trusted hosted diagnostic JWKS unexpectedly publishes verifier keys")
if jwks.get("firemudDiagnostic") != {
    "purpose": "shared-hmac-secret-path-fingerprint",
    "sha256": expected_fingerprint,
}:
    raise SystemExit("trusted hosted diagnostic fingerprint does not match exact signing-key bytes")
serialized = json.dumps(jwks, sort_keys=True)
if sys.argv[1] in serialized or expected_secret_jwk in serialized:
    raise SystemExit("trusted hosted diagnostic JWKS publishes shared-HMAC signing material")
PY

# Execute the trusted selector with the old producer's actual boundary: a
# successful workflow run with no validated artifact. It must emit only no-op.
TEMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TEMP_DIR"' EXIT

controller_smoke_stub_dir="$TEMP_DIR/controller-smoke-stubs"
controller_smoke_docker_log="$TEMP_DIR/controller-smoke-docker.log"
mkdir -p "$controller_smoke_stub_dir"
cat >"$controller_smoke_stub_dir/docker" <<'SH'
#!/usr/bin/env bash
set -euo pipefail

printf '%s\n' "$*" >>"${CONTROLLER_SMOKE_DOCKER_LOG:?}"
case "$1" in
  run)
    printf '%s\n' fake-container-id
    ;;
  inspect)
    case "$3" in
      '{{.State.Running}}')
        if [[ "${CONTROLLER_SMOKE_MODE:?}" == early-exit ]]; then
          printf '%s\n' false
        else
          printf '%s\n' true
        fi
        ;;
      '{{.Image}}')
        printf '%s\n' sha256:smoked-controller
        ;;
      *)
        echo "unexpected controller smoke inspect format: $3" >&2
        exit 2
        ;;
    esac
    ;;
  exec)
    if [[ "${CONTROLLER_SMOKE_MODE:?}" == success ]]; then
      printf '%s\n' '{"status":"UP"}'
    else
      exit 22
    fi
    ;;
  logs)
    printf 'fixture controller logs: %s\n' "${CONTROLLER_SMOKE_MODE:?}"
    ;;
  rm)
    ;;
  *)
    echo "unexpected controller smoke docker invocation: $*" >&2
    exit 2
    ;;
esac
SH
chmod +x "$controller_smoke_stub_dir/docker"

run_controller_smoke_fixture() {
  local mode="$1"
  shift
  env \
    PATH="$controller_smoke_stub_dir:$PATH" \
    CONTROLLER_SMOKE_DOCKER_LOG="$controller_smoke_docker_log" \
    CONTROLLER_SMOKE_MODE="$mode" \
    GITHUB_RUN_ID=123 \
    GITHUB_RUN_ATTEMPT=2 \
    "$@" \
    bash "$controller_smoke" ghcr.io/example/controller:test
}

: >"$controller_smoke_docker_log"
controller_smoke_success_output="$(run_controller_smoke_fixture success env)"
[[ "$controller_smoke_success_output" == sha256:smoked-controller ]]
grep -Eq '^run --detach --name hosted-identity-controller-smoke-123-2-[0-9]+-[0-9]+ --env FIREMUD_HOSTED_IDENTITY_ACTIVATION_MODE=paused ghcr.io/example/controller:test$' \
  "$controller_smoke_docker_log"
grep -Fq 'exec hosted-identity-controller-smoke-123-2-' "$controller_smoke_docker_log"
grep -Fq 'curl --fail --silent --show-error --connect-timeout 2 --max-time ' \
  "$controller_smoke_docker_log"
grep -Fq 'http://127.0.0.1:8081/actuator/health/liveness' \
  "$controller_smoke_docker_log"
grep -Eq '^rm --force hosted-identity-controller-smoke-123-2-[0-9]+-[0-9]+$' \
  "$controller_smoke_docker_log"

: >"$controller_smoke_docker_log"
if run_controller_smoke_fixture early-exit env \
  >"$TEMP_DIR/controller-smoke-early.output" \
  2>"$TEMP_DIR/controller-smoke-early.error"; then
  echo "controller smoke accepted a container that exited before becoming healthy" >&2
  exit 1
fi
grep -Fq 'fixture controller logs: early-exit' "$TEMP_DIR/controller-smoke-early.error"
grep -Fq 'exited before its paused-mode health endpoint became available' \
  "$TEMP_DIR/controller-smoke-early.error"
grep -Eq '^rm --force hosted-identity-controller-smoke-123-2-[0-9]+-[0-9]+$' \
  "$controller_smoke_docker_log"

: >"$controller_smoke_docker_log"
if run_controller_smoke_fixture timeout env FIREMUD_CONTROLLER_SMOKE_TIMEOUT_SECONDS=1 \
  >"$TEMP_DIR/controller-smoke-timeout.output" \
  2>"$TEMP_DIR/controller-smoke-timeout.error"; then
  echo "controller smoke accepted a liveness endpoint that never became healthy" >&2
  exit 1
fi
grep -Fq 'fixture controller logs: timeout' "$TEMP_DIR/controller-smoke-timeout.error"
grep -Fq 'paused-mode health check timed out' "$TEMP_DIR/controller-smoke-timeout.error"
grep -Eq '^rm --force hosted-identity-controller-smoke-123-2-[0-9]+-[0-9]+$' \
  "$controller_smoke_docker_log"

preview_annotator_stub_dir="$TEMP_DIR/preview-annotator-stubs"
preview_annotator_log="$TEMP_DIR/preview-annotator-kubectl.log"
mkdir -p "$preview_annotator_stub_dir"
cat >"$preview_annotator_stub_dir/kubectl" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
printf '%s\n' "$*" >>"${PREVIEW_ANNOTATOR_KUBECTL_LOG:?}"
SH
chmod +x "$preview_annotator_stub_dir/kubectl"

run_preview_annotator() {
  env \
    PATH="$preview_annotator_stub_dir:$PATH" \
    PREVIEW_ANNOTATOR_KUBECTL_LOG="$preview_annotator_log" \
    bash "$preview_annotator" "$@"
}

: >"$preview_annotator_log"
run_preview_annotator \
  pr-42 42 bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa cccccccccccccccccccccccccccccccccccccccc aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
  public 32015 2026-09-13T01:02:03Z
mapfile -t preview_annotator_calls <"$preview_annotator_log"
[[ "${#preview_annotator_calls[@]}" -eq 2 ]]
[[ "${preview_annotator_calls[0]}" == \
  "annotate namespace pr-42 firemud.dev/requested-preview-base-sha=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb firemud.dev/requested-preview-head-sha=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa firemud.dev/requested-preview-merge-sha=cccccccccccccccccccccccccccccccccccccccc firemud.dev/requested-preview-image-tag=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa firemud.dev/preview-allocated-at=2026-09-13T01:02:03Z firemud.dev/last-preview-sync-at="*" firemud.dev/last-preview-telnet-port=32015 --overwrite" ]]
[[ "${preview_annotator_calls[1]}" == \
  "label namespace pr-42 firemud.dev/preview=true firemud.dev/pr-number=42 firemud.dev/preview-exposure-mode=public --overwrite" ]]

: >"$preview_annotator_log"
run_preview_annotator \
  pr-42 42 bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa cccccccccccccccccccccccccccccccccccccccc aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
  private 0 2026-09-13T01:02:03Z
mapfile -t preview_annotator_calls <"$preview_annotator_log"
[[ "${#preview_annotator_calls[@]}" -eq 2 ]]
[[ "${preview_annotator_calls[0]}" == \
  "annotate namespace pr-42 firemud.dev/requested-preview-base-sha=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb firemud.dev/requested-preview-head-sha=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa firemud.dev/requested-preview-merge-sha=cccccccccccccccccccccccccccccccccccccccc firemud.dev/requested-preview-image-tag=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa firemud.dev/preview-allocated-at=2026-09-13T01:02:03Z firemud.dev/last-preview-sync-at="*" firemud.dev/last-preview-telnet-port- --overwrite" ]]
[[ "${preview_annotator_calls[1]}" == \
  "label namespace pr-42 firemud.dev/preview=true firemud.dev/pr-number=42 firemud.dev/preview-exposure-mode=private --overwrite" ]]

# Retry custody belongs to the independent management holder. The runtime
# writer must reject additional retry arguments instead of restoring them.
: >"$preview_annotator_log"
if run_preview_annotator \
  pr-42 42 bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa cccccccccccccccccccccccccccccccccccccccc aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
  private 0 2026-09-13T01:02:03Z 2 >/dev/null 2>&1; then
  echo "preview namespace annotator accepted obsolete retry arguments" >&2
  exit 1
fi
[[ ! -s "$preview_annotator_log" ]]

invalid_preview_annotator_cases=(
  "pr-042|042|public|32000|2026-09-13T01:02:03Z"
  "pr-43|42|public|32000|2026-09-13T01:02:03Z"
  "pr-42|42|public|31999|2026-09-13T01:02:03Z"
  "pr-42|42|public|32016|2026-09-13T01:02:03Z"
  "pr-42|42|public|032000|2026-09-13T01:02:03Z"
  "pr-42|42|private|32000|2026-09-13T01:02:03Z"
  "pr-42|42|public|0|2026-09-13T01:02:03Z"
  "pr-42|42|untrusted|32000|2026-09-13T01:02:03Z"
  "pr-42|42|public|32000|2026-02-30T01:02:03Z"
  "pr-42|42|public|32000|2026-09-13T01:02:03+00:00"
  "pr-42|42|public|32000|2026-09-13T01:02:03Z injected"
)
for invalid_preview_annotator_case in "${invalid_preview_annotator_cases[@]}"; do
  IFS='|' read -r invalid_namespace invalid_pr invalid_mode invalid_port invalid_timestamp \
    <<<"$invalid_preview_annotator_case"
  : >"$preview_annotator_log"
  if run_preview_annotator \
    "$invalid_namespace" "$invalid_pr" bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb \
    aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa cccccccccccccccccccccccccccccccccccccccc \
    aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa "$invalid_mode" "$invalid_port" "$invalid_timestamp" \
    >"$TEMP_DIR/invalid-preview-annotator.output" \
    2>"$TEMP_DIR/invalid-preview-annotator.error"; then
    echo "preview namespace annotator accepted invalid target metadata: $invalid_preview_annotator_case" >&2
    exit 1
  fi
  if [[ -s "$preview_annotator_log" ]]; then
    echo "preview namespace annotator mutated Kubernetes before rejecting invalid target metadata" >&2
    exit 1
  fi
done

invalid_preview_annotator_heads=(
  AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA
  aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
  gaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
)
for invalid_preview_annotator_head in "${invalid_preview_annotator_heads[@]}"; do
  : >"$preview_annotator_log"
  if run_preview_annotator \
    pr-42 42 bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb "$invalid_preview_annotator_head" \
    cccccccccccccccccccccccccccccccccccccccc aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
    public 32000 2026-09-13T01:02:03Z \
    >"$TEMP_DIR/invalid-preview-annotator-head.output" \
    2>"$TEMP_DIR/invalid-preview-annotator-head.error"; then
    echo "preview namespace annotator accepted invalid head SHA: $invalid_preview_annotator_head" >&2
    exit 1
  fi
  if [[ -s "$preview_annotator_log" ]]; then
    echo "preview namespace annotator mutated Kubernetes before rejecting an invalid head SHA" >&2
    exit 1
  fi
done

preview_image_tag_129="$(printf 'z%.0s' {1..129})"
invalid_preview_annotator_image_tags=(
  ""
  "bad/tag"
  "bad:tag"
  "-bad"
  "$preview_image_tag_129"
)
for invalid_preview_annotator_image_tag in "${invalid_preview_annotator_image_tags[@]}"; do
  : >"$preview_annotator_log"
  if run_preview_annotator \
    pr-42 42 bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb \
    aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa cccccccccccccccccccccccccccccccccccccccc \
    "$invalid_preview_annotator_image_tag" public 32000 2026-09-13T01:02:03Z \
    >"$TEMP_DIR/invalid-preview-annotator-image-tag.output" \
    2>"$TEMP_DIR/invalid-preview-annotator-image-tag.error"; then
    echo "preview namespace annotator accepted invalid image tag: $invalid_preview_annotator_image_tag" >&2
    exit 1
  fi
  if [[ -s "$preview_annotator_log" ]]; then
    echo "preview namespace annotator mutated Kubernetes before rejecting an invalid image tag" >&2
    exit 1
  fi
done

bootstrap_extract_source="$(sed -n '/^extract_named_yaml_document() {$/,/^}$/p' "$bootstrap")"
eval "$bootstrap_extract_source"
cat >"$TEMP_DIR/bootstrap-document.yaml" <<'YAML'
apiVersion: admissionregistration.k8s.io/v1
kind: ValidatingAdmissionPolicy
prelude:
  name: earlier-non-metadata-name
metadata:
  name: expected-policy
spec:
  name: later-nested-name
YAML
extract_named_yaml_document \
  "$TEMP_DIR/bootstrap-document.yaml" \
  ValidatingAdmissionPolicy \
  expected-policy \
  "$TEMP_DIR/extracted-bootstrap-document.yaml"
cmp -s "$TEMP_DIR/bootstrap-document.yaml" "$TEMP_DIR/extracted-bootstrap-document.yaml"

controller_publish_step="$TEMP_DIR/controller-publish-step.sh"
python3 - "$runtime" "$controller_publish_step" <<'PY'
import sys
from pathlib import Path

import yaml

workflow = yaml.safe_load(Path(sys.argv[1]).read_text(encoding="utf-8"))
publish_step = next(
    step
    for step in workflow["jobs"]["publish-hosted-identity-controller"]["steps"]
    if step.get("name") == "Publish exact verified controller image"
)
Path(sys.argv[2]).write_text(
    "#!/usr/bin/env bash\n" + publish_step["run"],
    encoding="utf-8",
)
PY
chmod +x "$controller_publish_step"

controller_publish_stub_dir="$TEMP_DIR/controller-publish-stubs"
mkdir -p "$controller_publish_stub_dir"
cat >"$controller_publish_stub_dir/docker" <<'SH'
#!/usr/bin/env bash
set -euo pipefail

if [[ "$1" == image && "$2" == inspect ]]; then
  printf '%s\n' "${VERIFIED_IMAGE_ID:?}"
  exit 0
fi
if [[ "$1" != push || "$2" != "${CONTROLLER_IMAGE:?}" ]]; then
  echo "unexpected docker invocation: $*" >&2
  exit 2
fi

push_count=0
if [[ -f "${CONTROLLER_PUSH_COUNT:?}" ]]; then
  push_count="$(<"$CONTROLLER_PUSH_COUNT")"
fi
push_count=$((push_count + 1))
printf '%s\n' "$push_count" >"$CONTROLLER_PUSH_COUNT"

failed_digest="sha256:$(printf '1%.0s' {1..64})"
successful_digest="sha256:$(printf '2%.0s' {1..64})"
case "${CONTROLLER_PUSH_MODE:?}" in
  failed-then-success)
    if ((push_count == 1)); then
      printf 'misleading: digest: %s size: 1\n' "$failed_digest"
      exit 1
    fi
    printf 'trusted: digest: %s size: 2\n' "$successful_digest"
    ;;
  duplicate-success)
    printf 'trusted: digest: %s size: 2\n' "$successful_digest"
    printf 'duplicate: digest: %s size: 2\n' "$successful_digest"
    ;;
  zero-success)
    printf 'trusted: push completed without a digest\n'
    ;;
  always-fail)
    printf 'failed: digest: %s size: 1\n' "$failed_digest"
    exit 1
    ;;
  *)
    echo "unexpected controller push mode: $CONTROLLER_PUSH_MODE" >&2
    exit 2
    ;;
esac
SH
chmod +x "$controller_publish_stub_dir/docker"
cat >"$controller_publish_stub_dir/sleep" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
printf '%s\n' "$1" >>"${CONTROLLER_SLEEP_LOG:?}"
SH
chmod +x "$controller_publish_stub_dir/sleep"

controller_image="ghcr.io/example/controller:trusted"
controller_image_id="sha256:smoke-tested-controller"
controller_push_count="$TEMP_DIR/controller-push-count"
controller_sleep_log="$TEMP_DIR/controller-sleep.log"
controller_publish_output="$TEMP_DIR/controller-publish.output"
controller_publish_stdout="$TEMP_DIR/controller-publish.stdout"
successful_digest="sha256:$(printf '2%.0s' {1..64})"
if (
  cd "$ROOT_DIR"
  env \
    PATH="$controller_publish_stub_dir:$PATH" \
    CONTROLLER_IMAGE="$controller_image" \
    VERIFIED_IMAGE_ID="$controller_image_id" \
    CONTROLLER_PUSH_MODE=failed-then-success \
    CONTROLLER_PUSH_COUNT="$controller_push_count" \
    CONTROLLER_SLEEP_LOG="$controller_sleep_log" \
    GITHUB_OUTPUT="$controller_publish_output" \
    bash "$controller_publish_step" >"$controller_publish_stdout"
); then
  controller_publish_step_status=0
else
  controller_publish_step_status=$?
fi
controller_publish_push_count_observed='<missing>'
if [[ -f "$controller_push_count" ]]; then
  controller_publish_push_count_observed="$(<"$controller_push_count")"
fi
controller_publish_sleep_log_observed='<missing>'
if [[ -f "$controller_sleep_log" ]]; then
  controller_publish_sleep_log_observed="$(<"$controller_sleep_log")"
fi
controller_publish_output_observed='<missing>'
if [[ -f "$controller_publish_output" ]]; then
  controller_publish_output_observed="$(<"$controller_publish_output")"
fi
if [[ "$controller_publish_step_status" -ne 0 ]]; then
  printf 'controller publisher retry fixture extracted step failed: exit=%s pushes=%q sleeps=%q output=%q\n' \
    "$controller_publish_step_status" "$controller_publish_push_count_observed" \
    "$controller_publish_sleep_log_observed" "$controller_publish_output_observed" >&2
  exit 1
fi
if ! test "$controller_publish_push_count_observed" -eq 2; then
  printf 'controller publisher retry fixture push-count assertion failed: expected=2 observed=%q\n' \
    "$controller_publish_push_count_observed" >&2
  exit 1
fi
if ! grep -Fxq '5' "$controller_sleep_log"; then
  printf 'controller publisher retry fixture sleep assertion failed: expected a 5-second backoff entry observed=%q\n' \
    "$controller_publish_sleep_log_observed" >&2
  exit 1
fi
if ! grep -Fxq "digest=$successful_digest" "$controller_publish_output"; then
  printf 'controller publisher retry fixture digest assertion failed: expected=%q observed=%q\n' \
    "digest=$successful_digest" "$controller_publish_output_observed" >&2
  exit 1
fi
if grep -Fq "sha256:$(printf '1%.0s' {1..64})" "$controller_publish_output"; then
  printf 'controller publisher retry fixture leaked the failed digest into output: observed=%q\n' \
    "$controller_publish_output_observed" >&2
  exit 1
fi

assert_controller_publish_log_contains() {
  local assertion="$1"
  local expected="$2"
  local log_path="$3"
  local observed='<missing>'
  if [[ -f "$log_path" ]]; then
    observed="$(<"$log_path")"
  fi
  if ! grep -Fq -- "$expected" "$log_path" 2>/dev/null; then
    printf 'controller publisher %s assertion failed: expected=%q observed=%q file=%s\n' \
      "$assertion" "$expected" "$observed" "$log_path" >&2
    exit 1
  fi
}

assert_controller_publish_exact_line() {
  local assertion="$1"
  local expected="$2"
  local log_path="$3"
  local observed='<missing>'
  if [[ -f "$log_path" ]]; then
    observed="$(<"$log_path")"
  fi
  if ! grep -Fxq -- "$expected" "$log_path" 2>/dev/null; then
    printf 'controller publisher %s assertion failed: expected exact line=%q observed=%q file=%s\n' \
      "$assertion" "$expected" "$observed" "$log_path" >&2
    exit 1
  fi
}

assert_controller_publish_empty_output() {
  local assertion="$1"
  local output_path="$2"
  local observed='<missing>'
  if [[ -f "$output_path" ]]; then
    observed="$(<"$output_path")"
  fi
  if [[ -s "$output_path" ]]; then
    printf 'controller publisher %s assertion failed: expected empty output observed=%q file=%s\n' \
      "$assertion" "$observed" "$output_path" >&2
    exit 1
  fi
}

controller_duplicate_count="$TEMP_DIR/controller-duplicate-count"
controller_duplicate_output="$TEMP_DIR/controller-duplicate.output"
if (
  cd "$ROOT_DIR"
  env \
    PATH="$controller_publish_stub_dir:$PATH" \
    CONTROLLER_IMAGE="$controller_image" \
    VERIFIED_IMAGE_ID="$controller_image_id" \
    CONTROLLER_PUSH_MODE=duplicate-success \
    CONTROLLER_PUSH_COUNT="$controller_duplicate_count" \
    CONTROLLER_SLEEP_LOG="$TEMP_DIR/controller-duplicate-sleep.log" \
    GITHUB_OUTPUT="$controller_duplicate_output" \
    bash "$controller_publish_step" >"$TEMP_DIR/controller-duplicate.stdout" \
    2>"$TEMP_DIR/controller-duplicate.stderr"
); then
  echo "controller publication accepted more than one successful push digest" >&2
  exit 1
fi
assert_controller_publish_log_contains \
  'duplicate-digest rejection' \
  'did not report exactly one exact sha256 digest' \
  "$TEMP_DIR/controller-duplicate.stderr"
assert_controller_publish_empty_output \
  'duplicate-digest rejection' \
  "$controller_duplicate_output"

controller_zero_count="$TEMP_DIR/controller-zero-count"
controller_zero_output="$TEMP_DIR/controller-zero.output"
if (
  cd "$ROOT_DIR"
  env \
    PATH="$controller_publish_stub_dir:$PATH" \
    CONTROLLER_IMAGE="$controller_image" \
    VERIFIED_IMAGE_ID="$controller_image_id" \
    CONTROLLER_PUSH_MODE=zero-success \
    CONTROLLER_PUSH_COUNT="$controller_zero_count" \
    CONTROLLER_SLEEP_LOG="$TEMP_DIR/controller-zero-sleep.log" \
    GITHUB_OUTPUT="$controller_zero_output" \
    bash "$controller_publish_step" >"$TEMP_DIR/controller-zero.stdout" \
    2>"$TEMP_DIR/controller-zero.stderr"
); then
  echo "controller publication accepted a successful push without a digest" >&2
  exit 1
fi
assert_controller_publish_log_contains \
  'zero-digest rejection' \
  'did not report exactly one exact sha256 digest' \
  "$TEMP_DIR/controller-zero.stderr"
assert_controller_publish_empty_output \
  'zero-digest rejection' \
  "$controller_zero_output"

controller_failure_count="$TEMP_DIR/controller-failure-count"
controller_failure_output="$TEMP_DIR/controller-failure.output"
if (
  cd "$ROOT_DIR"
  env \
    PATH="$controller_publish_stub_dir:$PATH" \
    CONTROLLER_IMAGE="$controller_image" \
    VERIFIED_IMAGE_ID="$controller_image_id" \
    CONTROLLER_PUSH_MODE=always-fail \
    CONTROLLER_PUSH_COUNT="$controller_failure_count" \
    CONTROLLER_SLEEP_LOG="$TEMP_DIR/controller-failure-sleep.log" \
    GITHUB_OUTPUT="$controller_failure_output" \
    bash "$controller_publish_step" >"$TEMP_DIR/controller-failure.stdout" \
    2>"$TEMP_DIR/controller-failure.stderr"
); then
  echo "controller publication accepted three failed push attempts" >&2
  exit 1
fi
controller_failure_count_observed='<missing>'
if [[ -f "$controller_failure_count" ]]; then
  controller_failure_count_observed="$(<"$controller_failure_count")"
fi
if [[ "$controller_failure_count_observed" != 3 ]]; then
  printf 'controller publisher exhausted-retry attempt-count assertion failed: expected=3 observed=%q file=%s\n' \
    "$controller_failure_count_observed" "$controller_failure_count" >&2
  exit 1
fi
assert_controller_publish_exact_line \
  'exhausted-retry first backoff' \
  '5' \
  "$TEMP_DIR/controller-failure-sleep.log"
assert_controller_publish_exact_line \
  'exhausted-retry second backoff' \
  '10' \
  "$TEMP_DIR/controller-failure-sleep.log"
assert_controller_publish_log_contains \
  'exhausted-retry terminal failure' \
  'after 3 attempts' \
  "$TEMP_DIR/controller-failure.stderr"
assert_controller_publish_empty_output \
  'exhausted-retry failure' \
  "$controller_failure_output"

preview_derive_step="$TEMP_DIR/preview-derive-step.sh"
python3 - "$preview" "$preview_derive_step" <<'PY'
import sys
from pathlib import Path

import yaml

workflow = yaml.safe_load(Path(sys.argv[1]).read_text(encoding="utf-8"))
derive_step = next(
    step
    for step in workflow["jobs"]["preview-plan"]["steps"]
    if step.get("id") == "derive"
)
body = derive_step["run"]
for source, target in {
    "${{ github.event_name }}": "$EVENT_NAME",
    "${{ github.event.action }}": "$EVENT_ACTION",
    "${{ github.event.pull_request.number }}": "$EVENT_PR_NUMBER",
    "${{ github.event.pull_request.head.sha }}": "$EVENT_HEAD_SHA",
    "${{ github.event.pull_request.base.sha }}": "$EVENT_BASE_SHA",
}.items():
    body = body.replace(source, target)
Path(sys.argv[2]).write_text(
    "#!/usr/bin/env bash\nset -euo pipefail\n" + body,
    encoding="utf-8",
)
PY
chmod +x "$preview_derive_step"
preview_derive_stub_dir="$TEMP_DIR/preview-derive-stubs"
mkdir -p "$preview_derive_stub_dir"
cat >"$preview_derive_stub_dir/gh" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
[[ "$1" == api ]]
if [[ "$2" == repos/example/FireMUD/pulls/901/files\?per_page=100 ]]; then
  jq -cn --arg filename "${PREVIEW_DERIVE_CHANGED_FILES:-docs/readme.md}" '[[{filename: $filename}]]'
  exit 0
fi
if [[ "$2" == repos/example/FireMUD/git/ref/heads/develop ]]; then
  [[ "${PREVIEW_DERIVE_BASE_UNAVAILABLE:-false}" == false ]] || exit 1
  printf '%s\n' '{"ref":"refs/heads/develop","object":{"sha":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"}}'
  exit 0
fi
if [[ "$2" == repos/example/FireMUD/commits/cccccccccccccccccccccccccccccccccccccccc ]]; then
  if [[ "${PREVIEW_DERIVE_STALE_MERGE_PARENTS:-false}" == true ]]; then
    printf '%s\n' '{"sha":"cccccccccccccccccccccccccccccccccccccccc","parents":[{"sha":"dddddddddddddddddddddddddddddddddddddddd"},{"sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}]}'
  else
    printf '%s\n' '{"sha":"cccccccccccccccccccccccccccccccccccccccc","parents":[{"sha":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"},{"sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}]}'
  fi
  exit 0
fi
[[ $# -eq 2 && "$2" == repos/example/FireMUD/pulls/* ]]
printf '%s\n' "$*" >>"${PREVIEW_DERIVE_GH_LOG:?}"
call_count=0
if [[ -f "${PREVIEW_DERIVE_CALL_COUNT:?}" ]]; then
  call_count="$(<"$PREVIEW_DERIVE_CALL_COUNT")"
fi
call_count=$((call_count + 1))
printf '%s\n' "$call_count" >"$PREVIEW_DERIVE_CALL_COUNT"
sequence_name="PREVIEW_DERIVE_PR_JSON_${call_count}"
printf '%s\n' "${!sequence_name:-${PREVIEW_DERIVE_PR_JSON:?}}"
SH
chmod +x "$preview_derive_stub_dir/gh"

preview_derive_head_upper=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA
preview_derive_head_lower=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
preview_derive_base_upper=BBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBBB
preview_derive_base_lower=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb
preview_derive_merge_upper=CCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCCC
preview_derive_merge_lower=cccccccccccccccccccccccccccccccccccccccc
preview_derive_pr_json="{\"head\":{\"sha\":\"$preview_derive_head_upper\",\"repo\":{\"full_name\":\"example/FireMUD\"}},\"base\":{\"ref\":\"develop\",\"sha\":\"$preview_derive_base_upper\",\"repo\":{\"full_name\":\"example/FireMUD\"}},\"changed_files\":1,\"mergeable\":true,\"mergeable_state\":\"clean\",\"merge_commit_sha\":\"$preview_derive_merge_upper\"}"
run_preview_derive_dispatch() {
  local input_pr_number="$1"
  local input_head_sha="$2"
  local input_action="$3"
  local input_image_tag="$4"
  local input_preview_domain="$5"
  local output_path="$6"
  local error_path="$7"
  env \
    PATH="$preview_derive_stub_dir:$PATH" \
    EVENT_NAME=repository_dispatch \
    GITHUB_REF=refs/heads/develop \
    DEFAULT_BRANCH=develop \
    EVENT_ACTION=preview-deploy \
    EVENT_PR_NUMBER='' \
    EVENT_HEAD_SHA='' \
    EVENT_BASE_SHA='' \
    CLIENT_PR_NUMBER="$input_pr_number" \
    CLIENT_HEAD_SHA="$input_head_sha" \
    CLIENT_BASE_REF=develop \
    CLIENT_BASE_SHA="${PREVIEW_DERIVE_CLIENT_BASE_SHA:-$preview_derive_base_lower}" \
    CLIENT_MERGE_SHA="$preview_derive_merge_lower" \
    CLIENT_PROOF_RETRY_NAMESPACE_UID="${PREVIEW_DERIVE_RETRY_UID:-}" \
    CLIENT_PROOF_RETRY_NONCE="${PREVIEW_DERIVE_RETRY_NONCE:-}" \
    CLIENT_PREVIEW_DOMAIN="$input_preview_domain" \
    CLIENT_ACTION="$input_action" \
    CLIENT_IMAGE_TAG="$input_image_tag" \
    GITHUB_REPOSITORY=example/FireMUD \
    GH_TOKEN=fake \
    GITHUB_SHA="$preview_derive_head_lower" \
    PREVIEW_DERIVE_CHANGED_FILES="${PREVIEW_DERIVE_CHANGED_FILES:-docs/readme.md}" \
    PREVIEW_DERIVE_PR_JSON="${PREVIEW_DERIVE_PR_JSON:-$preview_derive_pr_json}" \
    PREVIEW_DERIVE_PR_JSON_1="${PREVIEW_DERIVE_PR_JSON_1:-}" \
    PREVIEW_DERIVE_PR_JSON_2="${PREVIEW_DERIVE_PR_JSON_2:-}" \
    PREVIEW_DERIVE_PR_JSON_3="${PREVIEW_DERIVE_PR_JSON_3:-}" \
    PREVIEW_DERIVE_PR_JSON_4="${PREVIEW_DERIVE_PR_JSON_4:-}" \
    PREVIEW_DERIVE_PR_JSON_5="${PREVIEW_DERIVE_PR_JSON_5:-}" \
    PREVIEW_DERIVE_CALL_COUNT="${output_path}.calls" \
    PREVIEW_MERGE_RETRY_DELAY_SECONDS="${PREVIEW_MERGE_RETRY_DELAY_SECONDS:-2}" \
    PREVIEW_DERIVE_GH_LOG="${output_path}.gh.log" \
    GITHUB_OUTPUT="$output_path" \
    bash "$preview_derive_step" >"${output_path}.stdout" 2>"$error_path"
}

preview_derive_output="$TEMP_DIR/preview-derive-uppercase.output"
preview_derive_error="$TEMP_DIR/preview-derive-uppercase.error"
run_preview_derive_dispatch \
  901 \
  "$preview_derive_head_lower" \
  deploy \
  "$preview_derive_base_lower" \
  preview.firedevops.net \
  "$preview_derive_output" \
  "$preview_derive_error"
grep -Fxq "head_sha=$preview_derive_head_lower" "$preview_derive_output"
grep -Fxq "image_tag=$preview_derive_base_lower" "$preview_derive_output"
grep -Fxq "base_sha=$preview_derive_base_lower" "$preview_derive_output"
grep -Fxq "merge_sha=$preview_derive_merge_lower" "$preview_derive_output"
test "$(wc -l <"${preview_derive_output}.gh.log")" -eq 2
grep -Fxq 'api repos/example/FireMUD/pulls/901' "${preview_derive_output}.gh.log"

preview_plan_retry_nonce=01234567-0123-4123-8123-0123456789ab
preview_derive_retry_pr_json="$(jq -c '. + {number:901,state:"open"}' <<<"$preview_derive_pr_json")"
for preview_retry_case in obsolete matching unreadable; do
  preview_retry_output="$TEMP_DIR/preview-derive-retry-$preview_retry_case.output"
  preview_retry_error="$TEMP_DIR/preview-derive-retry-$preview_retry_case.error"
  planned_base=dddddddddddddddddddddddddddddddddddddddd
  base_unavailable=false
  [[ "$preview_retry_case" != matching ]] || planned_base="$preview_derive_base_lower"
  [[ "$preview_retry_case" != unreadable ]] || base_unavailable=true
  retry_status=0
  PREVIEW_DERIVE_CLIENT_BASE_SHA="$planned_base" PREVIEW_DERIVE_BASE_UNAVAILABLE="$base_unavailable" \
    PREVIEW_DERIVE_PR_JSON="$preview_derive_retry_pr_json" PREVIEW_DERIVE_RETRY_UID=uid-pr-901 \
    PREVIEW_DERIVE_RETRY_NONCE="$preview_plan_retry_nonce" \
    run_preview_derive_dispatch 901 "$preview_derive_head_lower" deploy "$planned_base" preview.firedevops.net \
      "$preview_retry_output" "$preview_retry_error" || retry_status=$?
  case "$preview_retry_case" in
    obsolete)
      test "$retry_status" -eq 0
      test "$(cat "$preview_retry_output")" = "obsolete_retry_nonce=$preview_plan_retry_nonce"
      ;;
    matching)
      test "$retry_status" -eq 0
      grep -Fxq "proof_retry_nonce=$preview_plan_retry_nonce" "$preview_retry_output"
      grep -Fxq 'proof_retry_namespace_uid=uid-pr-901' "$preview_retry_output"
      grep -Fxq 'action=deploy' "$preview_retry_output"
      test -z "$(sed -n '/^obsolete_retry_nonce=/p' "$preview_retry_output")"
      ;;
    unreadable)
      test "$retry_status" -eq 1
      test ! -s "$preview_retry_output"
      grep -Fq 'Invalid pull request base ref' "$preview_retry_error"
      ;;
  esac
done

# Image classification sees a newer merge after the original plan check.
# Only a fresh exact same-repository PR observation may emit the no-handoff nonce.
preview_image_new_pr="$(jq -c '.head.sha = ("d" * 40) | .merge_commit_sha = ("e" * 40)' <<<"$preview_derive_retry_pr_json")"
for image_race_case in moved-head closed retargeted unchanged different-pr malformed-head; do
  image_race_output="$TEMP_DIR/preview-derive-image-race-$image_race_case.output"
  image_race_error="$TEMP_DIR/preview-derive-image-race-$image_race_case.error"
  case "$image_race_case" in
    moved-head) recovery_pr="$preview_image_new_pr" ;;
    closed) recovery_pr="$(jq -c '.state = "closed"' <<<"$preview_derive_retry_pr_json")" ;;
    retargeted) recovery_pr="$(jq -c '.base.ref = "main"' <<<"$preview_derive_retry_pr_json")" ;;
    unchanged) recovery_pr="$preview_derive_retry_pr_json" ;;
    different-pr) recovery_pr="$(jq -c '.number = 902' <<<"$preview_image_new_pr")" ;;
    malformed-head) recovery_pr="$(jq -c '.head.sha = "malformed"' <<<"$preview_image_new_pr")" ;;
  esac
  image_race_status=0
  PREVIEW_DERIVE_PR_JSON="$preview_derive_retry_pr_json" PREVIEW_DERIVE_PR_JSON_2="$preview_image_new_pr" \
    PREVIEW_DERIVE_PR_JSON_3="$recovery_pr" PREVIEW_DERIVE_RETRY_UID=uid-pr-901 \
    PREVIEW_DERIVE_RETRY_NONCE="$preview_plan_retry_nonce" \
    run_preview_derive_dispatch 901 "$preview_derive_head_lower" deploy "$preview_derive_base_lower" preview.firedevops.net \
      "$image_race_output" "$image_race_error" || image_race_status=$?
  grep -Fq 'merge SHA is missing or does not match the requested tested merge' "$image_race_error"
  test "$(cat "${image_race_output}.calls")" -eq 3
  case "$image_race_case" in
    moved-head|closed|retargeted)
      test "$image_race_status" -eq 0
      test "$(cat "$image_race_output")" = "obsolete_retry_nonce=$preview_plan_retry_nonce"
      ;;
    *)
      test "$image_race_status" -eq 1
      test ! -s "$image_race_output"
      ;;
  esac
done

preview_derive_runtime_output="$TEMP_DIR/preview-derive-runtime.output"
PREVIEW_DERIVE_CHANGED_FILES='.github/workflows/runtime-images.yml' run_preview_derive_dispatch \
  901 \
  "$preview_derive_head_lower" \
  deploy \
  "pr-merge-$preview_derive_merge_lower" \
  preview.firedevops.net \
  "$preview_derive_runtime_output" \
  "$TEMP_DIR/preview-derive-runtime.error"
grep -Fxq "image_tag=pr-merge-$preview_derive_merge_lower" "$preview_derive_runtime_output"

preview_derive_snapshot_output="$TEMP_DIR/preview-derive-snapshot.output"
run_preview_derive_dispatch \
  901 \
  "$preview_derive_head_lower" \
  deploy \
  '' \
  preview.firedevops.net \
  "$preview_derive_snapshot_output" \
  "$TEMP_DIR/preview-derive-snapshot.error"
grep -Fxq "head_sha=$preview_derive_head_lower" "$preview_derive_snapshot_output"
grep -Fxq "base_sha=$preview_derive_base_lower" "$preview_derive_snapshot_output"
test "$(wc -l <"${preview_derive_snapshot_output}.gh.log")" -eq 2

for invalid_snapshot_case in missing-head malformed-base; do
  invalid_snapshot_output="$TEMP_DIR/preview-derive-${invalid_snapshot_case}.output"
  case "$invalid_snapshot_case" in
    missing-head)
      invalid_snapshot_json="{\"head\":{\"repo\":{\"full_name\":\"example/FireMUD\"}},\"base\":{\"ref\":\"develop\",\"sha\":\"$preview_derive_base_upper\",\"repo\":{\"full_name\":\"example/FireMUD\"}}}"
      expected_snapshot_error='::error title=Invalid pull request metadata::Expected string current head SHA and base ref.'
      ;;
    malformed-base)
      invalid_snapshot_json="{\"head\":{\"sha\":\"$preview_derive_head_upper\",\"repo\":{\"full_name\":\"example/FireMUD\"}},\"base\":{\"ref\":\"not a ref\",\"sha\":\"$preview_derive_base_upper\",\"repo\":{\"full_name\":\"example/FireMUD\"}},\"mergeable\":true,\"mergeable_state\":\"clean\",\"merge_commit_sha\":\"$preview_derive_merge_upper\"}"
      expected_snapshot_error='::error title=Invalid pull request metadata::Expected a 40-character hexadecimal current head SHA and a valid base ref.'
      ;;
  esac
  if PREVIEW_DERIVE_PR_JSON="$invalid_snapshot_json" run_preview_derive_dispatch \
    901 \
    "$preview_derive_head_lower" \
    deploy \
    '' \
    preview.firedevops.net \
    "$invalid_snapshot_output" \
    "$TEMP_DIR/preview-derive-${invalid_snapshot_case}.error"; then
    echo "preview plan accepted ${invalid_snapshot_case} pull request metadata" >&2
    exit 1
  fi
  grep -Fxq "$expected_snapshot_error" \
    "$TEMP_DIR/preview-derive-${invalid_snapshot_case}.error"
done

preview_derive_invalid_output="$TEMP_DIR/preview-derive-invalid.output"
preview_derive_invalid_error="$TEMP_DIR/preview-derive-invalid.error"
if run_preview_derive_dispatch \
  901 \
  not-a-sha \
  deploy \
  Pr-901-CustomTag \
  preview.firedevops.net \
  "$preview_derive_invalid_output" \
  "$preview_derive_invalid_error"; then
  echo "preview plan accepted a noncanonical workflow-dispatch head SHA" >&2
  exit 1
fi
grep -Fxq \
  '::error title=Noncanonical preview head SHA::Expected lowercase hexadecimal input.' \
  "$preview_derive_invalid_error"
test ! -e "${preview_derive_invalid_output}.gh.log"

preview_derive_default_output="$TEMP_DIR/preview-derive-default.output"
run_preview_derive_dispatch \
  901 \
  "$preview_derive_head_lower" \
  deploy \
  '' \
  preview.firedevops.net \
  "$preview_derive_default_output" \
  "$TEMP_DIR/preview-derive-default.error"
grep -Fxq "image_tag=${preview_derive_base_lower}" "$preview_derive_default_output"

preview_derive_pending_json="{\"head\":{\"sha\":\"$preview_derive_head_upper\",\"repo\":{\"full_name\":\"example/FireMUD\"}},\"base\":{\"ref\":\"develop\",\"sha\":\"$preview_derive_base_upper\",\"repo\":{\"full_name\":\"example/FireMUD\"}},\"mergeable\":null,\"mergeable_state\":\"unknown\"}"
preview_derive_pending_output="$TEMP_DIR/preview-derive-pending.output"
preview_derive_ready_target="$(jq -c '. + {state:"open",user:{login:"current-author"},
  labels:[{name:"preview:priority",id:1}]}' <<<"$preview_derive_pr_json")"
PREVIEW_MERGE_RETRY_DELAY_SECONDS=0 \
PREVIEW_DERIVE_PR_JSON_1="$preview_derive_pending_json" \
PREVIEW_DERIVE_PR_JSON_2="$preview_derive_ready_target" \
run_preview_derive_dispatch \
  901 \
  "$preview_derive_head_lower" \
  deploy \
  '' \
  preview.firedevops.net \
  "$preview_derive_pending_output" \
  "$TEMP_DIR/preview-derive-pending.error"
grep -Fxq "merge_sha=${preview_derive_merge_lower}" "$preview_derive_pending_output"
grep -Fxq 'base_ref=develop' "$preview_derive_pending_output"
sed -n 's/^target_metadata_json=//p' "$preview_derive_pending_output" | jq -e '
  . == {state:"open",author:"current-author",labels:[{name:"preview:priority"}]}
' >/dev/null
test "$(<"${preview_derive_pending_output}.calls")" -eq 3

preview_derive_conflict_json="{\"head\":{\"sha\":\"$preview_derive_head_upper\",\"repo\":{\"full_name\":\"example/FireMUD\"}},\"base\":{\"ref\":\"develop\",\"sha\":\"$preview_derive_base_upper\",\"repo\":{\"full_name\":\"example/FireMUD\"}},\"mergeable\":false,\"mergeable_state\":\"dirty\"}"
preview_derive_conflict_output="$TEMP_DIR/preview-derive-conflict.output"
if PREVIEW_DERIVE_PR_JSON_1="$preview_derive_conflict_json" run_preview_derive_dispatch \
  901 \
  "$preview_derive_head_lower" \
  deploy \
  '' \
  preview.firedevops.net \
  "$preview_derive_conflict_output" \
  "$TEMP_DIR/preview-derive-conflict.error"; then
  echo "preview plan accepted a conflicting pull request test merge" >&2
  exit 1
fi
grep -Fxq \
  '::error title=Preview merge conflict::The current pull request cannot be rendered because GitHub reports a conflicting test merge.' \
  "$TEMP_DIR/preview-derive-conflict.error"
test "$(<"${preview_derive_conflict_output}.calls")" -eq 1

preview_derive_exhaustion_output="$TEMP_DIR/preview-derive-exhaustion.output"
if PREVIEW_MERGE_RETRY_DELAY_SECONDS=0 \
  PREVIEW_DERIVE_PR_JSON_1="$preview_derive_pending_json" \
  PREVIEW_DERIVE_PR_JSON_2="$preview_derive_pending_json" \
  PREVIEW_DERIVE_PR_JSON_3="$preview_derive_pending_json" \
  PREVIEW_DERIVE_PR_JSON_4="$preview_derive_pending_json" \
  PREVIEW_DERIVE_PR_JSON_5="$preview_derive_pending_json" \
  run_preview_derive_dispatch \
    901 \
    "$preview_derive_head_lower" \
    deploy \
    '' \
    preview.firedevops.net \
    "$preview_derive_exhaustion_output" \
    "$TEMP_DIR/preview-derive-exhaustion.error"; then
  echo "preview plan accepted an unresolved pull request test merge" >&2
  exit 1
fi
grep -Fxq \
  '::error title=Preview merge computation unavailable::GitHub did not report a ready test merge after 5 attempts.' \
  "$TEMP_DIR/preview-derive-exhaustion.error"
test "$(<"${preview_derive_exhaustion_output}.calls")" -eq 5

run_preview_derive_target() {
  local input_head_sha="$1"
  local input_base_sha="$2"
  local output_path="$3"
  local error_path="$4"
  env \
    PATH="$preview_derive_stub_dir:$PATH" \
    EVENT_NAME=pull_request \
    GITHUB_REF=refs/pull/901/merge \
    DEFAULT_BRANCH=develop \
    EVENT_ACTION=synchronize \
    EVENT_PR_NUMBER=901 \
    EVENT_HEAD_SHA="$input_head_sha" \
    EVENT_BASE_SHA="$input_base_sha" \
    CLIENT_PR_NUMBER='' \
    CLIENT_HEAD_SHA='' \
    CLIENT_PREVIEW_DOMAIN='' \
    CLIENT_ACTION='' \
    GITHUB_REPOSITORY=example/FireMUD \
    GH_TOKEN=fake \
    GITHUB_SHA="$preview_derive_merge_lower" \
    PREVIEW_DERIVE_PR_JSON="$preview_derive_pr_json" \
    PREVIEW_DERIVE_PR_JSON_1='' \
    PREVIEW_DERIVE_PR_JSON_2='' \
    PREVIEW_DERIVE_PR_JSON_3='' \
    PREVIEW_DERIVE_PR_JSON_4='' \
    PREVIEW_DERIVE_PR_JSON_5='' \
    PREVIEW_DERIVE_CALL_COUNT="${output_path}.calls" \
    PREVIEW_DERIVE_STALE_MERGE_PARENTS="${PREVIEW_DERIVE_STALE_MERGE_PARENTS:-false}" \
    PREVIEW_MERGE_RETRY_DELAY_SECONDS=0 \
    PREVIEW_DERIVE_GH_LOG="${output_path}.gh.log" \
    GITHUB_OUTPUT="$output_path" \
    bash "$preview_derive_step" >"${output_path}.stdout" 2>"$error_path"
}

preview_derive_stale_head_output="$TEMP_DIR/preview-derive-stale-head.output"
if run_preview_derive_target \
  "$preview_derive_base_lower" \
  "$preview_derive_base_lower" \
  "$preview_derive_stale_head_output" \
  "$TEMP_DIR/preview-derive-stale-head.error"; then
  echo "preview plan accepted a stale pull_request head SHA" >&2
  exit 1
fi
grep -Fxq \
  '::error title=Stale preview head SHA::Supplied head SHA does not equal the current pull request head.' \
  "$TEMP_DIR/preview-derive-stale-head.error"

preview_derive_stale_base_output="$TEMP_DIR/preview-derive-stale-base.output"
run_preview_derive_target \
  "$preview_derive_head_lower" \
  "$preview_derive_head_lower" \
  "$preview_derive_stale_base_output" \
  "$TEMP_DIR/preview-derive-stale-base.error"
grep -Fxq "base_sha=$preview_derive_base_lower" "$preview_derive_stale_base_output"
grep -Fxq 'base_refresh_required=true' "$preview_derive_stale_base_output"

preview_derive_stale_merge_output="$TEMP_DIR/preview-derive-stale-merge.output"
if PREVIEW_DERIVE_STALE_MERGE_PARENTS=true \
  PREVIEW_MERGE_RETRY_DELAY_SECONDS=0 \
  run_preview_derive_target \
    "$preview_derive_head_lower" \
    "$preview_derive_base_lower" \
    "$preview_derive_stale_merge_output" \
    "$TEMP_DIR/preview-derive-stale-merge.error"; then
  echo "preview plan accepted a merge commit with stale parents" >&2
  exit 1
fi
grep -Fxq \
  '::error title=Preview merge computation unavailable::The current test-merge commit does not have the exact current base and head parents after 5 attempts.' \
  "$TEMP_DIR/preview-derive-stale-merge.error"

hostile_dispatch_marker="$TEMP_DIR/hostile-dispatch-executed"
hostile_dispatch_payload="\"; printf injected >\"$hostile_dispatch_marker\"; #"
invalid_dispatch_index=0
for invalid_dispatch_case in hostile-pr hostile-sha invalid-action; do
  invalid_dispatch_index=$((invalid_dispatch_index + 1))
  invalid_dispatch_output="$TEMP_DIR/preview-derive-invalid-dispatch-${invalid_dispatch_index}.output"
  invalid_dispatch_error="$TEMP_DIR/preview-derive-invalid-dispatch-${invalid_dispatch_index}.error"
  input_pr_number=901
  input_head_sha="$preview_derive_head_lower"
  input_action=deploy
  expected_error=''
  case "$invalid_dispatch_case" in
    hostile-pr)
      input_pr_number="$hostile_dispatch_payload"
      expected_error='::error title=Invalid preview PR number::'
      ;;
    hostile-sha)
      input_head_sha="$hostile_dispatch_payload"
      expected_error='::error title=Noncanonical preview head SHA::'
      ;;
    invalid-action)
      input_action='deploy; destroy'
      expected_error='::error title=Invalid preview dispatch action::'
      ;;
  esac
  if run_preview_derive_dispatch \
    "$input_pr_number" \
    "$input_head_sha" \
    "$input_action" \
    Pr-901-CustomTag \
    preview.firedevops.net \
    "$invalid_dispatch_output" \
    "$invalid_dispatch_error"; then
    echo "preview plan accepted invalid workflow-dispatch identity input" >&2
    exit 1
  fi
  grep -Fq "$expected_error" "$invalid_dispatch_error"
  test ! -s "$invalid_dispatch_output"
  test ! -e "${invalid_dispatch_output}.gh.log"
  test ! -e "$hostile_dispatch_marker"
done

preview_image_tag_129="$(printf 'z%.0s' {1..129})"
preview_derive_ignored_tag_output="$TEMP_DIR/preview-derive-ignored-tag.output"
if run_preview_derive_dispatch \
  901 \
  "$preview_derive_head_lower" \
  deploy \
  "$preview_image_tag_129" \
  preview.firedevops.net \
  "$preview_derive_ignored_tag_output" \
  "$TEMP_DIR/preview-derive-ignored-tag.error"; then
  echo "preview plan accepted a stale typed image identity" >&2
  exit 1
fi
grep -Fxq '::error title=Stale preview image identity::The current PR image identity no longer matches the reconciler request.' \
  "$TEMP_DIR/preview-derive-ignored-tag.error"

invalid_domain_index=0
for invalid_preview_domain in \
  'preview."invalid' \
  $'preview.firedevops.net\nforged-output'; do
  invalid_domain_index=$((invalid_domain_index + 1))
  invalid_domain_output="$TEMP_DIR/preview-derive-invalid-domain-${invalid_domain_index}.output"
  invalid_domain_error="$TEMP_DIR/preview-derive-invalid-domain-${invalid_domain_index}.error"
  if run_preview_derive_dispatch \
    901 \
    "$preview_derive_head_lower" \
    deploy \
    "$preview_derive_base_lower" \
    "$invalid_preview_domain" \
    "$invalid_domain_output" \
    "$invalid_domain_error"; then
    echo "preview plan accepted invalid workflow-dispatch preview domain" >&2
    exit 1
  fi
  grep -Fq '::error title=Invalid preview domain override::' "$invalid_domain_error"
  test ! -s "$invalid_domain_output"
  test ! -e "${invalid_domain_output}.gh.log"
done

# Execute the shared rollout inventory with a strict kubectl stub. This proves
# every canonical deployment is checked in order with the caller-supplied
# namespace and timeout.
runtime_rollout_stub_dir="$TEMP_DIR/runtime-rollout-stubs"
runtime_rollout_log="$TEMP_DIR/runtime-rollouts.log"
mkdir -p "$runtime_rollout_stub_dir"
cat >"$runtime_rollout_stub_dir/kubectl" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
[[ $# -eq 6 ]]
[[ "$1" == -n && "$2" == "${RUNTIME_ROLLOUT_NAMESPACE:?}" ]]
[[ "$3" == rollout && "$4" == status ]]
[[ "$5" == deployment/* ]]
[[ "$6" == "--timeout=${RUNTIME_ROLLOUT_TIMEOUT:?}s" ]]
printf '%s\n' "$5" >>"${RUNTIME_ROLLOUT_LOG:?}"
SH
chmod +x "$runtime_rollout_stub_dir/kubectl"
env \
  PATH="$runtime_rollout_stub_dir:$PATH" \
  RUNTIME_ROLLOUT_NAMESPACE=pr-42 \
  RUNTIME_ROLLOUT_TIMEOUT=120 \
  RUNTIME_ROLLOUT_LOG="$runtime_rollout_log" \
  bash "$runtime_rollout_waiter" pr-42 120
expected_runtime_rollouts=$'deployment/postgres\ndeployment/redis-coord\ndeployment/redis-cache\ndeployment/minio\ndeployment/account-service\ndeployment/automation-scripting-service\ndeployment/entity-management-service\ndeployment/game-design-service\ndeployment/game-logic-service\ndeployment/game-session-service\ndeployment/logging-admin-service\ndeployment/social-groups-service\ndeployment/spring-cloud-gateway\ndeployment/tcp-proxy-service\ndeployment/world-management-service'
test "$(<"$runtime_rollout_log")" = "$expected_runtime_rollouts"

for runtime_rollout_case in "dev 1" "pr-1 3600"; do
  read -r runtime_rollout_namespace runtime_rollout_timeout <<<"$runtime_rollout_case"
  : >"$runtime_rollout_log"
  env \
    PATH="$runtime_rollout_stub_dir:$PATH" \
    RUNTIME_ROLLOUT_NAMESPACE="$runtime_rollout_namespace" \
    RUNTIME_ROLLOUT_TIMEOUT="$runtime_rollout_timeout" \
    RUNTIME_ROLLOUT_LOG="$runtime_rollout_log" \
    bash "$runtime_rollout_waiter" "$runtime_rollout_namespace" "$runtime_rollout_timeout"
  test "$(<"$runtime_rollout_log")" = "$expected_runtime_rollouts"
done

for invalid_runtime_rollout_namespace in "" dev-identity pr-0 pr-01 pr-abc pr-42-identity; do
  if bash "$runtime_rollout_waiter" "$invalid_runtime_rollout_namespace" 120 \
    >"$TEMP_DIR/invalid-runtime-rollout-namespace.output" \
    2>"$TEMP_DIR/invalid-runtime-rollout-namespace.error"; then
    echo "runtime rollout waiter accepted invalid namespace: $invalid_runtime_rollout_namespace" >&2
    exit 1
  fi
  expected_runtime_rollout_namespace_error='runtime namespace must match dev or pr-[1-9][0-9]{0,50}'
  if [[ -z "$invalid_runtime_rollout_namespace" ]]; then
    expected_runtime_rollout_namespace_error='runtime namespace is required'
  fi
  grep -Fxq "$expected_runtime_rollout_namespace_error" \
    "$TEMP_DIR/invalid-runtime-rollout-namespace.error"
done
for invalid_runtime_rollout_timeout in 0 invalid 3601 99999999999999999999; do
  if bash "$runtime_rollout_waiter" pr-42 "$invalid_runtime_rollout_timeout" \
    >"$TEMP_DIR/invalid-runtime-rollout-timeout.output" \
    2>"$TEMP_DIR/invalid-runtime-rollout-timeout.error"; then
    echo "runtime rollout waiter accepted invalid timeout: $invalid_runtime_rollout_timeout" >&2
    exit 1
  fi
  grep -Fxq 'per_deployment_timeout_seconds must be an integer between 1 and 3600' \
    "$TEMP_DIR/invalid-runtime-rollout-timeout.error"
done

# Execute the exact credential step with a stateful Kubernetes stub. The first
# pass creates the application, MinIO, and JWT resources from random values;
# the second pass must reuse every exact stored byte without regenerating them.
credential_script="$credential_source"

credential_stub_dir="$TEMP_DIR/credential-stubs"
credential_state_root="$TEMP_DIR/credential-state"
mkdir -p "$credential_stub_dir" "$credential_state_root"
cat >"$credential_stub_dir/openssl" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
[[ $# -eq 3 && "$1" == rand && "$2" == -hex ]]
case "$3" in
  16)
    value=11111111111111111111111111111111
    ;;
  32)
    count=0
    if [[ -f "${CREDENTIAL_OPENSSL_COUNT:?}" ]]; then
      count="$(<"$CREDENTIAL_OPENSSL_COUNT")"
    fi
    count=$((count + 1))
    printf '%s\n' "$count" >"$CREDENTIAL_OPENSSL_COUNT"
    case "$count" in
      1) value=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa ;;
      2) value=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb ;;
      3) value=cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc ;;
      *) value=dddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddddd ;;
    esac
    ;;
  *)
    exit 2
    ;;
esac
printf 'rand-hex-%s\n' "$3" >>"${CREDENTIAL_OPENSSL_LOG:?}"
printf '%s\n' "$value"
SH
cat >"$credential_stub_dir/kubectl" <<'SH'
#!/usr/bin/env bash
set -euo pipefail

[[ "$1" == -n && "$2" == "${RUNTIME_NAMESPACE:?}" ]]
namespace="$2"
shift 2
if [[ "$1" == apply ]]; then
  [[ "$2" == -f && "$3" == - ]]
  cat >/dev/null
  printf 'apply\n' >>"${CREDENTIAL_KUBECTL_LOG:?}"
  exit 0
fi
validate_from_files() {
  local argument specification key path
  for argument in "$@"; do
    [[ "$argument" == --from-file=*=* ]]
    specification="${argument#--from-file=}"
    key="${specification%%=*}"
    path="${specification#*=}"
    [[ -n "$key" && -f "$path" ]]
    [[ "$(stat -c '%a' "$path")" == 600 ]]
    [[ "$(stat -c '%a' "$(dirname "$path")")" == 700 ]]
    printf '%s\n' "$path" >>"${CREDENTIAL_FILE_LOG:?}"
  done
}
if [[ "$1" == get && ( "$2" == secret || "$2" == configmap ) ]]; then
  [[ $# -eq 6 && "$4" == --ignore-not-found && "$5" == -o && "$6" == json ]]
  resource_name="$3"
  printf 'get %s\n' "$resource_name" >>"${CREDENTIAL_KUBECTL_LOG:?}"
  state_path="${CREDENTIAL_STATE_DIR:?}/${resource_name}.json"
  if [[ -f "$state_path" ]]; then
    cat "$state_path"
  fi
  exit 0
fi
if [[ "$1" == create && "$2" == serviceaccount ]]; then
  printf 'apiVersion: v1\nkind: ServiceAccount\nmetadata:\n  name: firemud-app\n  namespace: %s\n' "$namespace"
  exit 0
fi
if [[ "$1" == create && "$2" == configmap ]]; then
  configmap_name="$3"
  shift 3
  state_path="${CREDENTIAL_STATE_DIR:?}/${configmap_name}.json"
  [[ ! -e "$state_path" ]]
  validate_from_files "$@"
  if [[ "${CREDENTIAL_RACE_CREATE:-}" == "$configmap_name" ]]; then
    cp -- "${CREDENTIAL_RACE_SOURCE:?}" "$state_path"
    printf 'race %s\n' "$configmap_name" >>"${CREDENTIAL_KUBECTL_LOG:?}"
    echo "Error from server (AlreadyExists): configmaps \"${configmap_name}\" already exists" >&2
    exit 1
  fi
  python3 - "$state_path" "$namespace" "$configmap_name" "$@" <<'PY'
import json
import sys
from pathlib import Path

state_path = Path(sys.argv[1])
namespace = sys.argv[2]
name = sys.argv[3]
data = {}
for argument in sys.argv[4:]:
    if not argument.startswith("--from-file="):
        raise SystemExit(f"unexpected create argument: {argument}")
    key, path = argument.removeprefix("--from-file=").split("=", 1)
    data[key] = Path(path).read_text(encoding="utf-8")
state_path.write_text(
    json.dumps(
        {
            "apiVersion": "v1",
            "kind": "ConfigMap",
            "metadata": {"name": name, "namespace": namespace},
            "data": data,
        },
        sort_keys=True,
    ),
    encoding="utf-8",
)
PY
  printf 'create %s\n' "$configmap_name" >>"${CREDENTIAL_KUBECTL_LOG:?}"
  exit 0
fi
if [[ "$1" == create && "$2" == secret && "$3" == generic ]]; then
  secret_name="$4"
  shift 4
  if [[ " $* " == *" --dry-run=client "* ]]; then
    printf 'apiVersion: v1\nkind: Secret\nmetadata:\n  name: %s\n  namespace: %s\ntype: Opaque\n' \
      "$secret_name" "$namespace"
    exit 0
  fi
  state_path="${CREDENTIAL_STATE_DIR:?}/${secret_name}.json"
  [[ ! -e "$state_path" ]]
  validate_from_files "$@"
  if [[ "${CREDENTIAL_RACE_CREATE:-}" == "$secret_name" ]]; then
    cp -- "${CREDENTIAL_RACE_SOURCE:?}" "$state_path"
    printf 'race %s\n' "$secret_name" >>"${CREDENTIAL_KUBECTL_LOG:?}"
    echo "Error from server (AlreadyExists): secrets \"${secret_name}\" already exists" >&2
    exit 1
  fi
  if [[ "${CREDENTIAL_FAIL_CREATE:-}" == "$secret_name" ]]; then
    exit 42
  fi
  python3 - "$state_path" "$namespace" "$secret_name" "$@" <<'PY'
import base64
import json
import sys
from pathlib import Path

state_path = Path(sys.argv[1])
namespace = sys.argv[2]
name = sys.argv[3]
data = {}
for argument in sys.argv[4:]:
    if not argument.startswith("--from-file="):
        raise SystemExit(f"unexpected create argument: {argument}")
    key, path = argument.removeprefix("--from-file=").split("=", 1)
    data[key] = base64.b64encode(Path(path).read_bytes()).decode("ascii")
state_path.write_text(
    json.dumps(
        {
            "apiVersion": "v1",
            "kind": "Secret",
            "metadata": {"name": name, "namespace": namespace},
            "type": "Opaque",
            "data": data,
        },
        sort_keys=True,
    ),
    encoding="utf-8",
)
PY
  printf 'create %s\n' "$secret_name" >>"${CREDENTIAL_KUBECTL_LOG:?}"
  exit 0
fi

printf 'unexpected fake kubectl invocation: %s\n' "$*" >&2
exit 2
SH
chmod +x "$credential_stub_dir/openssl" "$credential_stub_dir/kubectl"

run_credential_step() {
  local state_dir="$1"
  local output="$2"
  local error="$3"
  local fail_create="${4:-}"
  local runtime_namespace="${5-pr-42}"
  local race_create="${6:-}"
  local race_source="${7:-}"
  env \
    PATH="$credential_stub_dir:$PATH" \
    RUNTIME_NAMESPACE="$runtime_namespace" \
    CREDENTIAL_STATE_DIR="$state_dir" \
    CREDENTIAL_OPENSSL_COUNT="$state_dir/openssl-count" \
    CREDENTIAL_OPENSSL_LOG="$state_dir/openssl.log" \
    CREDENTIAL_KUBECTL_LOG="$state_dir/kubectl.log" \
    CREDENTIAL_FILE_LOG="$state_dir/credential-files.log" \
    CREDENTIAL_FAIL_CREATE="$fail_create" \
    CREDENTIAL_RACE_CREATE="$race_create" \
    CREDENTIAL_RACE_SOURCE="$race_source" \
    RUNNER_TEMP="$state_dir" \
    bash "$credential_script" >"$output" 2>"$error"
}

credential_function_library="$TEMP_DIR/provision-runtime-credential-functions.sh"
awk '/^firemud_secret_exists=false$/ { exit } { print }' \
  "$credential_script" >"$credential_function_library"
valid_postgres_user="$(printf firemud | base64 --wrap=0)"
valid_access_key="$(printf strong-access | base64 --wrap=0)"
valid_secret_key="$(printf strong-secret | base64 --wrap=0)"
conditional_firemud_json="$(
  jq -nc \
    --arg user "$valid_postgres_user" \
    --arg password '%%%' \
    --arg access "$valid_access_key" \
    --arg secret "$valid_secret_key" \
    '{apiVersion:"v1",kind:"Secret",metadata:{name:"firemud-secret",namespace:"pr-42"},type:"Opaque",data:{FIREMUD_POSTGRES_USER:$user,FIREMUD_POSTGRES_PASSWORD:$password,ASSET_STORE_ACCESS_KEY:$access,ASSET_STORE_SECRET_KEY:$secret}}'
)"
conditional_minio_json="$(
  jq -nc \
    --arg access '%%%' \
    --arg secret "$valid_secret_key" \
    '{apiVersion:"v1",kind:"Secret",metadata:{name:"minio-credentials",namespace:"pr-42"},type:"Opaque",data:{accessKey:$access,secretKey:$secret}}'
)"
conditional_jwt_json="$(
  jq -nc \
    --arg key '%%%' \
    '{apiVersion:"v1",kind:"Secret",metadata:{name:"jwt-signing-keys",namespace:"pr-42"},type:"Opaque",data:{"current.key":$key}}'
)"

assert_loader_rejects_in_conditional() {
  local loader="$1"
  local secret_json="$2"
  local secret_name="$3"
  local state_dir="$credential_state_root/conditional-${loader}"
  local output="$TEMP_DIR/conditional-${loader}.output"
  local error="$TEMP_DIR/conditional-${loader}.error"
  local status
  mkdir -p "$state_dir"
  # shellcheck disable=SC2016 # The child shell expands the explicitly exported fixture values.
  if env \
    PATH="$credential_stub_dir:$PATH" \
    RUNTIME_NAMESPACE=pr-42 \
    RUNNER_TEMP="$state_dir" \
    CREDENTIAL_FUNCTION_LIBRARY="$credential_function_library" \
    LOADER="$loader" \
    SECRET_JSON="$secret_json" \
    bash -c '
      source "$CREDENTIAL_FUNCTION_LIBRARY"
      if "$LOADER" "$SECRET_JSON"; then
        exit 0
      fi
      exit 42
    ' >"$output" 2>"$error"; then
    echo "$loader accepted a malformed secret in conditional context" >&2
    exit 1
  else
    status=$?
  fi
  if [[ "$status" -ne 42 ]]; then
    echo "$loader did not propagate its decode status to the conditional caller" >&2
    exit 1
  fi
  grep -Fq "Existing Secret pr-42/${secret_name} is invalid" "$error"
}

assert_loader_rejects_in_conditional \
  load_firemud_secret "$conditional_firemud_json" firemud-secret
assert_loader_rejects_in_conditional \
  load_minio_secret "$conditional_minio_json" minio-credentials
assert_loader_rejects_in_conditional \
  load_jwt_signing_secret "$conditional_jwt_json" jwt-signing-keys

assert_credential_files_removed() {
  local state_dir="$1"
  local path
  if [[ ! -e "$state_dir/credential-files.log" ]]; then
    return
  fi
  while IFS= read -r path; do
    [[ ! -e "$path" ]]
    [[ ! -e "$(dirname "$path")" ]]
  done <"$state_dir/credential-files.log"
}

for invalid_runtime_namespace in "" dev pr-0 pr-01 pr-abc pr-42/escape; do
  invalid_state="$credential_state_root/invalid-${invalid_runtime_namespace//\//-}"
  mkdir -p "$invalid_state"
  if run_credential_step "$invalid_state" \
    "$TEMP_DIR/invalid-credential-${invalid_runtime_namespace//\//-}.output" \
    "$TEMP_DIR/invalid-credential-${invalid_runtime_namespace//\//-}.error" \
    "" "$invalid_runtime_namespace"; then
    echo "credential step accepted invalid runtime namespace: $invalid_runtime_namespace" >&2
    exit 1
  fi
  test ! -e "$invalid_state/kubectl.log"
  invalid_error="$TEMP_DIR/invalid-credential-${invalid_runtime_namespace//\//-}.error"
  if [[ -z "$invalid_runtime_namespace" ]]; then
    grep -Fxq 'runtime namespace is required' "$invalid_error"
  else
    grep -Fxq 'runtime namespace must match pr-[1-9][0-9]{0,50}' "$invalid_error"
  fi
done

for missing_dependency in jq openssl base64 sha256sum; do
  missing_dependency_dir="$credential_state_root/missing-${missing_dependency}-bin"
  missing_dependency_error="$TEMP_DIR/missing-${missing_dependency}.error"
  mkdir -p "$missing_dependency_dir"
  for available_dependency in jq openssl base64 sha256sum; do
    if [[ "$available_dependency" != "$missing_dependency" ]]; then
      ln -s "$(command -v "$available_dependency")" \
        "$missing_dependency_dir/$available_dependency"
    fi
  done
  if env \
    PATH="$missing_dependency_dir" \
    RUNTIME_NAMESPACE=pr-42 \
    "$BASH" "$credential_script" \
    >"$TEMP_DIR/missing-${missing_dependency}.output" \
    2>"$missing_dependency_error"; then
    echo "credential step succeeded without $missing_dependency" >&2
    exit 1
  fi
  test "$(<"$missing_dependency_error")" = "$missing_dependency is required"
done

real_base64="$(command -v base64)"
for unsupported_base64_option in wrap decode; do
  unsupported_base64_dir="$credential_state_root/unsupported-base64-${unsupported_base64_option}"
  mkdir -p "$unsupported_base64_dir"
  cat >"$unsupported_base64_dir/base64" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
if [[ "${UNSUPPORTED_BASE64_OPTION:?}" == wrap && "${1:-}" == --wrap=0 ]] ||
  [[ "$UNSUPPORTED_BASE64_OPTION" == decode && "${1:-}" == --decode ]]; then
  exit 2
fi
exec "${REAL_BASE64:?}" "$@"
SH
  chmod +x "$unsupported_base64_dir/base64"
  unsupported_base64_error="$TEMP_DIR/unsupported-base64-${unsupported_base64_option}.error"
  if env \
    PATH="$unsupported_base64_dir:$credential_stub_dir:$PATH" \
    REAL_BASE64="$real_base64" \
    UNSUPPORTED_BASE64_OPTION="$unsupported_base64_option" \
    RUNTIME_NAMESPACE=pr-42 \
    RUNNER_TEMP="$unsupported_base64_dir" \
    "$BASH" "$credential_script" \
    >"$TEMP_DIR/unsupported-base64-${unsupported_base64_option}.output" \
    2>"$unsupported_base64_error"; then
    echo "credential step succeeded without base64 --${unsupported_base64_option} support" >&2
    exit 1
  fi
  if [[ "$unsupported_base64_option" == wrap ]]; then
    test "$(<"$unsupported_base64_error")" = 'base64 --wrap=0 support is required'
  else
    test "$(<"$unsupported_base64_error")" = 'base64 --decode support is required'
  fi
done

create_once_state="$credential_state_root/create-once"
mkdir -p "$create_once_state"
run_credential_step "$create_once_state" \
  "$TEMP_DIR/create-once.output" "$TEMP_DIR/create-once.error"
assert_credential_files_removed "$create_once_state"
python3 - "$create_once_state" <<'PY'
import base64
import hashlib
import json
import sys
from pathlib import Path

state = Path(sys.argv[1])
firemud = json.loads((state / "firemud-secret.json").read_text(encoding="utf-8"))
minio = json.loads((state / "minio-credentials.json").read_text(encoding="utf-8"))
jwt_signing = json.loads((state / "jwt-signing-keys.json").read_text(encoding="utf-8"))
jwt_jwks = json.loads((state / "jwt-jwks.json").read_text(encoding="utf-8"))
decode = lambda value: base64.b64decode(value, validate=True).decode("utf-8")
firemud_data = {key: decode(value) for key, value in firemud["data"].items()}
minio_data = {key: decode(value) for key, value in minio["data"].items()}
jwt_signing_data = {
    key: decode(value) for key, value in jwt_signing["data"].items()
}
jwks = json.loads(jwt_jwks["data"]["jwks.json"])
assert set(firemud_data) == {
    "FIREMUD_POSTGRES_USER",
    "FIREMUD_POSTGRES_PASSWORD",
    "ASSET_STORE_ACCESS_KEY",
    "ASSET_STORE_SECRET_KEY",
}
assert set(minio_data) == {"accessKey", "secretKey"}
assert firemud_data["FIREMUD_POSTGRES_USER"] == "firemud"
assert firemud_data["FIREMUD_POSTGRES_PASSWORD"] != "firemud"
assert firemud_data["ASSET_STORE_ACCESS_KEY"] == minio_data["accessKey"]
assert firemud_data["ASSET_STORE_SECRET_KEY"] == minio_data["secretKey"]
assert minio_data["accessKey"] != "minio"
assert minio_data["secretKey"] != "minio123"
assert set(jwt_signing_data) == {"current.key"}
assert len(jwt_signing_data["current.key"]) == 64
assert set(jwt_signing_data["current.key"]) <= set("0123456789abcdef")
assert jwks == {
    "keys": [],
    "firemudDiagnostic": {
        "purpose": "shared-hmac-secret-path-fingerprint",
        "sha256": hashlib.sha256(
            jwt_signing_data["current.key"].encode("ascii")
        ).hexdigest(),
    },
}
PY
firemud_before="$(sha256sum "$create_once_state/firemud-secret.json")"
minio_before="$(sha256sum "$create_once_state/minio-credentials.json")"
jwt_signing_before="$(sha256sum "$create_once_state/jwt-signing-keys.json")"
jwt_jwks_before="$(sha256sum "$create_once_state/jwt-jwks.json")"
openssl_lines_before="$(wc -l <"$create_once_state/openssl.log")"
run_credential_step "$create_once_state" \
  "$TEMP_DIR/reuse.output" "$TEMP_DIR/reuse.error"
test "$(sha256sum "$create_once_state/firemud-secret.json")" = "$firemud_before"
test "$(sha256sum "$create_once_state/minio-credentials.json")" = "$minio_before"
test "$(sha256sum "$create_once_state/jwt-signing-keys.json")" = "$jwt_signing_before"
test "$(sha256sum "$create_once_state/jwt-jwks.json")" = "$jwt_jwks_before"
test "$(wc -l <"$create_once_state/openssl.log")" -eq "$openssl_lines_before"
test "$(grep -c '^create firemud-secret$' "$create_once_state/kubectl.log")" -eq 1
test "$(grep -c '^create minio-credentials$' "$create_once_state/kubectl.log")" -eq 1
test "$(grep -c '^create jwt-signing-keys$' "$create_once_state/kubectl.log")" -eq 1
test "$(grep -c '^create jwt-jwks$' "$create_once_state/kubectl.log")" -eq 1

create_race_state="$credential_state_root/create-race"
create_race_source="$credential_state_root/create-race-jwt-signing-keys.json"
mkdir -p "$create_race_state"
python3 - "$create_once_state/jwt-signing-keys.json" "$create_race_source" <<'PY'
import base64
import json
import sys
from pathlib import Path

source = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
source["data"]["current.key"] = base64.b64encode(b"e" * 64).decode("ascii")
Path(sys.argv[2]).write_text(json.dumps(source, sort_keys=True), encoding="utf-8")
PY
run_credential_step "$create_race_state" \
  "$TEMP_DIR/create-race.output" "$TEMP_DIR/create-race.error" \
  "" pr-42 jwt-signing-keys "$create_race_source"
assert_credential_files_removed "$create_race_state"
test "$(sha256sum "$create_race_state/jwt-signing-keys.json" | awk '{print $1}')" = \
  "$(sha256sum "$create_race_source" | awk '{print $1}')"
grep -Fxq 'race jwt-signing-keys' "$create_race_state/kubectl.log"
grep -Fq 'AlreadyExists' "$TEMP_DIR/create-race.error"
python3 - "$create_race_state" <<'PY'
import base64
import hashlib
import json
import sys
from pathlib import Path

state = Path(sys.argv[1])
signing = json.loads((state / "jwt-signing-keys.json").read_text(encoding="utf-8"))
jwks_resource = json.loads((state / "jwt-jwks.json").read_text(encoding="utf-8"))
signing_key = base64.b64decode(
    signing["data"]["current.key"], validate=True
).decode("ascii")
jwks = json.loads(jwks_resource["data"]["jwks.json"])
assert jwks["firemudDiagnostic"]["sha256"] == hashlib.sha256(
    signing_key.encode("ascii")
).hexdigest()
PY

cleanup_failure_state="$credential_state_root/cleanup-failure"
mkdir -p "$cleanup_failure_state"
if run_credential_step "$cleanup_failure_state" \
  "$TEMP_DIR/cleanup-failure.output" "$TEMP_DIR/cleanup-failure.error" \
  minio-credentials; then
  echo "credential step unexpectedly succeeded after forced create failure" >&2
  exit 1
fi
assert_credential_files_removed "$cleanup_failure_state"
test -e "$cleanup_failure_state/firemud-secret.json"
test ! -e "$cleanup_failure_state/minio-credentials.json"
test ! -e "$cleanup_failure_state/jwt-signing-keys.json"
test ! -e "$cleanup_failure_state/jwt-jwks.json"
firemud_after_failure="$(sha256sum "$cleanup_failure_state/firemud-secret.json")"
run_credential_step "$cleanup_failure_state" \
  "$TEMP_DIR/cleanup-retry.output" "$TEMP_DIR/cleanup-retry.error"
assert_credential_files_removed "$cleanup_failure_state"
test "$(sha256sum "$cleanup_failure_state/firemud-secret.json")" = "$firemud_after_failure"
test -e "$cleanup_failure_state/minio-credentials.json"
test -e "$cleanup_failure_state/jwt-signing-keys.json"
test -e "$cleanup_failure_state/jwt-jwks.json"

partial_root="$credential_state_root/valid-partials"
firemud_only_state="$partial_root/firemud-only"
mkdir -p "$firemud_only_state"
cp \
  "$create_once_state/firemud-secret.json" \
  "$create_once_state/jwt-signing-keys.json" \
  "$create_once_state/jwt-jwks.json" \
  "$firemud_only_state/"
firemud_only_before="$(sha256sum "$firemud_only_state/firemud-secret.json")"
jwt_signing_before="$(sha256sum "$firemud_only_state/jwt-signing-keys.json")"
jwt_jwks_before="$(sha256sum "$firemud_only_state/jwt-jwks.json")"
run_credential_step "$firemud_only_state" \
  "$TEMP_DIR/firemud-only.output" "$TEMP_DIR/firemud-only.error"
test "$(sha256sum "$firemud_only_state/firemud-secret.json")" = "$firemud_only_before"
test "$(sha256sum "$firemud_only_state/jwt-signing-keys.json")" = "$jwt_signing_before"
test "$(sha256sum "$firemud_only_state/jwt-jwks.json")" = "$jwt_jwks_before"
test ! -e "$firemud_only_state/openssl.log"
test "$(grep -c '^create minio-credentials$' "$firemud_only_state/kubectl.log")" -eq 1
test "$(grep -Ec '^create (firemud-secret|jwt-signing-keys|jwt-jwks)$' "$firemud_only_state/kubectl.log" || true)" -eq 0

minio_only_state="$partial_root/minio-only"
mkdir -p "$minio_only_state"
cp \
  "$create_once_state/minio-credentials.json" \
  "$create_once_state/jwt-signing-keys.json" \
  "$create_once_state/jwt-jwks.json" \
  "$minio_only_state/"
minio_only_before="$(sha256sum "$minio_only_state/minio-credentials.json")"
jwt_signing_before="$(sha256sum "$minio_only_state/jwt-signing-keys.json")"
jwt_jwks_before="$(sha256sum "$minio_only_state/jwt-jwks.json")"
run_credential_step "$minio_only_state" \
  "$TEMP_DIR/minio-only.output" "$TEMP_DIR/minio-only.error"
test "$(sha256sum "$minio_only_state/minio-credentials.json")" = "$minio_only_before"
test "$(sha256sum "$minio_only_state/jwt-signing-keys.json")" = "$jwt_signing_before"
test "$(sha256sum "$minio_only_state/jwt-jwks.json")" = "$jwt_jwks_before"
test "$(cat "$minio_only_state/openssl.log")" = 'rand-hex-32'
test "$(grep -c '^create firemud-secret$' "$minio_only_state/kubectl.log")" -eq 1
test "$(grep -Ec '^create (minio-credentials|jwt-signing-keys|jwt-jwks)$' "$minio_only_state/kubectl.log" || true)" -eq 0
python3 - "$firemud_only_state" "$minio_only_state" <<'PY'
import base64
import json
import sys
from pathlib import Path


def data(state, name):
    document = json.loads((state / f"{name}.json").read_text(encoding="utf-8"))
    return {
        key: base64.b64decode(value, validate=True).decode("utf-8")
        for key, value in document["data"].items()
    }


for state_name in sys.argv[1:]:
    state = Path(state_name)
    firemud = data(state, "firemud-secret")
    minio = data(state, "minio-credentials")
    assert firemud["FIREMUD_POSTGRES_USER"] == "firemud"
    assert firemud["ASSET_STORE_ACCESS_KEY"] == minio["accessKey"]
    assert firemud["ASSET_STORE_SECRET_KEY"] == minio["secretKey"]
PY

jwt_secret_only_state="$partial_root/jwt-secret-only"
mkdir -p "$jwt_secret_only_state"
cp \
  "$create_once_state/firemud-secret.json" \
  "$create_once_state/minio-credentials.json" \
  "$create_once_state/jwt-signing-keys.json" \
  "$jwt_secret_only_state/"
jwt_signing_before="$(sha256sum "$jwt_secret_only_state/jwt-signing-keys.json")"
run_credential_step "$jwt_secret_only_state" \
  "$TEMP_DIR/jwt-secret-only.output" "$TEMP_DIR/jwt-secret-only.error"
test "$(sha256sum "$jwt_secret_only_state/jwt-signing-keys.json")" = "$jwt_signing_before"
test ! -e "$jwt_secret_only_state/openssl.log"
test "$(grep -c '^create jwt-jwks$' "$jwt_secret_only_state/kubectl.log")" -eq 1
test "$(sha256sum "$jwt_secret_only_state/jwt-jwks.json" | awk '{print $1}')" = \
  "$(sha256sum "$create_once_state/jwt-jwks.json" | awk '{print $1}')"
test "$(grep -Ec '^create (firemud-secret|minio-credentials|jwt-signing-keys)$' "$jwt_secret_only_state/kubectl.log" || true)" -eq 0
for partial_state in \
  "$firemud_only_state" "$minio_only_state" "$jwt_secret_only_state"; do
  python3 - "$partial_state/kubectl.log" <<'PY'
import sys
from pathlib import Path

lines = Path(sys.argv[1]).read_text(encoding="utf-8").splitlines()
first_mutation = min(
    index
    for index, line in enumerate(lines)
    if line == "apply" or line.startswith("create ")
)
for resource in (
    "firemud-secret",
    "minio-credentials",
    "jwt-signing-keys",
    "jwt-jwks",
):
    assert lines.index(f"get {resource}") < first_mutation
PY
done

rejection_root="$credential_state_root/rejections"
python3 - "$rejection_root" <<'PY'
import base64
import json
import sys
from pathlib import Path

root = Path(sys.argv[1])


def encoded(value):
    return base64.b64encode(value.encode("utf-8")).decode("ascii")


def write_secret(directory, name, data):
    directory.mkdir(parents=True, exist_ok=True)
    (directory / f"{name}.json").write_text(
        json.dumps(
            {
                "apiVersion": "v1",
                "kind": "Secret",
                "metadata": {"name": name, "namespace": "pr-42"},
                "type": "Opaque",
                "data": data,
            },
            sort_keys=True,
        ),
        encoding="utf-8",
    )


valid_firemud = {
    "FIREMUD_POSTGRES_USER": encoded("firemud"),
    "FIREMUD_POSTGRES_PASSWORD": encoded("strong-postgres-password"),
    "ASSET_STORE_ACCESS_KEY": encoded("strong-minio-access"),
    "ASSET_STORE_SECRET_KEY": encoded("strong-minio-secret"),
}
valid_minio = {
    "accessKey": encoded("strong-minio-access"),
    "secretKey": encoded("strong-minio-secret"),
}

cases = {
    "wrong-postgres-user": (
        {**valid_firemud, "FIREMUD_POSTGRES_USER": encoded("other-user")},
        valid_minio,
    ),
    "missing-key": (
        {key: value for key, value in valid_firemud.items() if key != "ASSET_STORE_SECRET_KEY"},
        valid_minio,
    ),
    "extra-key": (valid_firemud, {**valid_minio, "unexpected": encoded("value")}),
    "empty-key": ({**valid_firemud, "FIREMUD_POSTGRES_PASSWORD": ""}, valid_minio),
    "malformed-key": (valid_firemud, {**valid_minio, "accessKey": "%%%"}),
    "legacy-default": (
        {
            **valid_firemud,
            "FIREMUD_POSTGRES_PASSWORD": encoded("firemud"),
            "ASSET_STORE_ACCESS_KEY": encoded("minio"),
            "ASSET_STORE_SECRET_KEY": encoded("minio123"),
        },
        {"accessKey": encoded("minio"), "secretKey": encoded("minio123")},
    ),
    "mismatched-minio": (
        valid_firemud,
        {"accessKey": encoded("other-access"), "secretKey": encoded("other-secret")},
    ),
}
for case_name, (firemud_data, minio_data) in cases.items():
    directory = root / case_name
    write_secret(directory, "firemud-secret", firemud_data)
    write_secret(directory, "minio-credentials", minio_data)
PY

for scenario in \
  wrong-postgres-user missing-key extra-key empty-key malformed-key \
  legacy-default mismatched-minio; do
  scenario_dir="$rejection_root/$scenario"
  firemud_before="$(sha256sum "$scenario_dir/firemud-secret.json")"
  minio_before="$(sha256sum "$scenario_dir/minio-credentials.json")"
  if run_credential_step "$scenario_dir" \
    "$TEMP_DIR/${scenario}.output" "$TEMP_DIR/${scenario}.error"; then
    echo "credential step accepted ${scenario}" >&2
    exit 1
  fi
  grep -Fq 'Recycle the disposable preview namespace before retrying; credentials were not changed.' \
    "$TEMP_DIR/${scenario}.error"
  test "$(sha256sum "$scenario_dir/firemud-secret.json")" = "$firemud_before"
  test "$(sha256sum "$scenario_dir/minio-credentials.json")" = "$minio_before"
  test ! -e "$scenario_dir/openssl.log"
  if [[ -e "$scenario_dir/kubectl.log" ]]; then
    if grep -Eq '^(apply|create (firemud-secret|minio-credentials|jwt-signing-keys|jwt-jwks))$' "$scenario_dir/kubectl.log"; then
      echo "credential step mutated ${scenario}" >&2
      exit 1
    fi
  fi
done
grep -Fq 'PostgreSQL user is not canonical' \
  "$TEMP_DIR/wrong-postgres-user.error"

jwt_rejection_root="$rejection_root/jwt"
python3 - "$create_once_state" "$jwt_rejection_root" <<'PY'
import json
import shutil
import sys
from pathlib import Path

source = Path(sys.argv[1])
root = Path(sys.argv[2])
for scenario in ("jwks-only", "mismatched-jwks"):
    directory = root / scenario
    directory.mkdir(parents=True, exist_ok=True)
    shutil.copy2(source / "firemud-secret.json", directory)
    shutil.copy2(source / "minio-credentials.json", directory)
    shutil.copy2(source / "jwt-jwks.json", directory)
    if scenario == "mismatched-jwks":
        shutil.copy2(source / "jwt-signing-keys.json", directory)
        path = directory / "jwt-jwks.json"
        document = json.loads(path.read_text(encoding="utf-8"))
        jwks = json.loads(document["data"]["jwks.json"])
        jwks["firemudDiagnostic"]["sha256"] = "0" * 64
        document["data"]["jwks.json"] = json.dumps(jwks, sort_keys=True)
        path.write_text(json.dumps(document, sort_keys=True), encoding="utf-8")
PY

for scenario in jwks-only mismatched-jwks; do
  scenario_dir="$jwt_rejection_root/$scenario"
  before="$(sha256sum "$scenario_dir"/*.json)"
  if run_credential_step "$scenario_dir" \
    "$TEMP_DIR/${scenario}.output" "$TEMP_DIR/${scenario}.error"; then
    echo "credential step accepted ${scenario}" >&2
    exit 1
  fi
  grep -Fq 'Recycle the disposable preview namespace before retrying; credentials were not changed.' \
    "$TEMP_DIR/${scenario}.error"
  test "$(sha256sum "$scenario_dir"/*.json)" = "$before"
  test ! -e "$scenario_dir/openssl.log"
  if grep -Eq '^(apply|create )' "$scenario_dir/kubectl.log"; then
    echo "credential step mutated ${scenario}" >&2
    exit 1
  fi
done
grep -Fq 'signing Secret is absent and cannot be reconstructed' \
  "$TEMP_DIR/jwks-only.error"
grep -Fq 'diagnostic content does not match the signing Secret' \
  "$TEMP_DIR/mismatched-jwks.error"
if grep -Eq \
  '(strong-postgres-password|strong-minio-(access|secret)|11111111111111111111111111111111|aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa|bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb|cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc)' \
  "$TEMP_DIR"/*.output "$TEMP_DIR"/*.error; then
  echo 'credential step exposed secret material in command output' >&2
  exit 1
fi

# Exercise the real downstream Helm producer before checking mutations. This
# proves that the closed metadata allowlist accepts exactly the top-level and
# pod-template labels emitted by the chart.
rendered_values="$TEMP_DIR/preview-values.yaml"
rendered_manifest="$TEMP_DIR/preview-rendered.yaml"
rendered_full_manifest="$TEMP_DIR/preview-rendered-full.yaml"
python3 "$render_preview_values" \
  "$ROOT_DIR/k8s/helm/firemud/values-hosted-shared.example.yaml" \
  "$rendered_values" 42 pr-42 pr-42 pr-42.preview.example.test \
  pr-42-head-42 32000
# This controller contract exercises the private parent boundary. The shared
# example is also used by public Telnet proof, so make this fixture explicit:
# private TCP Proxy is ClusterIP, has no configured NodePort, and receives no
# allocator annotation. Public annotation/NodePort binding is covered by the
# separate public preview contract.
python3 - "$rendered_values" <<'PY'
import sys

import yaml

path = sys.argv[1]
values = yaml.safe_load(open(path, encoding="utf-8"))
for service in values["previewStack"]["services"]:
    if service["name"] != "tcp-proxy-service":
        continue
    service["serviceType"] = "ClusterIP"
    for port in service["ports"]:
        if port.get("port") == 2323:
            port.pop("nodePort", None)
values["preview"]["telnetPort"] = 0
with open(path, "w", encoding="utf-8") as stream:
    yaml.safe_dump(values, stream, sort_keys=False)
PY
helm template pr-42 "$ROOT_DIR/k8s/helm/firemud" \
  -f "$rendered_values" --namespace pr-42 \
  --show-only templates/apps.yaml >"$rendered_manifest"
helm template pr-42 "$ROOT_DIR/k8s/helm/firemud" \
  -f "$rendered_values" --namespace pr-42 >"$rendered_full_manifest"

python3 - "$runtime_rollout_waiter" "$rendered_full_manifest" <<'PY'
import re
import sys
from pathlib import Path

import yaml

waiter = Path(sys.argv[1]).read_text(encoding="utf-8")
inventory_match = re.search(
    r"readonly runtime_deployments=\(\s*(.*?)\s*\)", waiter, re.DOTALL
)
assert inventory_match, "rollout waiter inventory is missing"
inventory = inventory_match.group(1).split()
assert inventory and len(inventory) == len(set(inventory)), inventory
rendered_deployments = {
    document["metadata"]["name"]
    for document in yaml.safe_load_all(Path(sys.argv[2]).read_text(encoding="utf-8"))
    if document
    and document.get("kind") == "Deployment"
    and isinstance(document.get("metadata"), dict)
    and document["metadata"].get("name")
}
assert set(inventory) == rendered_deployments, (
    f"rollout inventory {inventory} does not match rendered Deployments "
    f"{sorted(rendered_deployments)}"
)
PY

python3 - "$artifact_validator" "$rendered_manifest" <<'PY'
import runpy
import sys

import yaml

validator = runpy.run_path(sys.argv[1])
documents = [
    document
    for document in yaml.safe_load_all(open(sys.argv[2], encoding="utf-8"))
    if document is not None
]

for document in documents:
    metadata = validator["_validate_object_metadata"](
        document, "pr-42", certificate_identity_mode="hosted-controller"
    )
    expected_labels = {
        **validator["_expected_top_level_labels"](),
        "app.kubernetes.io/instance": "pr-42",
    }
    if document["kind"] in {"Deployment", "Service"} and (
        document["metadata"]["name"] == "tcp-proxy-service"
    ):
        expected_labels["firemud.dev/certificate-identity-mode"] = "hosted-controller"
    assert metadata["labels"] == expected_labels
    if document["kind"] == "Deployment":
        validator["_validate_workload_selector_metadata"](document)
PY

# Explicit-null pod templates are authored artifact errors, not validator
# tracebacks, in both the sanitizer and trusted manifest-validation paths.
null_template_manifest="$TEMP_DIR/null-template.yaml"
cat >"$null_template_manifest" <<'YAML'
apiVersion: apps/v1
kind: Deployment
metadata:
  name: account-service
  namespace: pr-42
  labels:
    app.kubernetes.io/name: firemud
    app.kubernetes.io/managed-by: Helm
    helm.sh/chart: firemud-0.1.0
    app.kubernetes.io/instance: pr-42
spec:
  template: null
YAML
null_template_output="$TEMP_DIR/null-template-output.yaml"
null_template_error="$TEMP_DIR/null-template-sanitize-error"
if python3 "$artifact_validator" sanitize "$null_template_manifest" \
  "$null_template_output" >"$TEMP_DIR/null-template-sanitize-output" \
  2>"$null_template_error"; then
  echo "preview artifact sanitizer accepted an explicit-null pod template" >&2
  exit 1
fi
grep -Fxq \
  'preview artifact rejected: Deployment/account-service.spec.template is not an object' \
  "$null_template_error"

# A proof-retry receipt must bind the native source run attempt to the complete
# retained tuple, including the Namespace UID fence and unique reservation.
retry_receipt="$TEMP_DIR/preview-retry-receipt.json"
cat >"$retry_receipt" <<'JSON'
{"event":"repository_dispatch","action":"deploy","repository":"example/FireMUD","sourceWorkflow":".github/workflows/preview.yml","sourceRunId":42,"sourceRunAttempt":2,"prNumber":42,"baseSha":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb","headSha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","mergeSha":"cccccccccccccccccccccccccccccccccccccccc","imageTag":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","proofRetryNamespaceUid":"uid-pr-42","proofRetryNonce":"01234567-0123-4123-8123-0123456789ab"}
JSON
python3 "$artifact_validator" retry-receipt "$retry_receipt" example/FireMUD 42 2 42 \
  bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
  cccccccccccccccccccccccccccccccccccccccc aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
  uid-pr-42 01234567-0123-4123-8123-0123456789ab
retry_receipt_error="$TEMP_DIR/preview-retry-receipt-mismatch-error"
if python3 "$artifact_validator" retry-receipt "$retry_receipt" example/FireMUD 42 3 42 \
  bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
  cccccccccccccccccccccccccccccccccccccccc aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
  uid-pr-42 01234567-0123-4123-8123-0123456789ab \
  >"$TEMP_DIR/preview-retry-receipt-mismatch-output" 2>"$retry_receipt_error"; then
  echo "preview retry receipt validator accepted a different source attempt" >&2
  exit 1
fi
grep -Fxq \
  'preview retry receipt rejected: retry receipt metadata sourceRunAttempt does not match the retained reservation' \
  "$retry_receipt_error"
test ! -e "$null_template_output"

null_template_metadata="$TEMP_DIR/null-template-metadata.json"
python3 - "$null_template_manifest" "$null_template_metadata" <<'PY'
import hashlib
import json
import sys
from pathlib import Path

manifest = Path(sys.argv[1])
metadata = {
    "schemaVersion": 1,
    "event": "repository_dispatch",
    "action": "deploy",
    "repository": "example/FireMUD",
    "sourceWorkflow": ".github/workflows/preview.yml",
    "sourceRunId": 42,
    "prNumber": 42,
    "baseSha": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
    "headSha": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
    "mergeSha": "cccccccccccccccccccccccccccccccccccccccc",
    "hostname": "pr-42.preview.example.test",
    "imageTag": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
    "manifestSha256": hashlib.sha256(manifest.read_bytes()).hexdigest(),
}
Path(sys.argv[2]).write_text(json.dumps(metadata), encoding="utf-8")
PY
null_template_error="$TEMP_DIR/null-template-validate-error"
if python3 "$artifact_validator" \
  "$null_template_metadata" "$null_template_manifest" example/FireMUD 42 42 \
  bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
  cccccccccccccccccccccccccccccccccccccccc aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
  pr-42.preview.example.test hosted-controller \
  >"$TEMP_DIR/null-template-validate-output" 2>"$null_template_error"; then
  echo "preview artifact validator accepted an explicit-null pod template" >&2
  exit 1
fi
grep -Fxq \
  'preview artifact rejected: Deployment/account-service.spec.template is not an object' \
  "$null_template_error"

# The trusted composite action must always supply the mode as the final
# validator argument.  A missing argument fails closed at the CLI boundary;
# an unrecognized value fails closed inside the validator.
missing_mode_error="$TEMP_DIR/missing-certificate-identity-mode-error"
if python3 "$artifact_validator" \
  "$null_template_metadata" "$null_template_manifest" example/FireMUD 42 42 \
  bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
  cccccccccccccccccccccccccccccccccccccccc aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
  pr-42.preview.example.test >"$TEMP_DIR/missing-mode-output" \
  2>"$missing_mode_error"; then
  echo "preview artifact validator accepted a missing certificate identity mode" >&2
  exit 1
fi
grep -Fq 'usage: validate-preview-artifact.py' "$missing_mode_error"

# Fixed-image infrastructure pods are accepted only in the exact shape emitted
# by the hosted chart. In particular, a PR render cannot turn those trusted
# images into a Secret-reading or arbitrary-command execution primitive.
python3 - "$artifact_validator" <<'PY'
import copy
import runpy
import sys

validator = runpy.run_path(sys.argv[1])
expected_specs = validator["EXPECTED_INFRASTRUCTURE_DEPLOYMENT_SPECS"]
validate = validator["validate_infrastructure_deployments"]
clean_config_map = validator["_clean_config_map"]


def fixture():
    return [
        {
            "apiVersion": "apps/v1",
            "kind": "Deployment",
            "metadata": {"name": name},
            "spec": copy.deepcopy(spec),
        }
        for name, spec in expected_specs.items()
    ]


validate(fixture())

mutations = {}

sensitive_mount = fixture()
postgres_pod = sensitive_mount[0]["spec"]["template"]["spec"]
postgres_pod["containers"][0]["volumeMounts"].append(
    {
        "name": "stolen-jwt",
        "mountPath": "/stolen-jwt",
        "readOnly": True,
    }
)
postgres_pod["volumes"].append(
    {"name": "stolen-jwt", "secret": {"secretName": "jwt-signing-keys"}}
)
mutations["sensitive Secret mount"] = sensitive_mount

command = fixture()
command[1]["spec"]["template"]["spec"]["containers"][0]["command"] = [
    "/bin/sh",
    "-c",
]
mutations["command override"] = command

environment = fixture()
environment[1]["spec"]["template"]["spec"]["containers"][0]["env"] = [
    {"name": "UNTRUSTED", "value": "true"}
]
mutations["environment override"] = environment

service_account = fixture()
service_account[2]["spec"]["template"]["spec"]["serviceAccountName"] = "firemud-app"
mutations["ServiceAccount override"] = service_account

image = fixture()
image[3]["spec"]["template"]["spec"]["containers"][0]["image"] = "postgres:16"
mutations["image override"] = image

pod_label = fixture()
pod_label[2]["spec"]["template"]["metadata"]["labels"]["app"] = "unselected"
mutations["egress-selector label override"] = pod_label

for description, documents in mutations.items():
    try:
        validate(documents)
    except ValueError as exc:
        if "has an unsafe infrastructure spec" not in str(exc):
            raise AssertionError((description, str(exc))) from exc
    else:
        raise AssertionError(f"validator accepted {description}")

trusted_config = validator["_trusted_hosted_shared_config"]()
cleaned_config = clean_config_map(
    {
        "metadata": {"name": "firemud-config"},
        "data": trusted_config,
    }
)
assert cleaned_config["data"] == {
    key: value
    for key, value in trusted_config.items()
    if key not in validator["HOSTED_REDACTED_CONFIG_KEYS"]
}
for malformed_data in (["not", "a", "mapping"], "not-a-mapping"):
    try:
        clean_config_map(
            {
                "metadata": {"name": "firemud-config"},
                "data": malformed_data,
            }
        )
    except ValueError as exc:
        assert str(exc) == "ConfigMap/firemud-config.data is not an object"
    else:
        raise AssertionError(f"sanitizer accepted ConfigMap data {malformed_data!r}")
PY

# Trusted post-validation preparation makes the runtime namespace explicit on
# every object and keeps the private TCP Proxy Service ClusterIP-only.
python3 - "$artifact_validator" "$TEMP_DIR" <<'PY'
import copy
import runpy
import sys
from pathlib import Path

import yaml

validator = runpy.run_path(sys.argv[1])
inject = validator["inject_telnet_port"]
validate_target = validator["validate_runtime_target"]
tmp = Path(sys.argv[2])
source = tmp / "runtime-target-source.yaml"
prepared = tmp / "runtime-target-prepared.yaml"
documents = [
    {
        "apiVersion": "v1",
        "kind": "Service",
        "metadata": {
            "name": "tcp-proxy-service",
            "labels": {
                **validator["_expected_top_level_labels"](),
                "app.kubernetes.io/instance": "pr-42",
                "firemud.dev/certificate-identity-mode": "hosted-controller",
            },
        },
        "spec": {"ports": [{"port": 2323}]},
    },
    {
        "apiVersion": "v1",
        "kind": "ConfigMap",
        "metadata": {
            "name": "firemud-config",
            "namespace": "pr-42",
            "labels": {
                **validator["_expected_top_level_labels"](),
                "app.kubernetes.io/instance": "pr-42",
            },
        },
        "data": {},
    },
    {
        "apiVersion": "apps/v1",
        "kind": "Deployment",
        "metadata": {
            "name": "account-service",
            "labels": {
                **validator["_expected_top_level_labels"](),
                "app.kubernetes.io/instance": "pr-42",
            },
        },
        "spec": {
            "selector": {"matchLabels": {"app": "account-service"}},
            "template": {"metadata": {"labels": {"app": "account-service"}}},
        },
    },
]
source.write_text(yaml.safe_dump_all(documents), encoding="utf-8")
inject(source, prepared, 0, "pr-42", "hosted-controller", "private")
validate_target(prepared, "pr-42", 0, "hosted-controller", "private")
prepared_documents = list(yaml.safe_load_all(prepared.read_text(encoding="utf-8")))
if any(document["metadata"].get("namespace") != "pr-42" for document in prepared_documents):
    raise SystemExit("trusted runtime preparation left a namespace implicit")
for invalid_mode in ("", "untrusted"):
    try:
        validate_target(prepared, "pr-42", 32000, invalid_mode)
    except ValueError as exc:
        assert str(exc) == "preview certificate identity mode is not canonical"
    else:
        raise SystemExit(
            f"runtime target validator accepted invalid certificate identity mode {invalid_mode!r}"
        )


def expect_rejected(case_name, mutation, expected_message=None):
    mutated = copy.deepcopy(prepared_documents)
    mutation(mutated)
    path = tmp / f"runtime-target-{case_name}.yaml"
    path.write_text(yaml.safe_dump_all(mutated), encoding="utf-8")
    try:
        validate_target(path, "pr-42", 0, "hosted-controller", "private")
    except ValueError as exc:
        if expected_message is not None and expected_message not in str(exc):
            raise AssertionError((case_name, str(exc))) from exc
        return
    raise SystemExit(f"runtime target validator accepted {case_name}")


expect_rejected(
    "missing-namespace",
    lambda current: current[1]["metadata"].pop("namespace"),
)
expect_rejected(
    "wrong-namespace",
    lambda current: current[1]["metadata"].__setitem__("namespace", "pr-43"),
)
expect_rejected(
    "extra-node-port",
    lambda current: current[1].setdefault("spec", {}).__setitem__("nodePort", 32001),
)
expect_rejected(
    "finalizers",
    lambda current: current[0]["metadata"].__setitem__(
        "finalizers", ["untrusted.example/finalizer"]
    ),
    "metadata contains unsupported fields: ['finalizers']",
)
expect_rejected(
    "owner-references",
    lambda current: current[0]["metadata"].__setitem__(
        "ownerReferences",
        [{"apiVersion": "v1", "kind": "Secret", "name": "capture"}],
    ),
    "metadata contains unsupported fields: ['ownerReferences']",
)
expect_rejected(
    "unknown-metadata-field",
    lambda current: current[0]["metadata"].__setitem__("generateName", "escape-"),
    "metadata contains unsupported fields: ['generateName']",
)
expect_rejected(
    "unknown-top-level-label",
    lambda current: current[0]["metadata"]["labels"].__setitem__(
        "untrusted.example/route", "capture"
    ),
    "unsafe Helm metadata labels",
)
expect_rejected(
    "modified-helm-label",
    lambda current: current[0]["metadata"]["labels"].__setitem__(
        "app.kubernetes.io/instance", "pr-43"
    ),
    "label 'app.kubernetes.io/instance' mismatch: expected 'pr-42', actual 'pr-43'",
)
expect_rejected(
    "selector-label",
    lambda current: current[2]["spec"]["template"]["metadata"]["labels"].__setitem__(
        "app", "postgres"
    ),
    "unsafe pod-template metadata",
)
expect_rejected(
    "unknown-pod-label",
    lambda current: current[2]["spec"]["template"]["metadata"]["labels"].__setitem__(
        "untrusted.example/route", "capture"
    ),
    "unsafe pod-template metadata",
)
expect_rejected(
    "workload-selector",
    lambda current: current[2]["spec"]["selector"]["matchLabels"].__setitem__(
        "app", "postgres"
    ),
    "unsafe selector",
)
try:
    validate_target(prepared, "pr-42", 32001, "hosted-controller")
except ValueError:
    pass
else:
    raise SystemExit("runtime target validator accepted the wrong allocated port")
PY

# Execute the exact trusted apply and deployed-head blocks. The changing PR
# fixtures prove that close/head races after server dry-run stop the real apply
# and therefore cannot publish deployed-head evidence.
apply_runtime_step="$TEMP_DIR/apply-runtime-step.sh"
create_runtime_step="$TEMP_DIR/create-runtime-step.sh"
record_preview_head_step="$TEMP_DIR/record-preview-head-step.sh"
record_source_preview_head_step="$TEMP_DIR/record-source-preview-head-step.sh"
prepared_render="$TEMP_DIR/runtime-target-prepared.yaml"
python3 - "$trusted" "$preview" "$apply_runtime_step" "$record_preview_head_step" \
  "$record_source_preview_head_step" "$create_runtime_step" <<'PY'
import sys
from pathlib import Path

import yaml

workflow = yaml.safe_load(Path(sys.argv[1]).read_text(encoding="utf-8"))
preview_workflow = yaml.safe_load(Path(sys.argv[2]).read_text(encoding="utf-8"))
steps = workflow["jobs"]["deploy-runtime"]["steps"]
apply_step = next(
    step for step in steps if step.get("name") == "Apply validated PR runtime artifact"
)
record_step = next(
    step for step in steps if step.get("name") == "Record exact deployed preview tuple"
)
apply_run = apply_step["run"]
for source, target in {
    "${{ needs.validate-target.outputs.base_sha }}": "$EXPECTED_BASE_SHA",
    "${{ needs.validate-target.outputs.merge_sha }}": "$EXPECTED_MERGE_SHA",
    "${{ needs.validate-target.outputs.certificate_identity_mode }}": "hosted-controller",
    "${{ needs.validate-target.outputs.exposure_mode }}": "private",
}.items():
    apply_run = apply_run.replace(source, target)
Path(sys.argv[3]).write_text(apply_run, encoding="utf-8")
Path(sys.argv[4]).write_text(record_step["run"], encoding="utf-8")
Path(sys.argv[5]).write_text(record_step["run"], encoding="utf-8")
create_step = next(
    step for step in steps if step.get("name") == "Create and annotate exact preview runtime namespace"
)
Path(sys.argv[6]).write_text(create_step["run"], encoding="utf-8")
PY

apply_stub_dir="$TEMP_DIR/apply-stubs"
mkdir -p "$apply_stub_dir"
cat >"$apply_stub_dir/gh" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
if [[ "$1" == api && "$2" == repos/example/FireMUD/actions/runs/77 ]]; then
  attempt=1
  if [[ "${TEST_APPLY_SCENARIO:?}" == source-reran ]]; then
    attempt=2
  elif [[ -n "${TEST_SOURCE_ATTEMPT_FILE:-}" ]]; then
    attempt="$(<"$TEST_SOURCE_ATTEMPT_FILE")"
  fi
  printf 'source-attempt-%s\n' "$attempt" >>"${TEST_APPLY_LOG:?}"
  if [[ "$TEST_APPLY_SCENARIO" == base-advanced-during-first-attempt && $(<"${TEST_GH_COUNT:?}") == 3 ]] ||
    [[ "$TEST_APPLY_SCENARIO" == base-advanced-during-trailing-attempt && $(<"${TEST_GH_COUNT:?}") == 4 ]]; then
    : >"${TEST_BASE_ADVANCED_MARKER:?}"
  fi
  jq -nc --argjson attempt "$attempt" \
    '{id:77,run_attempt:$attempt,repository:{full_name:"example/FireMUD"},status:"completed",conclusion:"success"}'
  exit 0
fi
if [[ "$1" == api && "$2" == repos/example/FireMUD/git/ref/heads/* ]]; then
  branch_sha="${TEST_EXPECTED_BASE_SHA:-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb}"
  if [[ "${TEST_APPLY_SCENARIO:?}" == wrong-base ]] ||
    { [[ "$TEST_APPLY_SCENARIO" == base-advanced-during-*-attempt && -f "${TEST_BASE_ADVANCED_MARKER:?}" ]]; } ||
    { [[ "$TEST_APPLY_SCENARIO" == base-advanced-during-final-comparison && -f "${TEST_GH_COUNT:?}" ]] &&
      (( $(<"$TEST_GH_COUNT") >= 2 )); }; then
    branch_sha=dddddddddddddddddddddddddddddddddddddddd
  fi
  jq -nc --arg sha "$branch_sha" '{ref:"refs/heads/develop",object:{sha:$sha}}'
  exit 0
fi
if [[ "$1" == api && "$2" == repos/example/FireMUD/commits/* ]]; then
  merge_ref="${2##*/}"
  merge_head="${TEST_EXPECTED_HEAD:?}"
  if [[ "${TEST_APPLY_SCENARIO:?}" == stale-second && -f "${TEST_GH_COUNT:?}" && "$(<"$TEST_GH_COUNT")" -ge 2 ]]; then
    merge_head=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb
  fi
  jq -nc \
    --arg sha "$merge_ref" \
    --arg base "${TEST_EXPECTED_BASE_SHA:-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb}" \
    --arg head "$merge_head" \
    '{sha:$sha,parents:[{sha:$base},{sha:$head}]}'
  exit 0
fi
[[ $# -eq 2 && "$1" == api && "$2" == "repos/example/FireMUD/pulls/42" ]]
count=0
if [[ -f "${TEST_GH_COUNT:?}" ]]; then
  count="$(<"$TEST_GH_COUNT")"
fi
count=$((count + 1))
printf '%s\n' "$count" >"$TEST_GH_COUNT"
printf 'gh-%s\n' "$count" >>"${TEST_APPLY_LOG:?}"
if [[ "${TEST_APPLY_SCENARIO:?}" == source-reran-before-apply && $count -ge 3 ]] ||
  [[ "$TEST_APPLY_SCENARIO" == source-reran-during-final-eligibility && $count -eq 4 ]]; then
  printf '2\n' >"${TEST_SOURCE_ATTEMPT_FILE:?}"
fi

state=open
base_ref=develop
labels='[]'
head_sha="${TEST_EXPECTED_HEAD:?}"
repository_name=example/FireMUD
base_sha="${TEST_EXPECTED_BASE_SHA:-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb}"
merge_sha="${TEST_EXPECTED_MERGE_SHA:-cccccccccccccccccccccccccccccccccccccccc}"
case "${TEST_APPLY_SCENARIO:?}" in
  success|source-reran|source-reran-before-apply|base-advanced-during-final-comparison|base-advanced-during-first-attempt|base-advanced-during-trailing-attempt)
    ;;
  stacked-eligible|stacked-label-removed|source-reran-during-final-eligibility)
    base_ref=feature/preview
    if [[ "$TEST_APPLY_SCENARIO" != stacked-label-removed ]] || (( count < 4 )); then
      labels='[{"name":"preview:priority"}]'
    fi
    ;;
  closed-first)
    state=closed
    ;;
  closed-second)
    if (( count == 2 )); then
      state=closed
    fi
    ;;
  stale-second)
    if (( count == 2 )); then
      head_sha=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb
    fi
    ;;
  wrong-repository)
    repository_name=attacker/FireMUD
    ;;
  wrong-base)
    base_sha=dddddddddddddddddddddddddddddddddddddddd
    ;;
  wrong-merge)
    merge_sha=eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee
    ;;
  *)
    exit 2
    ;;
esac
jq -nc \
  --arg state "$state" \
  --arg head "$head_sha" \
  --arg repository "$repository_name" \
  --arg base "$base_sha" \
  --arg base_ref "$base_ref" \
  --argjson labels "$labels" \
  --arg merge "$merge_sha" \
  '{state:$state,head:{sha:$head,repo:{full_name:$repository}},base:{ref:$base_ref,sha:$base,repo:{full_name:"example/FireMUD"}},merge_commit_sha:$merge,mergeable:true,mergeable_state:"clean",user:{login:"trusted-user"},labels:$labels}'
SH
cat >"$apply_stub_dir/python3" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
if [[ "${TEST_APPLY_SCENARIO:-}" == source-reran-during-final-eligibility &&
  "${1##*/}" == preview-eligibility.py && $(<"${TEST_GH_COUNT:?}") == 4 ]]; then
  "${TEST_APPLY_PYTHON3:?}" "$@"
  printf '%s\n' final-eligibility-passed >>"${TEST_APPLY_LOG:?}"
else
  exec "${TEST_APPLY_PYTHON3:?}" "$@"
fi
SH
cat >"$apply_stub_dir/kubectl" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
if [[ "$1" == apply && "$2" == --dry-run=server ]]; then
  [[ $# -eq 8 ]]
  [[ "$3" == --server-side ]]
  [[ "$4" == --field-manager=trusted-hosted-preview ]]
  [[ "$5" == -n && "$6" == pr-42 && "$7" == -f ]]
  [[ "$8" == "${ARTIFACT_PATH:?}" ]]
  printf 'dry-run\n' >>"${TEST_APPLY_LOG:?}"
  exit 0
fi
if [[ "$1" == apply && "$2" == --server-side ]]; then
  [[ $# -eq 7 ]]
  [[ "$3" == --field-manager=trusted-hosted-preview ]]
  [[ "$4" == -n && "$5" == pr-42 && "$6" == -f ]]
  [[ "$7" == "${ARTIFACT_PATH:?}" ]]
  if [[ "$TEST_APPLY_SCENARIO" == base-advanced-during-trailing-attempt ]]; then
    [[ -f "${TEST_BASE_ADVANCED_MARKER:?}" ]]
  fi
  printf 'apply\n' >>"${TEST_APPLY_LOG:?}"
  exit 0
fi
if [[ "$1" == annotate ]]; then
  [[ $# -eq 13 ]]
  [[ "$2" == namespace && "$3" == pr-42 ]]
  [[ "$4" == "firemud.dev/last-preview-base-sha=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" ]]
  [[ "$5" == "firemud.dev/last-preview-head-sha=${TEST_EXPECTED_HEAD:?}" ]]
  [[ "$6" == "firemud.dev/last-preview-merge-sha=cccccccccccccccccccccccccccccccccccccccc" ]]
  [[ "$7" == "firemud.dev/last-preview-image-tag=pr-merge-cccccccccccccccccccccccccccccccccccccccc" ]]
  [[ "${8}" == "firemud.dev/proof-preview-base-sha-" ]]
  [[ "${9}" == "firemud.dev/proof-preview-head-sha-" ]]
  [[ "${10}" == "firemud.dev/proof-preview-merge-sha-" ]]
  [[ "${11}" == "firemud.dev/proof-preview-image-tag-" ]]
  [[ "${12}" == "firemud.dev/proof-preview-namespace-uid-" ]]
  [[ "${13}" == --overwrite ]]
  printf 'deployed-tuple\n' >>"${TEST_APPLY_LOG:?}"
  exit 0
fi
printf 'unexpected fake kubectl invocation: %s\n' "$*" >&2
exit 2
SH
chmod +x "$apply_stub_dir/gh" "$apply_stub_dir/kubectl" "$apply_stub_dir/python3"
TEST_APPLY_PYTHON3="$(command -v python3)"
export TEST_APPLY_PYTHON3

run_apply_fixture() {
  local scenario="$1"
  local expected_log="$2"
  local expected_error="${3:-}"
  local apply_log="$TEMP_DIR/apply-${scenario}.log"
  local gh_count="$TEMP_DIR/apply-${scenario}.gh-count"
  local source_attempt_file="$TEMP_DIR/apply-${scenario}.source-attempt"
  local apply_error="$TEMP_DIR/apply-${scenario}.error"
  local head_sha=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
  local status

  : >"$apply_log"
  printf '1\n' >"$source_attempt_file"
  set +e
  (
    cd "$ROOT_DIR"
    env \
      PATH="$apply_stub_dir:$PATH" \
      GH_TOKEN=fake \
      GITHUB_REPOSITORY=example/FireMUD \
      PR_NUMBER=42 \
      EXPECTED_HEAD_SHA="$head_sha" \
      EXPECTED_BASE_SHA=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb \
      EXPECTED_MERGE_SHA=cccccccccccccccccccccccccccccccccccccccc \
      RUNTIME_NAMESPACE=pr-42 \
      ARTIFACT_PATH="$prepared_render" \
      TELNET_PORT=32000 \
      EXPOSURE_MODE=private \
      ALLOCATED_TELNET_PORT=32000 \
      SOURCE_RUN_ID=77 \
      SOURCE_RUN_ATTEMPT=1 \
      TEST_APPLY_SCENARIO="$scenario" \
      TEST_EXPECTED_HEAD="$head_sha" \
      TEST_GH_COUNT="$gh_count" \
      TEST_APPLY_LOG="$apply_log" \
      TEST_SOURCE_ATTEMPT_FILE="$source_attempt_file" \
      TEST_BASE_ADVANCED_MARKER="$TEMP_DIR/apply-${scenario}.base-advanced" \
      bash "$apply_runtime_step"
  ) >"$TEMP_DIR/apply-${scenario}.output" 2>"$apply_error"
  status=$?
  set -e

  if [[ -z "$expected_error" ]]; then
    [[ "$status" -eq 0 ]]
    (
      cd "$ROOT_DIR"
      env \
        PATH="$apply_stub_dir:$PATH" \
        RUNTIME_NAMESPACE=pr-42 \
        PR_NUMBER=42 \
        BASE_SHA=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb \
        HEAD_SHA="$head_sha" \
        MERGE_SHA=cccccccccccccccccccccccccccccccccccccccc \
        IMAGE_TAG=pr-merge-cccccccccccccccccccccccccccccccccccccccc \
        TEST_EXPECTED_HEAD="$head_sha" \
        TEST_APPLY_LOG="$apply_log" \
        bash "$record_preview_head_step"
    )
  else
    [[ "$status" -ne 0 ]]
    grep -Fq "$expected_error" "$apply_error"
  fi

  [[ "$(paste -sd ' ' "$apply_log")" == "$expected_log" ]]
  if [[ "$scenario" == base-advanced-during-*-attempt ]]; then
    [[ -f "$TEMP_DIR/apply-${scenario}.base-advanced" ]]
  fi
}

run_apply_fixture closed-first \
  "gh-1" \
  "Preview source binding changed"
run_apply_fixture closed-second \
  "gh-1 gh-2" \
  "pull request is not open"
run_apply_fixture stale-second \
  "gh-1 gh-2" \
  "head is stale"
run_apply_fixture wrong-repository \
  "gh-1" \
  "Preview source binding changed"
run_apply_fixture wrong-base \
  "gh-1" \
  "Preview source binding changed"
run_apply_fixture wrong-merge \
  "gh-1" \
  "Preview source binding changed"
run_apply_fixture source-reran \
  "gh-1 gh-2 dry-run gh-3 source-attempt-2" \
  "Preview source attempt changed"
run_apply_fixture base-advanced-during-final-comparison \
  "gh-1 gh-2 dry-run gh-3" \
  "Preview source binding changed"
run_apply_fixture source-reran-before-apply \
  "gh-1 gh-2 dry-run gh-3 source-attempt-2" \
  "Preview source attempt changed"
run_apply_fixture source-reran-during-final-eligibility \
  "gh-1 gh-2 dry-run gh-3 source-attempt-1 gh-4 final-eligibility-passed source-attempt-2" \
  "Preview source attempt changed"
run_apply_fixture base-advanced-during-first-attempt \
  "gh-1 gh-2 dry-run gh-3 source-attempt-1 gh-4" \
  "Preview source binding changed"
# The attempt check follows the final PR observation. A change during that
# check lies after the accepted comparison cutoff even when the attempt holds.
run_apply_fixture base-advanced-during-trailing-attempt \
  "gh-1 gh-2 dry-run gh-3 source-attempt-1 gh-4 source-attempt-1 apply deployed-tuple"
run_apply_fixture success \
  "gh-1 gh-2 dry-run gh-3 source-attempt-1 gh-4 source-attempt-1 apply deployed-tuple"
run_apply_fixture stacked-eligible \
  "gh-1 gh-2 dry-run gh-3 source-attempt-1 gh-4 source-attempt-1 apply deployed-tuple"
run_apply_fixture stacked-label-removed \
  "gh-1 gh-2 dry-run gh-3 source-attempt-1 gh-4" \
  "target is not preview-eligible (reason=unsupported-base-branch)"

# The old source attempt was current before DELETE. The mocked wait completion
# advances GitHub's native attempt while the PR tuple stays identical.
(
  cd "$ROOT_DIR"
  export PATH="$apply_stub_dir:$PATH" GITHUB_REPOSITORY=example/FireMUD GH_TOKEN=fake
  export TEST_APPLY_SCENARIO=success SOURCE_RUN_ID=77 SOURCE_RUN_ATTEMPT=1
  export RUNTIME_NAMESPACE=pr-42 PR_NUMBER=42 EXPOSURE_MODE=private ALLOCATED_TELNET_PORT=32000
  export BASE_SHA=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb
  export HEAD_SHA=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
  export MERGE_SHA=cccccccccccccccccccccccccccccccccccccccc
  export IMAGE_TAG="pr-merge-$MERGE_SHA" ALLOCATION_TIMESTAMP=2026-01-01T00:00:00Z
  export TEST_EXPECTED_HEAD="$HEAD_SHA" TEST_GH_COUNT="$TEMP_DIR/recreate-runtime.gh-count"
  export TEST_APPLY_LOG="$TEMP_DIR/recreate-runtime.log"
  export TEST_SOURCE_ATTEMPT_FILE="$TEMP_DIR/recreate-runtime.source-attempt"
  printf '1\n' >"$TEST_SOURCE_ATTEMPT_FILE"
  bash ./dev-tools/hosted/preview/revalidate-preview-source-binding.sh \
    --run-attempt "$SOURCE_RUN_ID" "$SOURCE_RUN_ATTEMPT"
  printf 'delete-wait-completed\n' >>"$TEST_APPLY_LOG"
  printf '2\n' >"$TEST_SOURCE_ATTEMPT_FILE"
  if bash "$create_runtime_step" >"$TEMP_DIR/recreate-runtime.out" 2>"$TEMP_DIR/recreate-runtime.err"; then
    echo "Namespace creation accepted a source attempt superseded during deletion" >&2
    exit 1
  fi
  grep -Fq 'verified current completed success before recreating the preview namespace' \
    "$TEMP_DIR/recreate-runtime.err"
  test "$(paste -sd ' ' "$TEST_APPLY_LOG")" = 'source-attempt-1 delete-wait-completed gh-1 source-attempt-2'
  if grep -Fq 'unexpected fake kubectl invocation' "$TEMP_DIR/recreate-runtime.err"; then
    exit 1
  fi
)

stage_error="$TEMP_DIR/source-binding-stage.error"
set +e
env \
  PATH="$apply_stub_dir:$PATH" \
  GH_TOKEN=fake \
  GITHUB_REPOSITORY=example/FireMUD \
  TEST_APPLY_SCENARIO=wrong-repository \
  TEST_EXPECTED_HEAD=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
  TEST_EXPECTED_BASE_SHA=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb \
  TEST_EXPECTED_MERGE_SHA=cccccccccccccccccccccccccccccccccccccccc \
  TEST_GH_COUNT="$TEMP_DIR/source-binding-stage.gh-count" \
  TEST_APPLY_LOG="$TEMP_DIR/source-binding-stage.log" \
  bash "$ROOT_DIR/dev-tools/hosted/preview/revalidate-preview-source-binding.sh" \
    42 \
    aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
    bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb \
    cccccccccccccccccccccccccccccccccccccccc \
    "before stage test" \
  2>"$stage_error"
stage_status=$?
set -e
[[ "$stage_status" -ne 0 ]]
grep -Fq \
  "validated artifact before stage test." \
  "$stage_error"

(
  cd "$TEMP_DIR"
  env \
    PATH="$apply_stub_dir:$PATH" \
    GITHUB_REPOSITORY=example/FireMUD \
    TEST_APPLY_SCENARIO=success \
    TEST_EXPECTED_HEAD=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
    TEST_GH_COUNT="$TEMP_DIR/source-binding-outside-repo.gh-count" \
    TEST_APPLY_LOG="$TEMP_DIR/source-binding-outside-repo.log" \
    bash "$ROOT_DIR/dev-tools/hosted/preview/revalidate-preview-source-binding.sh" \
      42 aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
      bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb cccccccccccccccccccccccccccccccccccccccc \
      "from a different working directory" 77 1
)
test "$(paste -sd ' ' "$TEMP_DIR/source-binding-outside-repo.log")" = 'gh-1 source-attempt-1 gh-2 source-attempt-1'

mixed_case_head=AaAaAaAaAaAaAaAaAaAaAaAaAaAaAaAaAaAaAaAa
source_preview_log="$TEMP_DIR/source-preview-head.log"
: >"$source_preview_log"
if env \
  PATH="$apply_stub_dir:$PATH" \
  RUNTIME_NAMESPACE=pr-42 \
  PR_NUMBER=42 \
  BASE_SHA=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb \
  HEAD_SHA="$mixed_case_head" \
  MERGE_SHA=cccccccccccccccccccccccccccccccccccccccc \
  IMAGE_TAG=pr-merge-cccccccccccccccccccccccccccccccccccccccc \
  TEST_EXPECTED_HEAD=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
  TEST_APPLY_LOG="$source_preview_log" \
  bash "$record_source_preview_head_step" \
  >"$TEMP_DIR/source-preview-head.output" 2>"$TEMP_DIR/source-preview-head.error"; then
  echo "recorded a noncanonical mixed-case source preview head" >&2
  exit 1
fi
grep -Fq 'Invalid preview head SHA' "$TEMP_DIR/source-preview-head.error"
test ! -s "$source_preview_log"

# The retired waiter treats kubectl's structured NotFound result as successful
# terminal absence, retries bounded transport failures, and keeps permission
# failures immediately fatal.
retirement_stub_dir="$TEMP_DIR/retirement-waiter-stubs"
mkdir -p "$retirement_stub_dir"
real_sleep_path="$(command -v sleep)"
cat >"$retirement_stub_dir/kubectl" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
printf '%s\n' "$*" >>"${WAITER_KUBECTL_LOG:?}"
[[ "$*" == "-n firemud-system get hostedenvironmentidentity pr-42 --ignore-not-found -o json" ]]
count=0
if [[ -f "${WAITER_COUNT_FILE:?}" ]]; then
  count="$(<"$WAITER_COUNT_FILE")"
fi
count=$((count + 1))
printf '%s\n' "$count" >"$WAITER_COUNT_FILE"
case "${WAITER_SCENARIO:?}" in
  not-found)
    exit 0
    ;;
  forbidden)
    printf 'Error from server (Forbidden): hostedenvironmentidentities is forbidden\n' >&2
    exit 42
    ;;
  transport-recovery)
    if (( count > 2 )); then
      exit 0
    fi
    printf 'Unable to connect to the server: dial tcp 10.0.0.1:443: i/o timeout\n' >&2
    exit 43
    ;;
  transport-exhaustion)
    printf 'Unable to connect to the server: dial tcp 10.0.0.1:443: i/o timeout\n' >&2
    exit 43
    ;;
  *)
    printf 'unexpected waiter scenario: %s\n' "$WAITER_SCENARIO" >&2
    exit 2
    ;;
esac
SH
cat >"$retirement_stub_dir/sleep" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
printf '%s\n' "$*" >>"${WAITER_SLEEP_LOG:?}"
exec "${REAL_SLEEP_PATH:?}" 0.2
SH
chmod +x "$retirement_stub_dir/kubectl" "$retirement_stub_dir/sleep"

run_retirement_waiter_fixture() {
  local scenario="$1"
  local expected_status="$2"
  local kubectl_log="$TEMP_DIR/retirement-${scenario}.kubectl.log"
  local sleep_log="$TEMP_DIR/retirement-${scenario}.sleep.log"
  local output="$TEMP_DIR/retirement-${scenario}.output"
  local error="$TEMP_DIR/retirement-${scenario}.error"
  local count_file="$TEMP_DIR/retirement-${scenario}.count"
  local expected_kubectl_calls="${3:-1}"
  local expected_sleep_calls="${4:-0}"
  local status

  : >"$kubectl_log"
  : >"$sleep_log"
  : >"$count_file"
  set +e
  env \
    PATH="$retirement_stub_dir:$PATH" \
    REAL_SLEEP_PATH="$real_sleep_path" \
    WAITER_SCENARIO="$scenario" \
    WAITER_KUBECTL_LOG="$kubectl_log" \
    WAITER_SLEEP_LOG="$sleep_log" \
    WAITER_COUNT_FILE="$count_file" \
    bash "$waiter" --retired pr-42 60 \
    >"$output" 2>"$error"
  status=$?
  set -e

  [[ "$status" -eq "$expected_status" ]]
  [[ "$(head -n 1 "$kubectl_log")" == "-n firemud-system get hostedenvironmentidentity pr-42 --ignore-not-found -o json" ]]
  [[ "$(wc -l <"$kubectl_log")" -eq "$expected_kubectl_calls" ]]
  [[ "$(wc -l <"$sleep_log")" -eq "$expected_sleep_calls" ]]
  if [[ "$expected_status" -eq 0 ]]; then
    grep -Fq 'phase=Retired' "$output"
  else
    grep -Fq 'kubectl get failed' "$error"
    if [[ "$scenario" == forbidden ]]; then
      grep -Fq 'Error from server (Forbidden)' "$error"
    else
      grep -Fq 'Unable to connect to the server' "$error"
    fi
  fi
}

run_retirement_waiter_fixture not-found 0
run_retirement_waiter_fixture forbidden 42
run_retirement_waiter_fixture transport-recovery 0 3 2
run_retirement_waiter_fixture transport-exhaustion 43 3 2

# Projection namespace mismatches fail before any Secret read, including the
# dev-demo-to-dev and PR-identity-to-identical-PR namespace boundaries.
projection_mismatch_stub_dir="$TEMP_DIR/projection-mismatch-waiter-stubs"
mkdir -p "$projection_mismatch_stub_dir"
cat >"$projection_mismatch_stub_dir/kubectl" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
printf '%s\n' "$*" >>"${PROJECTION_KUBECTL_LOG:?}"
exit 99
SH
chmod +x "$projection_mismatch_stub_dir/kubectl"

run_projection_namespace_mismatch_fixture() {
  local identity_name="$1"
  local runtime_namespace="$2"
  local expected_message="$3"
  local suffix="$4"
  local kubectl_log="$TEMP_DIR/projection-mismatch-${suffix}.kubectl.log"
  local error="$TEMP_DIR/projection-mismatch-${suffix}.error"
  local status

  : >"$kubectl_log"
  set +e
  env \
    PATH="$projection_mismatch_stub_dir:$PATH" \
    PROJECTION_KUBECTL_LOG="$kubectl_log" \
    bash "$waiter" --projections "$identity_name" "$runtime_namespace" 1 \
    >"$TEMP_DIR/projection-mismatch-${suffix}.output" 2>"$error"
  status=$?
  set -e

  [[ "$status" -eq 2 ]]
  grep -Fq -- "$expected_message" "$error"
  [[ ! -s "$kubectl_log" ]]
}

run_projection_namespace_mismatch_fixture \
  dev-demo pr-42 \
  'dev-demo identity requires the dev runtime namespace' \
  dev-demo-pr
run_projection_namespace_mismatch_fixture \
  pr-42 dev \
  'PR identity pr-42 requires matching runtime namespace pr-42' \
  pr-42-dev

# The default readiness waiter rejects the same mismatches before reading the
# runtime namespace or HostedEnvironmentIdentity.
run_active_namespace_mismatch_fixture() {
  local identity_name="$1"
  local runtime_namespace="$2"
  local expected_message="$3"
  local suffix="$4"
  local kubectl_log="$TEMP_DIR/active-mismatch-${suffix}.kubectl.log"
  local error="$TEMP_DIR/active-mismatch-${suffix}.error"
  local status
  local expected_head=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa

  : >"$kubectl_log"
  set +e
  env \
    PATH="$projection_mismatch_stub_dir:$PATH" \
    PROJECTION_KUBECTL_LOG="$kubectl_log" \
    bash "$waiter" "$identity_name" "$expected_head" "$runtime_namespace" 1 \
    >"$TEMP_DIR/active-mismatch-${suffix}.output" 2>"$error"
  status=$?
  set -e

  [[ "$status" -eq 2 ]]
  grep -Fq -- "$expected_message" "$error"
  [[ ! -s "$kubectl_log" ]]
}

run_active_namespace_mismatch_fixture \
  dev-demo pr-42 \
  'dev-demo identity requires the dev runtime namespace' \
  dev-demo-pr
run_active_namespace_mismatch_fixture \
  pr-42 dev \
  'PR identity pr-42 requires matching runtime namespace pr-42' \
  pr-42-dev

# Active waiter reads treat a successful empty --ignore-not-found response as
# absence, retry bounded transport failures independently for namespace and
# identity reads, and keep authorization failures immediately fatal. Nonempty
# incomplete projection state remains retryable.
waiter_stub_dir="$TEMP_DIR/active-waiter-stubs"
mkdir -p "$waiter_stub_dir"
cat >"$waiter_stub_dir/kubectl" <<'SH'
#!/usr/bin/env bash
set -euo pipefail

scenario="${WAITER_SCENARIO:?}"
printf '%s\n' "$*" >>"${WAITER_KUBECTL_LOG:?}"

next_count() {
  local name="$1"
  local path="${WAITER_COUNT_ROOT:?}/${name}"
  local count=0
  if [[ -f "$path" ]]; then
    count="$(<"$path")"
  fi
  count=$((count + 1))
  printf '%s\n' "$count" >"$path"
  printf '%s' "$count"
}

namespace_json() {
  jq -nc --arg expected_head "${WAITER_EXPECTED_HEAD:?}" '{
    metadata: {
      uid: "uid-pr-42",
      labels: {"firemud.dev/preview-exposure-mode": "public"},
      annotations: {
        "firemud.dev/requested-preview-head-sha": $expected_head,
        "firemud.dev/last-preview-head-sha": $expected_head,
        "firemud.dev/last-preview-telnet-port": "32000"
      }
    }
  }'
}

identity_json() {
  profile_telnet_port=32000
  if [[ "${WAITER_SCENARIO:?}" == telnet-port-mismatch ]]; then
    profile_telnet_count="$(next_count profile-telnet-port)"
    if (( profile_telnet_count == 1 )); then
      profile_telnet_port=32001
    fi
  fi
  jq -nc \
    --arg expected_head "${WAITER_EXPECTED_HEAD:?}" \
    --argjson profile_telnet_port "$profile_telnet_port" '{
    metadata: {generation: 1},
    status: {
      observedGeneration: 1,
      phase: "Ready",
      conditions: [{type: "Ready", status: "True", observedGeneration: 1}],
      profile: {
        runtimeNamespaceUid: "uid-pr-42",
        requestedHeadSha: $expected_head,
        deployedHeadSha: $expected_head,
        exposureMode: "public",
        telnetPort: $profile_telnet_port
      },
      ingress: {revision: "ingress-1"},
      telnet: {revision: "telnet-1"},
      grpc: {revision: "grpc-1"},
      gatewayInternalWs: {revision: "gateway-1"},
      tcpProxyBridge: {revision: "bridge-1"}
    }
  }'
}

if [[ "$1" == -n && "$2" == pr-42 && "$3" == get && "$4" == secret ]]; then
  [[ $# -eq 8 && "$6" == --ignore-not-found && "$7" == -o && "$8" == json ]]
  secret_name="$5"
  case "$scenario" in
    projection-command-failure)
      printf 'Error from server (Forbidden): secrets are forbidden\n' >&2
      exit 42
      ;;
    projection-command-not-found)
      printf 'Error from server (NotFound): secrets "pr-42-tls" not found\n' >&2
      exit 46
      ;;
    projection-command-unauthorized)
      printf 'Error from server (Unauthorized): the server has asked for credentials\n' >&2
      exit 47
      ;;
    projection-command-usage-error)
      printf 'error: unknown flag: --invalid\n' >&2
      exit 2
      ;;
  esac
  if [[ "$scenario" == projection-transport-recovery && "$secret_name" == pr-42-tls ]]; then
    projection_transport_count="$(next_count projection-transport)"
    if (( projection_transport_count <= 2 )); then
      printf 'Unable to connect to the server: dial tcp 10.0.0.1:443: i/o timeout\n' >&2
      exit 45
    fi
  fi
  if [[ "$scenario" == projection-transport-exhaustion ]]; then
    printf 'Unable to connect to the server: dial tcp 10.0.0.1:443: i/o timeout\n' >&2
    exit 45
  fi
  if [[ "$scenario" == projection-etcd-timeout-recovery ||
    "$scenario" == projection-etcd-leader-recovery ||
    "$scenario" == projection-overload-recovery ||
    "$scenario" == projection-unavailable-recovery ||
    "$scenario" == projection-currently-unavailable-recovery ||
    "$scenario" == projection-apiserver-shutdown-recovery ]]; then
    projection_server_failure_count="$(next_count projection-server-failure)"
    if (( projection_server_failure_count <= 2 )); then
      case "$scenario" in
        projection-etcd-timeout-recovery) printf 'etcdserver: request timed out\n' >&2 ;;
        projection-etcd-leader-recovery) printf 'etcdserver: leader changed\n' >&2 ;;
        projection-overload-recovery) printf 'Error from server (TooManyRequests): too many requests\n' >&2 ;;
        projection-unavailable-recovery) printf 'Error from server: temporarily unable to handle the request\n' >&2 ;;
        projection-currently-unavailable-recovery) printf 'Error from server: the server is currently unable to handle the request\n' >&2 ;;
        projection-apiserver-shutdown-recovery) printf 'apiserver is shutting down\n' >&2 ;;
      esac
      exit 45
    fi
  fi
  if [[ "$scenario" == projection-absence && "$secret_name" == pr-42-tls ]]; then
    projection_count="$(next_count projection)"
    if (( projection_count == 1 )); then
      exit 0
    fi
    if (( projection_count == 2 )); then
      printf '{}'
      exit 0
    fi
  fi
  case "$secret_name" in
    pr-42-tls)
      printf '%s' '{"metadata":{"name":"pr-42-tls","labels":{"firemud.dev/managed-by":"hosted-identity-controller","firemud.dev/identity-name":"pr-42","firemud.dev/role":"ingress","firemud.dev/retention":"retained"}},"data":{"tls.crt":"cert","tls.key":"key"}}'
      ;;
    pr-42-telnet-tls)
      printf '%s' '{"metadata":{"name":"pr-42-telnet-tls","labels":{"firemud.dev/managed-by":"hosted-identity-controller","firemud.dev/identity-name":"pr-42","firemud.dev/role":"telnet","firemud.dev/retention":"retained"}},"data":{"tls.crt":"cert","tls.key":"key"}}'
      ;;
    pr-42-gateway-internal-ws)
      printf '%s' '{"metadata":{"name":"pr-42-gateway-internal-ws","labels":{"firemud.dev/managed-by":"hosted-identity-controller","firemud.dev/identity-name":"pr-42","firemud.dev/role":"gateway-internal-ws","firemud.dev/retention":"retained"}},"data":{"tls.crt":"cert","tls.key":"key","ca.crt":"ca"}}'
      ;;
    pr-42-tcp-proxy-bridge)
      printf '%s' '{"metadata":{"name":"pr-42-tcp-proxy-bridge","labels":{"firemud.dev/managed-by":"hosted-identity-controller","firemud.dev/identity-name":"pr-42","firemud.dev/role":"tcp-proxy-bridge","firemud.dev/retention":"retained"}},"data":{"tls.crt":"cert","tls.key":"key","ca.crt":"ca"}}'
      ;;
    firemud-grpc-tls)
      printf '%s' '{"metadata":{"name":"firemud-grpc-tls","labels":{"firemud.dev/managed-by":"hosted-identity-controller","firemud.dev/identity-name":"pr-42","firemud.dev/role":"grpc","firemud.dev/retention":"retained"}},"data":{"tls.crt":"cert","tls.key":"key","ca.crt":"ca","client.crt":"client-cert","client.key":"client-key"}}'
      ;;
    firemud-grpc-game-design-service)
      printf '%s' '{"metadata":{"name":"firemud-grpc-game-design-service","labels":{"firemud.dev/managed-by":"hosted-identity-controller","firemud.dev/identity-name":"pr-42","firemud.dev/role":"grpc-publication-game-design-service","firemud.dev/retention":"retained"}},"data":{"tls.crt":"cert","tls.key":"key","ca.crt":"ca"}}'
      ;;
    firemud-grpc-world-management-service)
      printf '%s' '{"metadata":{"name":"firemud-grpc-world-management-service","labels":{"firemud.dev/managed-by":"hosted-identity-controller","firemud.dev/identity-name":"pr-42","firemud.dev/role":"grpc-publication-world-management-service","firemud.dev/retention":"retained"}},"data":{"tls.crt":"cert","tls.key":"key","ca.crt":"ca"}}'
      ;;
    firemud-grpc-entity-management-service)
      printf '%s' '{"metadata":{"name":"firemud-grpc-entity-management-service","labels":{"firemud.dev/managed-by":"hosted-identity-controller","firemud.dev/identity-name":"pr-42","firemud.dev/role":"grpc-publication-entity-management-service","firemud.dev/retention":"retained"}},"data":{"tls.crt":"cert","tls.key":"key","ca.crt":"ca"}}'
      ;;
    firemud-grpc-game-logic-service)
      printf '%s' '{"metadata":{"name":"firemud-grpc-game-logic-service","labels":{"firemud.dev/managed-by":"hosted-identity-controller","firemud.dev/identity-name":"pr-42","firemud.dev/role":"grpc-publication-game-logic-service","firemud.dev/retention":"retained"}},"data":{"tls.crt":"cert","tls.key":"key","ca.crt":"ca"}}'
      ;;
    firemud-grpc-automation-scripting-service)
      printf '%s' '{"metadata":{"name":"firemud-grpc-automation-scripting-service","labels":{"firemud.dev/managed-by":"hosted-identity-controller","firemud.dev/identity-name":"pr-42","firemud.dev/role":"grpc-publication-automation-scripting-service","firemud.dev/retention":"retained"}},"data":{"tls.crt":"cert","tls.key":"key","ca.crt":"ca"}}'
      ;;
    firemud-grpc-account-service)
      printf '%s' '{"metadata":{"name":"firemud-grpc-account-service","labels":{"firemud.dev/managed-by":"hosted-identity-controller","firemud.dev/identity-name":"pr-42","firemud.dev/role":"grpc-account-service","firemud.dev/retention":"retained"}},"data":{"tls.crt":"cert","tls.key":"key","ca.crt":"ca"}}'
      ;;
    firemud-grpc-game-session-service)
      printf '%s' '{"metadata":{"name":"firemud-grpc-game-session-service","labels":{"firemud.dev/managed-by":"hosted-identity-controller","firemud.dev/identity-name":"pr-42","firemud.dev/role":"grpc-game-session-service","firemud.dev/retention":"retained"}},"data":{"tls.crt":"cert","tls.key":"key","ca.crt":"ca"}}'
      ;;
    firemud-grpc-social-groups-service)
      printf '%s' '{"metadata":{"name":"firemud-grpc-social-groups-service","labels":{"firemud.dev/managed-by":"hosted-identity-controller","firemud.dev/identity-name":"pr-42","firemud.dev/role":"grpc-social-groups-service","firemud.dev/retention":"retained"}},"data":{"tls.crt":"cert","tls.key":"key","ca.crt":"ca"}}'
      ;;
    firemud-grpc-spring-cloud-gateway)
      printf '%s' '{"metadata":{"name":"firemud-grpc-spring-cloud-gateway","labels":{"firemud.dev/managed-by":"hosted-identity-controller","firemud.dev/identity-name":"pr-42","firemud.dev/role":"grpc-spring-cloud-gateway","firemud.dev/retention":"retained"}},"data":{"tls.crt":"cert","tls.key":"key","ca.crt":"ca"}}'
      ;;
    *)
      printf 'unexpected projection Secret: %s\n' "$secret_name" >&2
      exit 2
      ;;
  esac
  exit 0
fi

if [[ "$1" == get && "$2" == namespace ]]; then
  [[ $# -eq 6 && "$3" == pr-42 && "$4" == --ignore-not-found && "$5" == -o && "$6" == json ]]
  if [[ "$scenario" == namespace-command-failure ]]; then
    printf 'Error from server (Forbidden): namespaces are forbidden\n' >&2
    exit 43
  fi
  if [[ "$scenario" == namespace-transport-recovery ]]; then
    namespace_transport_count="$(next_count namespace-transport)"
    if (( namespace_transport_count <= 2 )); then
      printf 'Unable to connect to the server: dial tcp 10.0.0.1:443: i/o timeout\n' >&2
      exit 45
    fi
  fi
  if [[ "$scenario" == namespace-transport-exhaustion ]]; then
    printf 'Unable to connect to the server: dial tcp 10.0.0.1:443: i/o timeout\n' >&2
    exit 45
  fi
  if [[ "$scenario" == namespace-absence ]]; then
    namespace_count="$(next_count namespace)"
    if (( namespace_count == 1 )); then
      exit 0
    fi
  fi
  namespace_json
  exit 0
fi

if [[ "$1" == -n && "$2" == firemud-system && "$3" == get && "$4" == hostedenvironmentidentity ]]; then
  [[ $# -eq 8 && "$5" == pr-42 && "$6" == --ignore-not-found && "$7" == -o && "$8" == json ]]
  if [[ "$scenario" == identity-command-failure ]]; then
    printf 'Error from server (Forbidden): hostedenvironmentidentities are forbidden\n' >&2
    exit 44
  fi
  if [[ "$scenario" == identity-transport-recovery ]]; then
    identity_transport_count="$(next_count identity-transport)"
    if (( identity_transport_count <= 2 )); then
      printf 'Unable to connect to the server: dial tcp 10.0.0.1:443: i/o timeout\n' >&2
      exit 46
    fi
  fi
  if [[ "$scenario" == identity-transport-exhaustion ]]; then
    printf 'Unable to connect to the server: dial tcp 10.0.0.1:443: i/o timeout\n' >&2
    exit 46
  fi
  if [[ "$scenario" == identity-absence ]]; then
    identity_count="$(next_count identity)"
    if (( identity_count == 1 )); then
      exit 0
    fi
  fi
  identity_json
  exit 0
fi

printf 'unexpected waiter kubectl invocation: %s\n' "$*" >&2
exit 2
SH
cat >"$waiter_stub_dir/sleep" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
printf '%s\n' "$*" >>"${WAITER_SLEEP_LOG:?}"
SH
chmod +x "$waiter_stub_dir/kubectl" "$waiter_stub_dir/sleep"

run_projection_waiter_fixture() {
  local scenario="$1"
  local expected_status="$2"
  local expected_kubectl_calls="$3"
  local expected_sleep_calls="$4"
  local expected_error="${5:-}"
  local kubectl_log="$TEMP_DIR/${scenario}.kubectl.log"
  local sleep_log="$TEMP_DIR/${scenario}.sleep.log"
  local count_root="$TEMP_DIR/${scenario}.counts"
  local output="$TEMP_DIR/${scenario}.output"
  local error="$TEMP_DIR/${scenario}.error"
  local status
  local expected_head=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa

  mkdir -p "$count_root"
  : >"$kubectl_log"
  : >"$sleep_log"
  set +e
  env \
    PATH="$waiter_stub_dir:$PATH" \
    WAITER_SCENARIO="$scenario" \
    WAITER_EXPECTED_HEAD="$expected_head" \
    WAITER_COUNT_ROOT="$count_root" \
    WAITER_KUBECTL_LOG="$kubectl_log" \
    WAITER_SLEEP_LOG="$sleep_log" \
    bash "$waiter" --projections pr-42 pr-42 60 \
    >"$output" 2>"$error"
  status=$?
  set -e

  [[ "$status" -eq "$expected_status" ]]
  [[ "$(wc -l <"$kubectl_log")" -eq "$expected_kubectl_calls" ]]
  [[ "$(wc -l <"$sleep_log")" -eq "$expected_sleep_calls" ]]
  [[ "$(head -n 1 "$kubectl_log")" == \
    "-n pr-42 get secret pr-42-tls --ignore-not-found -o json" ]]
  if [[ "$expected_status" -eq 0 ]]; then
    grep -Fq 'projections=ready' "$output"
  else
    grep -Fq 'kubectl get failed' "$error"
    grep -Fq "$expected_error" "$error"
  fi
}

# Successful two-retry fixtures read 14 canonical projections plus two retries.
run_projection_waiter_fixture projection-absence 0 16 2
run_projection_waiter_fixture projection-command-failure 42 1 0 'Error from server (Forbidden)'
run_projection_waiter_fixture projection-command-not-found 46 1 0 'Error from server (NotFound)'
run_projection_waiter_fixture projection-command-unauthorized 47 1 0 'Error from server (Unauthorized)'
run_projection_waiter_fixture projection-command-usage-error 2 1 0 'error: unknown flag'
run_projection_waiter_fixture projection-transport-recovery 0 16 2
run_projection_waiter_fixture projection-transport-exhaustion 45 3 2 'Unable to connect to the server'
run_projection_waiter_fixture projection-etcd-timeout-recovery 0 16 2
run_projection_waiter_fixture projection-etcd-leader-recovery 0 16 2
run_projection_waiter_fixture projection-overload-recovery 0 16 2
run_projection_waiter_fixture projection-unavailable-recovery 0 16 2
run_projection_waiter_fixture projection-currently-unavailable-recovery 0 16 2
run_projection_waiter_fixture projection-apiserver-shutdown-recovery 0 16 2

run_active_waiter_fixture() {
  local scenario="$1"
  local expected_status="$2"
  local expected_kubectl_calls="$3"
  local expected_sleep_calls="$4"
  local expected_error="${5:-Error from server (Forbidden)}"
  local kubectl_log="$TEMP_DIR/${scenario}.kubectl.log"
  local sleep_log="$TEMP_DIR/${scenario}.sleep.log"
  local count_root="$TEMP_DIR/${scenario}.counts"
  local output="$TEMP_DIR/${scenario}.output"
  local error="$TEMP_DIR/${scenario}.error"
  local status
  local expected_head=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa

  mkdir -p "$count_root"
  : >"$kubectl_log"
  : >"$sleep_log"
  set +e
  env \
    PATH="$waiter_stub_dir:$PATH" \
    WAITER_SCENARIO="$scenario" \
    WAITER_EXPECTED_HEAD="$expected_head" \
    WAITER_COUNT_ROOT="$count_root" \
    WAITER_KUBECTL_LOG="$kubectl_log" \
    WAITER_SLEEP_LOG="$sleep_log" \
    bash "$waiter" pr-42 "$expected_head" pr-42 60 \
    >"$output" 2>"$error"
  status=$?
  set -e

  [[ "$status" -eq "$expected_status" ]]
  [[ "$(wc -l <"$kubectl_log")" -eq "$expected_kubectl_calls" ]]
  [[ "$(wc -l <"$sleep_log")" -eq "$expected_sleep_calls" ]]
  if [[ "$expected_status" -eq 0 ]]; then
    grep -Fq 'identity=pr-42' "$output"
    grep -Fq 'exposureMode=public' "$output"
    grep -Fq 'telnetPort=32000' "$output"
  else
    grep -Fq 'kubectl get failed' "$error"
    grep -Fq "$expected_error" "$error"
  fi
}

run_active_waiter_fixture namespace-absence 0 3 1
run_active_waiter_fixture identity-absence 0 4 1
run_active_waiter_fixture telnet-port-mismatch 0 4 1
run_active_waiter_fixture namespace-command-failure 43 1 0
run_active_waiter_fixture identity-command-failure 44 2 0
run_active_waiter_fixture namespace-transport-recovery 0 4 2
run_active_waiter_fixture namespace-transport-exhaustion 45 3 2 'Unable to connect to the server'
run_active_waiter_fixture identity-transport-recovery 0 6 2
run_active_waiter_fixture identity-transport-exhaustion 46 6 2 'Unable to connect to the server'

# Every waiter mode keeps the existing positive-integer diagnostic while
# enforcing the shared bounded timeout ceiling.
run_waiter_rejects_timeout() {
  local suffix="$1"
  shift
  local kubectl_log="$TEMP_DIR/timeout-${suffix}.kubectl.log"
  local error="$TEMP_DIR/timeout-${suffix}.error"
  local output="$TEMP_DIR/timeout-${suffix}.output"
  local status

  : >"$kubectl_log"
  set +e
  env \
    PATH="$waiter_stub_dir:$PATH" \
    WAITER_KUBECTL_LOG="$kubectl_log" \
    bash "$waiter" "$@" >"$output" 2>"$error"
  status=$?
  set -e

  [[ "$status" -eq 2 ]]
  grep -Fxq 'timeout must be an integer between 1 and 3600' "$error"
  [[ ! -s "$kubectl_log" ]]
}

run_waiter_rejects_timeout projections --projections pr-42 pr-42 3601
run_waiter_rejects_timeout retired --retired pr-42 3601
run_waiter_rejects_timeout active pr-42 aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa pr-42 3601

# Every waiter mode rejects a non-canonical identity through the shared
# identity-name validator before any Kubernetes read.
run_waiter_rejects_identity() {
  local suffix="$1"
  shift
  local kubectl_log="$TEMP_DIR/identity-${suffix}.kubectl.log"
  local error="$TEMP_DIR/identity-${suffix}.error"
  local output="$TEMP_DIR/identity-${suffix}.output"
  local status

  : >"$kubectl_log"
  set +e
  env \
    PATH="$waiter_stub_dir:$PATH" \
    WAITER_KUBECTL_LOG="$kubectl_log" \
    bash "$waiter" "$@" >"$output" 2>"$error"
  status=$?
  set -e

  [[ "$status" -eq 2 ]]
  grep -Fxq 'identity name is not canonical: pr-042' "$error"
  [[ ! -s "$kubectl_log" ]]
}

# shellcheck disable=SC2016 # Assert the literal shared validator call sites.
test "$(grep -Fc 'validate_identity_name "$identity_name"' "$waiter")" -eq 2
run_waiter_rejects_identity projections --projections pr-042 pr-042 60
run_waiter_rejects_identity retired --retired pr-042 60
run_waiter_rejects_identity active pr-042 aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa pr-042 60

run_waiter_accepts_timeout() {
  local scenario="$1"
  local suffix="$2"
  shift 2
  local count_root="$TEMP_DIR/timeout-${suffix}.counts"
  local kubectl_log="$TEMP_DIR/timeout-${suffix}.accepted.kubectl.log"
  local sleep_log="$TEMP_DIR/timeout-${suffix}.accepted.sleep.log"
  local output="$TEMP_DIR/timeout-${suffix}.accepted.output"
  local error="$TEMP_DIR/timeout-${suffix}.accepted.error"

  mkdir -p "$count_root"
  : >"$kubectl_log"
  : >"$sleep_log"
  env \
    PATH="$waiter_stub_dir:$PATH" \
    WAITER_SCENARIO="$scenario" \
    WAITER_EXPECTED_HEAD=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
    WAITER_COUNT_ROOT="$count_root" \
    WAITER_KUBECTL_LOG="$kubectl_log" \
    WAITER_SLEEP_LOG="$sleep_log" \
    bash "$waiter" "$@" >"$output" 2>"$error"
  grep -Fq 'identity=pr-42' "$output"
}

run_waiter_accepts_timeout projection-absence projections --projections pr-42 pr-42 3600
run_waiter_accepts_timeout identity-absence retired --retired pr-42 3600
run_waiter_accepts_timeout namespace-absence active pr-42 aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa pr-42 3600

python3 - "$kubeconfig_action" "$TEMP_DIR/write-kubeconfig.sh" <<'PY'
import sys
from pathlib import Path

import yaml

action = yaml.safe_load(Path(sys.argv[1]).read_text(encoding="utf-8"))
Path(sys.argv[2]).write_text(action["runs"]["steps"][0]["run"], encoding="utf-8")
PY
mkdir -p "$TEMP_DIR/bin"
cat >"$TEMP_DIR/bin/kubectl" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
[[ $# -eq 5 ]]
[[ "$1" == --kubeconfig ]]
[[ "$3" == config && "$4" == view && "$5" == --minify ]]
python3 - "$2" <<'PY'
import sys
from pathlib import Path

import yaml

config = yaml.safe_load(Path(sys.argv[1]).read_text(encoding="utf-8"))
assert isinstance(config, dict)
assert config.get("apiVersion") == "v1"
assert config.get("kind") == "Config"
current_context = config.get("current-context")
assert isinstance(current_context, str) and current_context
contexts = config.get("contexts")
assert isinstance(contexts, list)
assert any(
    isinstance(context, dict)
    and context.get("name") == current_context
    and isinstance(context.get("context"), dict)
    for context in contexts
)
PY
SH
chmod +x "$TEMP_DIR/bin/kubectl"
valid_kubeconfig=$'apiVersion: v1\nkind: Config\ncurrent-context: preview\ncontexts:\n  - name: preview\n    context:\n      cluster: preview\n      user: preview\nclusters:\n  - name: preview\n    cluster:\n      server: https://127.0.0.1\nusers:\n  - name: preview\n    user:\n      token: test-token'
valid_kubeconfig_parent="$TEMP_DIR/missing parent"
valid_kubeconfig_path="$valid_kubeconfig_parent/valid config.kubeconfig"
valid_github_env="$TEMP_DIR/valid-github-env"
test ! -e "$valid_kubeconfig_parent"
: >"$valid_github_env"
PATH="$TEMP_DIR/bin:$PATH" \
  KUBECONFIG_CONTENT="$valid_kubeconfig" \
  KUBECONFIG_PATH="$valid_kubeconfig_path" \
  EXPORT_TO_GITHUB_ENV=true \
  GITHUB_ENV="$valid_github_env" \
  bash "$TEMP_DIR/write-kubeconfig.sh"
test -f "$valid_kubeconfig_path"
test ! -L "$valid_kubeconfig_path"
test "$(stat -c '%a' "$valid_kubeconfig_path")" = 600
test "$(cat "$valid_kubeconfig_path")" = "$valid_kubeconfig"
grep -Fxq "KUBECONFIG=$valid_kubeconfig_path" "$valid_github_env"

opt_out_kubeconfig_path="$TEMP_DIR/opt-out.kubeconfig"
opt_out_github_env="$TEMP_DIR/opt-out-github-env"
: >"$opt_out_github_env"
PATH="$TEMP_DIR/bin:$PATH" \
  KUBECONFIG_CONTENT="$valid_kubeconfig" \
  KUBECONFIG_PATH="$opt_out_kubeconfig_path" \
  EXPORT_TO_GITHUB_ENV=false \
  GITHUB_ENV="$opt_out_github_env" \
  bash "$TEMP_DIR/write-kubeconfig.sh"
test -f "$opt_out_kubeconfig_path"
test "$(cat "$opt_out_kubeconfig_path")" = "$valid_kubeconfig"
test ! -s "$opt_out_github_env"

invalid_export_path="$TEMP_DIR/invalid-export.kubeconfig"
invalid_export_github_env="$TEMP_DIR/invalid-export-github-env"
: >"$invalid_export_github_env"
if PATH="$TEMP_DIR/bin:$PATH" \
  KUBECONFIG_CONTENT="$valid_kubeconfig" \
  KUBECONFIG_PATH="$invalid_export_path" \
  EXPORT_TO_GITHUB_ENV=maybe \
  GITHUB_ENV="$invalid_export_github_env" \
  bash "$TEMP_DIR/write-kubeconfig.sh" >/dev/null 2>&1; then
  echo "shared kubeconfig action accepted an invalid export-to-github-env value" >&2
  exit 1
fi
test ! -e "$invalid_export_path"
test ! -s "$invalid_export_github_env"

symlink_target="$TEMP_DIR/symlink-target.kubeconfig"
symlink_path="$TEMP_DIR/symlink.kubeconfig"
symlink_github_env="$TEMP_DIR/symlink-github-env"
printf 'protected symlink target\n' >"$symlink_target"
ln -s "$symlink_target" "$symlink_path"
: >"$symlink_github_env"
PATH="$TEMP_DIR/bin:$PATH" \
  KUBECONFIG_CONTENT="$valid_kubeconfig" \
  KUBECONFIG_PATH="$symlink_path" \
  EXPORT_TO_GITHUB_ENV=true \
  GITHUB_ENV="$symlink_github_env" \
  bash "$TEMP_DIR/write-kubeconfig.sh"
test ! -L "$symlink_path"
test -f "$symlink_path"
test "$(stat -c '%a' "$symlink_path")" = 600
test "$(cat "$symlink_path")" = "$valid_kubeconfig"
test "$(cat "$symlink_target")" = 'protected symlink target'
grep -Fxq "KUBECONFIG=$symlink_path" "$symlink_github_env"

malformed_kubeconfig_path="$TEMP_DIR/malformed.kubeconfig"
malformed_github_env="$TEMP_DIR/malformed-github-env"
printf 'prior malformed destination\n' >"$malformed_kubeconfig_path"
chmod 644 "$malformed_kubeconfig_path"
: >"$malformed_github_env"
if PATH="$TEMP_DIR/bin:$PATH" \
  KUBECONFIG_CONTENT=$'apiVersion: v1\nkind: Config\ncontexts: [' \
  KUBECONFIG_PATH="$malformed_kubeconfig_path" \
  EXPORT_TO_GITHUB_ENV=true \
  GITHUB_ENV="$malformed_github_env" \
  bash "$TEMP_DIR/write-kubeconfig.sh" >/dev/null 2>&1; then
  echo "shared kubeconfig action accepted malformed content" >&2
  exit 1
fi
test "$(cat "$malformed_kubeconfig_path")" = 'prior malformed destination'
test "$(stat -c '%a' "$malformed_kubeconfig_path")" = 644
test ! -s "$malformed_github_env"
test -z "$(find "$TEMP_DIR" -maxdepth 1 -name '.*.kubeconfig.*' -print -quit)"

missing_kubectl_bin="$TEMP_DIR/missing-kubectl-bin"
missing_kubectl_path="$TEMP_DIR/missing-kubectl.kubeconfig"
missing_kubectl_github_env="$TEMP_DIR/missing-kubectl-github-env"
mkdir -p "$missing_kubectl_bin"
printf 'prior destination without kubectl\n' >"$missing_kubectl_path"
: >"$missing_kubectl_github_env"
if PATH="$missing_kubectl_bin" \
  KUBECONFIG_CONTENT="$valid_kubeconfig" \
  KUBECONFIG_PATH="$missing_kubectl_path" \
  EXPORT_TO_GITHUB_ENV=true \
  GITHUB_ENV="$missing_kubectl_github_env" \
  "$BASH" "$TEMP_DIR/write-kubeconfig.sh" >/dev/null 2>&1; then
  echo "shared kubeconfig action succeeded without kubectl" >&2
  exit 1
fi
test "$(cat "$missing_kubectl_path")" = 'prior destination without kubectl'
test ! -s "$missing_kubectl_github_env"
test -z "$(find "$TEMP_DIR" -maxdepth 1 -name '.*.kubeconfig.*' -print -quit)"

python3 - "$trusted" "$TEMP_DIR/target.sh" <<'PY'
import sys
from pathlib import Path

import yaml

workflow = yaml.safe_load(Path(sys.argv[1]).read_text(encoding="utf-8"))
target = next(
    step
    for step in workflow["jobs"]["validate-target"]["steps"]
    if step.get("id") == "target"
)
target_run = target["run"]
for source, replacement in {
    "${{ github.event.pull_request.number }}": "$EVENT_PR_NUMBER",
    "${{ github.event.pull_request.head.sha }}": "$EVENT_HEAD_SHA",
    "${{ steps.certificate-identity.outputs.mode }}": "$TEST_CERTIFICATE_MODE",
}.items():
    target_run = target_run.replace(source, replacement)
Path(sys.argv[2]).write_text(target_run, encoding="utf-8")
PY
cat >"$TEMP_DIR/bin/gh" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
resource=''
jq_expression=''
previous=''
for argument in "$@"; do
  if [[ "$argument" == repos/* ]]; then
    resource="$argument"
  elif [[ "$previous" == --jq ]]; then
    jq_expression="$argument"
  fi
  previous="$argument"
done
if [[ "$1" == api && "$resource" == repos/example/FireMUD/actions/artifacts/40[12]/zip ]]; then
  printf '%s\n' "$*" >>"${SOURCE_GH_LOG:?}"
  artifact_directory="$(mktemp -d)"
  trap 'rm -rf -- "$artifact_directory"' EXIT
  case "${FAKE_ARTIFACT_FILES:-valid}" in
    valid|extra|missing-metadata)
      cp "${VALID_RENDER_MANIFEST:?}" "$artifact_directory/preview-rendered-sanitized.yaml"
      ;;
    missing-manifest)
      printf '%s\n' '{}' >"$artifact_directory/preview-metadata.json"
      ;;
    *)
      exit 2
      ;;
  esac
  if [[ "${FAKE_ARTIFACT_FILES:-valid}" == valid || "${FAKE_ARTIFACT_FILES:-valid}" == extra ]]; then
    manifest_sha="$(sha256sum "${VALID_RENDER_MANIFEST:?}" | awk '{print $1}')"
    jq -nc \
      --arg event "${FAKE_METADATA_EVENT:-pull_request}" \
      --arg action "${FAKE_METADATA_ACTION:-}" \
      --argjson source_attempt "${FAKE_METADATA_SOURCE_ATTEMPT:-1}" \
      --argjson pr_number "${FAKE_METADATA_PR_NUMBER:-900}" \
      --arg base_sha "${FAKE_METADATA_BASE_SHA:-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb}" \
      --arg head_sha "${FAKE_METADATA_HEAD_SHA:-cccccccccccccccccccccccccccccccccccccccc}" \
      --arg merge_sha "${FAKE_METADATA_MERGE_SHA:-cccccccccccccccccccccccccccccccccccccccc}" \
      --arg image_tag "${FAKE_METADATA_IMAGE_TAG:-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb}" \
      --arg hostname "${FAKE_METADATA_HOSTNAME:-pr-900.preview.firedevops.net}" \
      --arg manifest_sha "$manifest_sha" \
      --arg nonce "${FAKE_METADATA_RETRY_NONCE:-}" \
      '{schemaVersion:1,event:$event,repository:"example/FireMUD",sourceWorkflow:".github/workflows/preview.yml",sourceRunId:42,sourceRunAttempt:$source_attempt,prNumber:$pr_number,baseSha:$base_sha,headSha:$head_sha,mergeSha:$merge_sha,hostname:$hostname,imageTag:$image_tag,manifestSha256:$manifest_sha}
       + (if $event == "repository_dispatch" then {action:$action} else {} end)
       + (if $nonce != "" then {proofRetryNonce:$nonce,proofRetryNamespaceUid:"uid-pr-900"} else {} end)' \
      >"$artifact_directory/preview-metadata.json"
  fi
  if [[ "${FAKE_ARTIFACT_FILES:-valid}" == extra ]]; then
    printf '%s\n' extra >"$artifact_directory/unexpected.txt"
  fi
  python3 - "$artifact_directory" <<'PYZIP'
import sys
from io import BytesIO
from pathlib import Path
from zipfile import ZipFile

archive = BytesIO()
with ZipFile(archive, "w") as fixture:
    for file in Path(sys.argv[1]).iterdir():
        fixture.write(file, file.name)
sys.stdout.buffer.write(archive.getvalue())
PYZIP
  exit 0
fi
case "$resource" in
  repos/example/FireMUD/actions/runs/42)
    if [[ -z "$jq_expression" ]]; then
      previous_source_reads="$(grep -Fxc "$*" "${SOURCE_GH_LOG:?}" 2>/dev/null || true)"
      printf '%s\n' "$*" >>"$SOURCE_GH_LOG"
      if [[ "${previous_source_reads:-0}" -gt 0 && -n "${FAKE_REFRESHED_WORKFLOW_RUN_JSON:-}" ]]; then
        printf '%s' "$FAKE_REFRESHED_WORKFLOW_RUN_JSON"
      elif [[ -n "${FAKE_WORKFLOW_RUN_JSON:-}" ]]; then
        printf '%s' "$FAKE_WORKFLOW_RUN_JSON"
      else
        printf '%s' '{"conclusion":"success","head_sha":"cccccccccccccccccccccccccccccccccccccccc","path":".github/workflows/preview.yml","event":"pull_request","repository":{"full_name":"example/FireMUD"},"pull_requests":[{"number":900,"head":{"sha":"cccccccccccccccccccccccccccccccccccccccc"}}]}'
      fi
    elif [[ "$jq_expression" == .path ]]; then
      printf '%s' '.github/workflows/preview.yml'
    else
      printf '%s' 900
    fi
    ;;
  repos/example/FireMUD/pulls/900)
    pr_call_count=0
    if [[ -n "${FAKE_PR_JSON_CALL_COUNT:-}" && -f "$FAKE_PR_JSON_CALL_COUNT" ]]; then
      pr_call_count="$(<"$FAKE_PR_JSON_CALL_COUNT")"
    fi
    pr_call_count=$((pr_call_count + 1))
    if [[ -n "${FAKE_PR_JSON_CALL_COUNT:-}" ]]; then
      printf '%s\n' "$pr_call_count" >"$FAKE_PR_JSON_CALL_COUNT"
    fi
    changed_file_count="${TEST_PR_CHANGED_FILES_JSON:-1}"
    if [[ -n "${TEST_PR_CHANGED_FILES_SEQUENCE:-}" ]]; then
      IFS=, read -r -a changed_file_counts <<<"$TEST_PR_CHANGED_FILES_SEQUENCE"
      changed_file_count="${changed_file_counts[$((pr_call_count - 1))]:-${changed_file_counts[-1]}}"
    fi
    mergeable_state_json="$(jq -cn --arg value "${TEST_PR_MERGEABLE_STATE:-clean}" '$value')"
    case "${TEST_PR_MERGEABLE_STATE:-clean}" in
      true|false|null)
        mergeable_state_json="${TEST_PR_MERGEABLE_STATE}"
        ;;
    esac
    base_ref="${TEST_PR_BASE_REF-develop}"
    if [[ "${TEST_PR_IMAGE_BASE_SCENARIO:-}" == retargeted* && "$pr_call_count" -gt 1 ]]; then
      base_ref=main
    fi
    jq -nc \
      --arg state "${TEST_PR_STATE:-open}" \
      --arg head "${TEST_PR_HEAD_SHA:-cccccccccccccccccccccccccccccccccccccccc}" \
      --arg repository "${TEST_PR_HEAD_REPOSITORY:-example/FireMUD}" \
      --arg base_ref "$base_ref" \
      --arg invalid_base_ref "${TEST_PR_INVALID_BASE_REF:-}" \
      --arg base_sha "${TEST_PR_BASE_SHA:-dddddddddddddddddddddddddddddddddddddddd}" \
      --arg merge "${TEST_PR_MERGE_SHA:-cccccccccccccccccccccccccccccccccccccccc}" \
      --argjson mergeable "${TEST_PR_MERGEABLE:-true}" \
      --argjson mergeable_state "$mergeable_state_json" \
      --argjson labels "${TEST_PR_LABELS_JSON:-[]}" \
      --argjson changed_files "$changed_file_count" \
      --argjson number "${TEST_PR_NUMBER:-900}" \
      '{number:$number,state:$state,changed_files:$changed_files,head:{sha:$head,repo:{full_name:$repository}},base:{ref:$base_ref,sha:$base_sha,repo:{full_name:"example/FireMUD"}},merge_commit_sha:(if $merge == "null" then null else $merge end),mergeable:$mergeable,mergeable_state:$mergeable_state,labels:$labels,user:{login:"human"}}
        | if $invalid_base_ref == "missing" then del(.base.ref)
          elif $invalid_base_ref == "number" then .base.ref = 12 else . end'
    ;;
  repos/example/FireMUD/git/ref/heads/*)
    if [[ "${TEST_PR_BASE_REF_UNAVAILABLE:-false}" == true ]]; then
      printf '%s\n' "$*" >>"${SOURCE_GH_LOG:?}"
      exit 1
    fi
    live_base='bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb'
    if [[ -n "${TEST_PR_IMAGE_BASE_SCENARIO:-}" ]]; then
      base_call_file="${FAKE_PR_JSON_CALL_COUNT}.base"
      base_calls=0
      if [[ -f "$base_call_file" ]]; then base_calls="$(<"$base_call_file")"; fi
      base_calls=$((base_calls + 1))
      printf '%s' "$base_calls" >"$base_call_file"
      if (( base_calls > 1 )); then
        case "$TEST_PR_IMAGE_BASE_SCENARIO" in
          advanced|retargeted|retargeted-wrong-ref) live_base='dddddddddddddddddddddddddddddddddddddddd' ;;
          *) exit 1 ;;
        esac
      fi
    fi
    returned_ref="refs/heads/${resource#repos/example/FireMUD/git/ref/heads/}"
    if [[ "${TEST_PR_IMAGE_BASE_SCENARIO:-}" == retargeted-wrong-ref && "$returned_ref" == refs/heads/main ]]; then
      returned_ref=refs/heads/develop
    fi
    jq -cn --arg ref "$returned_ref" --arg sha "$live_base" '{ref:$ref,object:{sha:$sha}}'
    ;;
  repos/example/FireMUD/commits/cccccccccccccccccccccccccccccccccccccccc)
    if [[ "${FAKE_STALE_MERGE_PARENTS:-false}" == true ]]; then
      printf '%s' '{"sha":"cccccccccccccccccccccccccccccccccccccccc","parents":[{"sha":"dddddddddddddddddddddddddddddddddddddddd"},{"sha":"cccccccccccccccccccccccccccccccccccccccc"}]}'
    else
      printf '%s' '{"sha":"cccccccccccccccccccccccccccccccccccccccc","parents":[{"sha":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"},{"sha":"cccccccccccccccccccccccccccccccccccccccc"}]}'
    fi
    ;;
  repos/example/FireMUD/commits/dddddddddddddddddddddddddddddddddddddddd)
    [[ "${TEST_PR_MERGE_SHA:-}" == dddddddddddddddddddddddddddddddddddddddd ]]
    printf '%s' '{"sha":"dddddddddddddddddddddddddddddddddddddddd","parents":[{"sha":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"},{"sha":"cccccccccccccccccccccccccccccccccccccccc"}]}'
    ;;
  repos/example/FireMUD/actions/runs/42/artifacts\?per_page=100)
    printf '%s\n' "$*" >>"${SOURCE_GH_LOG:?}"
    if [[ -n "${FAKE_ARTIFACTS_JSON:-}" ]]; then
      printf '%s' "$FAKE_ARTIFACTS_JSON"
    else
      printf '%s' '[{"artifacts":[]}]'
    fi
    ;;
  repos/example/FireMUD/pulls/900/files\?per_page=100)
    if [[ "${FAKE_PR_FILES_FAILURE:-false}" == true ]]; then
      files_call_count=0
      if [[ -n "${FAKE_PR_FILES_CALL_COUNT:-}" && -f "$FAKE_PR_FILES_CALL_COUNT" ]]; then
        files_call_count="$(<"$FAKE_PR_FILES_CALL_COUNT")"
      fi
      files_call_count=$((files_call_count + 1))
      if [[ -n "${FAKE_PR_FILES_CALL_COUNT:-}" ]]; then
        printf '%s\n' "$files_call_count" >"$FAKE_PR_FILES_CALL_COUNT"
      fi
      if ((files_call_count == 2)); then
        exit 1
      fi
    fi
    if [[ -n "${FAKE_PR_FILES_JSON:-}" ]]; then
      printf '%s' "$FAKE_PR_FILES_JSON"
    else
      printf '%s' '[[{"filename":"docs/readme.md"}]]'
    fi
    ;;
  *)
    printf 'unexpected fake gh invocation: %s\n' "$*" >&2
    exit 2
    ;;
esac
SH
chmod +x "$TEMP_DIR/bin/gh"
target_gh_log="$TEMP_DIR/target-gh.log"
(
  cd "$ROOT_DIR"
  PATH="$TEMP_DIR/bin:$PATH" \
    GH_TOKEN=fake \
    GITHUB_REPOSITORY=example/FireMUD \
    EVENT_NAME=workflow_run \
    EVENT_ACTION=completed \
    WORKFLOW_RUN_ID=42 \
    WORKFLOW_RUN_ATTEMPT=1 \
    WORKFLOW_RUN_HEAD_SHA=cccccccccccccccccccccccccccccccccccccccc \
    EVENT_PR_NUMBER='' \
    EVENT_HEAD_SHA='' \
    INPUT_PR_NUMBER='' \
    INPUT_HEAD_SHA='' \
    INPUT_ACTION='' \
    FAKE_WORKFLOW_RUN_JSON='{"id":42,"status":"completed","run_attempt":1,"conclusion":"success","head_sha":"cccccccccccccccccccccccccccccccccccccccc","path":".github/workflows/preview.yml","event":"pull_request","repository":{"full_name":"example/FireMUD"},"pull_requests":[]}' \
    SOURCE_GH_LOG="$target_gh_log" \
    GITHUB_OUTPUT="$TEMP_DIR/output" \
    bash "$TEMP_DIR/target.sh"
) >"$TEMP_DIR/target-no-association.log"
grep -Fq 'Ignoring source run without a bound pull request association.' "$TEMP_DIR/target-no-association.log"
test "$(cat "$TEMP_DIR/output")" = $'action=none\nretire_identity=false\ncleanup_state=none'
test "$(cat "$target_gh_log")" = 'api repos/example/FireMUD/actions/runs/42'

target_rendered_manifest="$TEMP_DIR/target-preview-rendered.yaml"
printf '%s\n' 'apiVersion: v1' 'kind: ConfigMap' 'metadata:' '  name: target-fixture' \
  >"$target_rendered_manifest"
# This fixture exercises the trusted workflow's source/artifact binding. The
# manifest validator itself has separate executable schema and rejection tests.
target_fixture_bin="$TEMP_DIR/target-fixture-bin"
mkdir -p "$target_fixture_bin"
cat >"$target_fixture_bin/python3" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
if [[ "${1:-}" == ./dev-tools/hosted/preview/validate-preview-artifact.py ]]; then
  if [[ "${2:-}" == retry-receipt ]]; then
    exec "${TARGET_REAL_PYTHON3:?}" "$@"
  fi
  if [[ "${2:-}" == exposure-mode ]]; then
    [[ -f "${3:-}" ]]
    printf '%s\n' "${FAKE_EXPOSURE_MODE:-private}"
    exit 0
  fi
  [[ -f "${2:-}" && -f "${3:-}" ]]
  exit 0
fi
exec "${TARGET_REAL_PYTHON3:?}" "$@"
SH
chmod +x "$target_fixture_bin/python3"
target_real_python3="$(command -v python3)"

legacy_artifact_name='preview-render-pr-900-cccccccccccccccccccccccccccccccccccccccc'
canonical_artifact_name="${legacy_artifact_name}-attempt-1"
valid_workflow_run_json='{"id":42,"status":"completed","conclusion":"success","run_attempt":1,"head_sha":"cccccccccccccccccccccccccccccccccccccccc","path":".github/workflows/preview.yml","event":"pull_request","repository":{"full_name":"example/FireMUD"},"pull_requests":[{"number":900,"head":{"sha":"cccccccccccccccccccccccccccccccccccccccc"}}]}'
distinct_source_sha=dddddddddddddddddddddddddddddddddddddddd
distinct_source_workflow_run_json='{"id":42,"status":"completed","conclusion":"success","run_attempt":1,"head_sha":"dddddddddddddddddddddddddddddddddddddddd","path":".github/workflows/preview.yml@refs/pull/900/merge","event":"pull_request","repository":{"full_name":"example/FireMUD"},"pull_requests":[{"number":900,"head":{"sha":"dddddddddddddddddddddddddddddddddddddddd"}}]}'
valid_artifacts_json='[{"artifacts":[{"id":401,"name":"'"$canonical_artifact_name"'","expired":false},{"name":"old-preview","expired":true},{"name":"unrelated-artifact","expired":false}]}]'

run_deploy_target_fixture() {
  local scenario="$1"
  local expected_status="$2"
  local expected_message="$3"
  local output="$TEMP_DIR/deploy-target-${scenario}.output"
  local stdout="$TEMP_DIR/deploy-target-${scenario}.stdout"
  local stderr="$TEMP_DIR/deploy-target-${scenario}.stderr"
  local status

  : >"$output"
  : >"$TEMP_DIR/deploy-target-${scenario}.pr-json-call-count"
  set +e
  (
    cd "$ROOT_DIR"
    env \
      PATH="$target_fixture_bin:$TEMP_DIR/bin:$PATH" \
      TARGET_REAL_PYTHON3="$target_real_python3" \
      GH_TOKEN=fake \
      GITHUB_REPOSITORY=example/FireMUD \
      EVENT_NAME=workflow_run \
      EVENT_ACTION=completed \
      WORKFLOW_RUN_ID=42 \
      WORKFLOW_RUN_ATTEMPT="${FAKE_FIXTURE_CALLBACK_ATTEMPT:-1}" \
      WORKFLOW_RUN_HEAD_SHA="${FAKE_FIXTURE_WORKFLOW_RUN_HEAD_SHA:-cccccccccccccccccccccccccccccccccccccccc}" \
      DEFAULT_BRANCH=develop \
      ARTIFACT_DIRECTORY="$TEMP_DIR/deploy-target-${scenario}-artifact" \
      SOURCE_GH_LOG="$TEMP_DIR/deploy-target-${scenario}.gh.log" \
      GITHUB_OUTPUT="$output" \
      FAKE_WORKFLOW_RUN_JSON="${FAKE_FIXTURE_WORKFLOW_RUN_JSON:-$valid_workflow_run_json}" \
      FAKE_REFRESHED_WORKFLOW_RUN_JSON="${FAKE_FIXTURE_REFRESHED_WORKFLOW_RUN_JSON:-}" \
      FAKE_ARTIFACTS_JSON="${FAKE_FIXTURE_ARTIFACTS_JSON:-$valid_artifacts_json}" \
      FAKE_ARTIFACT_FILES="${FAKE_FIXTURE_ARTIFACT_FILES:-valid}" \
      FAKE_METADATA_SOURCE_ATTEMPT="${FAKE_FIXTURE_METADATA_SOURCE_ATTEMPT:-1}" \
      FAKE_METADATA_BASE_SHA="${FAKE_FIXTURE_METADATA_BASE_SHA:-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb}" \
      FAKE_METADATA_MERGE_SHA="${FAKE_FIXTURE_METADATA_MERGE_SHA:-cccccccccccccccccccccccccccccccccccccccc}" \
      TEST_PR_LABELS_JSON="${FAKE_FIXTURE_PR_LABELS_JSON:-[]}" \
      TEST_PR_MERGEABLE="${FAKE_FIXTURE_MERGEABLE:-${TEST_PR_MERGEABLE:-true}}" \
      TEST_PR_MERGEABLE_STATE="${FAKE_FIXTURE_MERGEABLE_STATE:-${TEST_PR_MERGEABLE_STATE:-clean}}" \
      TEST_PR_CHANGED_FILES_JSON="${FAKE_FIXTURE_CHANGED_FILES_JSON:-1}" \
      TEST_PR_CHANGED_FILES_SEQUENCE="${FAKE_FIXTURE_CHANGED_FILES_SEQUENCE:-}" \
      FAKE_PR_FILES_FAILURE="${FAKE_FIXTURE_PR_FILES_FAILURE:-false}" \
      FAKE_PR_FILES_CALL_COUNT="$TEMP_DIR/deploy-target-${scenario}.pr-files-call-count" \
      FAKE_PR_JSON_CALL_COUNT="$TEMP_DIR/deploy-target-${scenario}.pr-json-call-count" \
      TEST_CERTIFICATE_MODE="${FAKE_FIXTURE_CERTIFICATE_MODE:-hosted-controller}" \
      FAKE_EXPOSURE_MODE="${FAKE_FIXTURE_EXPOSURE_MODE:-private}" \
      FAKE_PR_FILES_JSON="${FAKE_FIXTURE_PR_FILES_JSON:-}" \
      VALID_RENDER_MANIFEST="$target_rendered_manifest" \
      bash "$TEMP_DIR/target.sh"
  ) >"$stdout" 2>"$stderr"
  status=$?
  set -e

  if [[ "$status" -ne "$expected_status" ]]; then
    echo "deploy target fixture ${scenario}: expected status ${expected_status}, actual ${status}" >&2
    cat "$stdout" "$stderr" >&2
    return 1
  fi
  grep -Fq "$expected_message" "$output" "$stdout" "$stderr" 2>/dev/null || {
    echo "deploy target fixture ${scenario} did not emit expected diagnostic: ${expected_message}" >&2
    echo "--- ${scenario} output ---" >&2
    cat "$output" "$stdout" "$stderr" "$TEMP_DIR/deploy-target-${scenario}.gh.log" >&2
    return 1
  }
}

run_deploy_target_fixture valid 0 'action=deploy'
grep -Fxq "artifact_id=401" "$TEMP_DIR/deploy-target-valid.output"
qualified_source_run_json="$(jq -c '.path += "@refs/pull/900/merge"' <<<"$valid_workflow_run_json")"
FAKE_FIXTURE_WORKFLOW_RUN_JSON="$qualified_source_run_json" \
  run_deploy_target_fixture qualified-source-deploy 0 'action=deploy'
grep -Fxq 'action=deploy' "$TEMP_DIR/deploy-target-qualified-source-deploy.output"
grep -Fxq "artifact_id=401" "$TEMP_DIR/deploy-target-qualified-source-deploy.output"
for reference in develop refs/heads/develop; do
  dispatch_run="$(jq -c --arg reference "$reference" '
    .event = "repository_dispatch" | .head_branch = "develop" | .path += ("@" + $reference)
    | del(.pull_requests)' <<<"$valid_workflow_run_json")"
  FAKE_FIXTURE_WORKFLOW_RUN_JSON="$dispatch_run" FAKE_METADATA_EVENT=repository_dispatch \
    FAKE_METADATA_ACTION=deploy run_deploy_target_fixture "dispatch-${reference##*/}-${#reference}" 0 'action=deploy'
  grep -Fxq 'action=deploy' "$TEMP_DIR/deploy-target-dispatch-${reference##*/}-${#reference}.output"
done
foreign_dispatch_run="$(jq -c '
  .event = "repository_dispatch" | .head_branch = "develop" | .path += "@refs/heads/not-develop"
  | del(.pull_requests)' <<<"$valid_workflow_run_json")"
FAKE_FIXTURE_WORKFLOW_RUN_JSON="$foreign_dispatch_run" \
  run_deploy_target_fixture foreign-dispatch-path 1 'Unexpected source run path'
cross_pr_qualified_source_run_json="$(jq -c '
  .path += "@refs/pull/901/merge" | .pull_requests += [{number:901,head:{sha:.head_sha}}]
' <<<"$valid_workflow_run_json")"
FAKE_FIXTURE_WORKFLOW_RUN_JSON="$cross_pr_qualified_source_run_json" \
  run_deploy_target_fixture qualified-source-cross-pr 0 'Ignoring artifact not bound to the qualified source path pull request.'
grep -Fxq 'action=none' "$TEMP_DIR/deploy-target-qualified-source-cross-pr.output"

FAKE_FIXTURE_PR_FILES_JSON='[[{"filename":"services/game-session-service/src/main/resources/db/migration/V2__scope_gameplay_command_identity.sql"}]]' \
  run_deploy_target_fixture v2-schema-migration 0 'v2_schema_migration_change=true'
FAKE_FIXTURE_PR_FILES_JSON='[[{"filename":"services/game-session-service/src/main/resources/db/migration/R__refresh_runtime_views.sql"}]]' \
  run_deploy_target_fixture repeatable-schema-migration 0 'v2_schema_migration_change=true'
FAKE_FIXTURE_PR_FILES_JSON='[[{"filename":"services/game-session-service/src/main/resources/db/migration/afterMigrate__validate_runtime_state.sql"}]]' \
  run_deploy_target_fixture callback-schema-migration 0 'v2_schema_migration_change=true'
FAKE_FIXTURE_PR_FILES_JSON='[[{"filename":"services/game-session-service/src/main/resources/db/migration/nested/V3__nested_schema_change.sql"}]]' \
  run_deploy_target_fixture nested-schema-migration 0 'v2_schema_migration_change=true'
FAKE_FIXTURE_PR_FILES_JSON='[[{"filename":"services/common-saga/src/main/resources/db/migration/saga/V1__saga_baseline.sql"}]]' \
  run_deploy_target_fixture common-saga-schema-migration 0 'v2_schema_migration_change=true'
FAKE_FIXTURE_PR_FILES_JSON='[[{"filename":"services/example/src/main/java/db/migration/nested/UnsafeMigration.java"}]]' \
  run_deploy_target_fixture java-flyway-migration-class 0 'v2_schema_migration_change=true'
FAKE_FIXTURE_PR_FILES_JSON='[[{"filename":"services/example/src/main/kotlin/db/migration/nested/UnsafeMigration.kt"}]]' \
  run_deploy_target_fixture kotlin-flyway-migration-class 0 'v2_schema_migration_change=true'
FAKE_FIXTURE_CHANGED_FILES_JSON=2 \
FAKE_FIXTURE_PR_FILES_JSON='[[{"filename":"services/example/src/test/java/db/migration/ExampleTest.java"},{"filename":"services/example/src/test/kotlin/db/migration/ExampleTest.kt"}]]' \
  run_deploy_target_fixture migration-test-sources 0 'action=deploy'
grep -Fxq 'v2_schema_migration_change=false' "$TEMP_DIR/deploy-target-migration-test-sources.output"
FAKE_FIXTURE_PR_FILES_JSON='[[{"filename":"services/game-session-service/src/main/resources/db/migration/README.md"}]]' \
  run_deploy_target_fixture ordinary-migration-directory-file 0 'action=deploy'
grep -Fxq 'v2_schema_migration_change=false' "$TEMP_DIR/deploy-target-ordinary-migration-directory-file.output"
FAKE_FIXTURE_PR_FILES_JSON='[[{"filename":"docs/readme.md"}]]' \
FAKE_FIXTURE_CHANGED_FILES_SEQUENCE='2,1' \
  run_deploy_target_fixture truncated-pr-file-list 0 'v2_schema_migration_change=true'
FAKE_FIXTURE_PR_FILES_JSON='[[{"filename":"docs/readme.md"}]]' \
FAKE_FIXTURE_CHANGED_FILES_SEQUENCE='"invalid",1' \
  run_deploy_target_fixture malformed-pr-file-count 0 'v2_schema_migration_change=true'
FAKE_FIXTURE_PR_FILES_JSON='[[{"filename":"docs/readme.md"}]]' \
  run_deploy_target_fixture complete-ordinary-file-list 0 'action=deploy'
grep -Fxq 'v2_schema_migration_change=false' "$TEMP_DIR/deploy-target-complete-ordinary-file-list.output"
FAKE_FIXTURE_PR_FILES_FAILURE=true \
  run_deploy_target_fixture failed-pr-file-list 0 'v2_schema_migration_change=true'
FAKE_FIXTURE_CERTIFICATE_MODE=standalone \
  run_deploy_target_fixture standalone-private 1 \
    'Private bridge proof requires hosted-controller identity.'
test ! -s "$TEMP_DIR/deploy-target-standalone-private.output"
FAKE_FIXTURE_EXPOSURE_MODE=public \
  run_deploy_target_fixture controller-public 0 'action=deploy'
FAKE_FIXTURE_CERTIFICATE_MODE=standalone FAKE_FIXTURE_EXPOSURE_MODE=public \
  run_deploy_target_fixture standalone-public 0 'action=deploy'

# Natural render consumption requires callback, REST run, and artifact to agree on the attempt.
second_attempt_run_json="$(jq -c '.run_attempt = 2' <<<"$valid_workflow_run_json")"
FAKE_FIXTURE_WORKFLOW_RUN_JSON="$second_attempt_run_json" \
FAKE_FIXTURE_METADATA_SOURCE_ATTEMPT=2 \
  run_deploy_target_fixture natural-stale-callback 0 \
    'Ignoring render callback not bound to the current source attempt.'
test "$(wc -l < "$TEMP_DIR/deploy-target-natural-stale-callback.gh.log")" = 1
both_attempt_artifacts="$(jq -c --arg name "${legacy_artifact_name}-attempt-2" \
  '.[0].artifacts += [{id:402,name:$name,expired:false}]' <<<"$valid_artifacts_json")"
FAKE_FIXTURE_WORKFLOW_RUN_JSON="$second_attempt_run_json" \
FAKE_FIXTURE_ARTIFACTS_JSON="$both_attempt_artifacts" \
FAKE_FIXTURE_CALLBACK_ATTEMPT=2 \
FAKE_FIXTURE_METADATA_SOURCE_ATTEMPT=2 \
  run_deploy_target_fixture natural-matching-attempt 0 'action=deploy'
grep -Fxq 'render_run_attempt=2' "$TEMP_DIR/deploy-target-natural-matching-attempt.output"
grep -Fxq 'artifact_id=402' "$TEMP_DIR/deploy-target-natural-matching-attempt.output"
grep -Fxq 'api repos/example/FireMUD/actions/artifacts/402/zip' \
  "$TEMP_DIR/deploy-target-natural-matching-attempt.gh.log"
FAKE_FIXTURE_REFRESHED_WORKFLOW_RUN_JSON="$second_attempt_run_json" \
  run_deploy_target_fixture reran-after-artifact-pin 0 \
    'Ignoring render whose source attempt is no longer a current completed success.'
attempt_log="$TEMP_DIR/deploy-target-reran-after-artifact-pin.gh.log"
mapfile -t attempt_reads < <(grep -Fnx 'api repos/example/FireMUD/actions/runs/42' "$attempt_log" | cut -d: -f1)
artifact_list="$(grep -Fn 'repos/example/FireMUD/actions/runs/42/artifacts' "$attempt_log" | cut -d: -f1)"
artifact_download="$(grep -Fnx 'api repos/example/FireMUD/actions/artifacts/401/zip' "$attempt_log" | cut -d: -f1)"
test "${#attempt_reads[@]}" = 2
test "${attempt_reads[0]}" -lt "$artifact_list"
test "$artifact_list" -lt "$artifact_download"
test "$artifact_download" -lt "${attempt_reads[1]}"
grep -Fxq 'action=none' "$TEMP_DIR/deploy-target-reran-after-artifact-pin.output"
FAKE_FIXTURE_WORKFLOW_RUN_JSON="$second_attempt_run_json" \
FAKE_FIXTURE_ARTIFACTS_JSON="$both_attempt_artifacts" \
FAKE_FIXTURE_CALLBACK_ATTEMPT=2 \
FAKE_FIXTURE_METADATA_SOURCE_ATTEMPT=1 \
  run_deploy_target_fixture natural-stale-artifact 0 \
    'Ignoring render metadata not bound to the current source attempt.'
test "$(cat "$TEMP_DIR/deploy-target-natural-stale-artifact.output")" = $'action=none\nretire_identity=false\ncleanup_state=none'

# A real natural preview uses H in the REST run, its workflow_run callback and PR
# association; the sanitized artifact also records the different execution merge M.
native_merge_sha=dddddddddddddddddddddddddddddddddddddddd
native_source_run_json="$(jq -c '.pull_requests[0].base.sha = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"' <<<"$valid_workflow_run_json")"
TEST_PR_BASE_SHA="bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" \
TEST_PR_MERGE_SHA="$native_merge_sha" \
FAKE_FIXTURE_METADATA_MERGE_SHA="$native_merge_sha" \
FAKE_FIXTURE_WORKFLOW_RUN_JSON="$native_source_run_json" \
  run_deploy_target_fixture native-distinct-merge 0 'action=deploy'
grep -Fxq 'head_sha=cccccccccccccccccccccccccccccccccccccccc' "$TEMP_DIR/deploy-target-native-distinct-merge.output"
grep -Fxq "merge_sha=$native_merge_sha" "$TEMP_DIR/deploy-target-native-distinct-merge.output"
TEST_PR_BASE_SHA="bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" \
TEST_PR_MERGE_SHA="$native_merge_sha" \
FAKE_FIXTURE_METADATA_MERGE_SHA="$native_merge_sha" \
FAKE_FIXTURE_WORKFLOW_RUN_JSON="$native_source_run_json" \
FAKE_FIXTURE_WORKFLOW_RUN_HEAD_SHA="$native_merge_sha" \
  run_deploy_target_fixture native-distinct-merge-callback 1 'Unexpected source run head'
test ! -s "$TEMP_DIR/deploy-target-native-distinct-merge-callback.output"

# A merge-reported callback must agree with REST and the provider-confirmed
# current merge parents. An empty association requires the exact native PR path.
for source_binding in associated qualified-empty; do
  bound_merge_run="$(jq -c --arg sha "$native_merge_sha" --arg binding "$source_binding" '
    .head_sha = $sha | if $binding == "qualified-empty"
      then .path += "@refs/pull/900/merge" | .pull_requests = [] else . end
  ' <<<"$native_source_run_json")"
  TEST_PR_BASE_SHA="bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" \
  TEST_PR_MERGE_SHA="$native_merge_sha" \
  FAKE_FIXTURE_METADATA_MERGE_SHA="$native_merge_sha" \
  FAKE_FIXTURE_WORKFLOW_RUN_JSON="$bound_merge_run" \
  FAKE_FIXTURE_WORKFLOW_RUN_HEAD_SHA="$native_merge_sha" \
    run_deploy_target_fixture "native-merge-$source_binding" 0 'action=deploy'
done
bare_empty_merge_run="$(jq -c --arg sha "$native_merge_sha" '
  .head_sha = $sha | .pull_requests = []
' <<<"$native_source_run_json")"
FAKE_FIXTURE_WORKFLOW_RUN_JSON="$bare_empty_merge_run" \
FAKE_FIXTURE_WORKFLOW_RUN_HEAD_SHA="$native_merge_sha" \
  run_deploy_target_fixture native-merge-bare-empty 0 'Ignoring source run without a bound pull request association.'

# A PR source run needs native identity in addition to the artifact head.
FAKE_FIXTURE_WORKFLOW_RUN_JSON="$distinct_source_workflow_run_json" \
FAKE_FIXTURE_WORKFLOW_RUN_HEAD_SHA="$distinct_source_sha" \
  run_deploy_target_fixture distinct-source-head 0 'Ignoring artifact not bound to the source run pull request and head.'
grep -Fxq "action=none" "$TEMP_DIR/deploy-target-distinct-source-head.output"
# Independently prove neither the API run head nor association can substitute for the other.
run_head_only_json="$(jq -c --arg sha "$distinct_source_sha" '.head_sha=$sha' <<<"$valid_workflow_run_json")"
association_head_only_json="$(jq -c --arg sha "$distinct_source_sha" '.pull_requests[0].head.sha=$sha' <<<"$valid_workflow_run_json")"
FAKE_FIXTURE_WORKFLOW_RUN_JSON="$run_head_only_json" \
FAKE_FIXTURE_WORKFLOW_RUN_HEAD_SHA="$distinct_source_sha" \
  run_deploy_target_fixture run-head-only 0 'Ignoring artifact not bound to the source run pull request and head.'
grep -Fxq "action=none" "$TEMP_DIR/deploy-target-run-head-only.output"
FAKE_FIXTURE_WORKFLOW_RUN_JSON="$association_head_only_json" \
  run_deploy_target_fixture association-head-only 0 'Ignoring artifact not bound to the source run pull request and head.'
grep -Fxq "action=none" "$TEMP_DIR/deploy-target-association-head-only.output"

# Reach the final artifact binding guard: PR 901/D satisfies the initial run
# association check, but the bare-path run/callback head D cannot authorize PR 900/C.
final_run_head_mismatch_json="$(jq -c --arg sha "$distinct_source_sha" '
  .head_sha = $sha | .pull_requests = [{number:901,head:{sha:$sha}}] + .pull_requests
' <<<"$valid_workflow_run_json")"
FAKE_FIXTURE_WORKFLOW_RUN_JSON="$final_run_head_mismatch_json" \
FAKE_FIXTURE_WORKFLOW_RUN_HEAD_SHA="$distinct_source_sha" \
  run_deploy_target_fixture final-run-head-mismatch 0 'Ignoring artifact not bound to the source run pull request and head.'
test "$(cat "$TEMP_DIR/deploy-target-final-run-head-mismatch.output")" = $'action=none\nretire_identity=false\ncleanup_state=none'
grep -Fxq 'api repos/example/FireMUD/actions/runs/42' \
  "$TEMP_DIR/deploy-target-final-run-head-mismatch.gh.log"
grep -Fxq 'api --paginate --slurp repos/example/FireMUD/actions/runs/42/artifacts?per_page=100' \
  "$TEMP_DIR/deploy-target-final-run-head-mismatch.gh.log"
grep -Fxq 'api repos/example/FireMUD/actions/artifacts/401/zip' \
  "$TEMP_DIR/deploy-target-final-run-head-mismatch.gh.log"

# Unrelated native associations do not erase the uniquely selected artifact target.
for association_order in before after; do
  multiple_association_json="$(jq -c --arg order "$association_order" '
    .pull_requests = (if $order == "before" then [{number:901,head:{sha:.head_sha}}] + .pull_requests
      else .pull_requests + [{number:901,head:{sha:.head_sha}}] end)' <<<"$valid_workflow_run_json")"
  FAKE_FIXTURE_WORKFLOW_RUN_JSON="$multiple_association_json" \
    run_deploy_target_fixture "multiple-associations-${association_order}" 0 'action=deploy'
  grep -Fxq 'action=deploy' "$TEMP_DIR/deploy-target-multiple-associations-${association_order}.output"
done
duplicate_target_json="$(jq -c '.pull_requests += .pull_requests' <<<"$valid_workflow_run_json")"
FAKE_FIXTURE_WORKFLOW_RUN_JSON="$duplicate_target_json" \
  run_deploy_target_fixture duplicate-target-association 0 'Ignoring artifact not bound to the source run pull request and head.'
grep -Fxq "action=none" "$TEMP_DIR/deploy-target-duplicate-target-association.output"

FAKE_FIXTURE_ARTIFACTS_JSON="$(jq -nc --arg name "$legacy_artifact_name" \
  '[{artifacts:[{id:401,name:$name,expired:false}]}]')" \
  run_deploy_target_fixture unknown-legacy-attempt 0 \
    'Ignoring source run without exactly one canonical preview artifact.'
FAKE_FIXTURE_ARTIFACTS_JSON='[{"artifacts":[]}]' \
  run_deploy_target_fixture missing-canonical 0 \
    'Ignoring source run without exactly one canonical preview artifact.'
FAKE_FIXTURE_ARTIFACTS_JSON='[{"artifacts":[{"name":"'"$canonical_artifact_name"'","expired":false}]}]' \
  run_deploy_target_fixture missing-immutable-artifact-id 0 \
    'Ignoring source run without an immutable preview artifact ID.'
if grep -Fq '/actions/artifacts/' "$TEMP_DIR/deploy-target-missing-immutable-artifact-id.gh.log"; then exit 1; fi
FAKE_FIXTURE_ARTIFACTS_JSON='[{"artifacts":[{"id":401,"name":"'"$canonical_artifact_name"'","expired":false},{"name":"preview-render-pr-900-dddddddddddddddddddddddddddddddddddddddd-attempt-1","expired":false}]}]' \
  run_deploy_target_fixture multiple-canonical 0 \
    'Ignoring source run without exactly one canonical preview artifact.'
FAKE_FIXTURE_ARTIFACT_FILES=missing-metadata \
  run_deploy_target_fixture missing-metadata 1 \
    'Unexpected preview artifact contents'
FAKE_FIXTURE_ARTIFACT_FILES=missing-manifest \
  run_deploy_target_fixture missing-manifest 1 \
    'Unexpected preview artifact contents'
FAKE_FIXTURE_ARTIFACT_FILES=extra \
  run_deploy_target_fixture extra-artifact-file 1 \
    'Unexpected preview artifact contents'
FAKE_STALE_MERGE_PARENTS=true \
  run_deploy_target_fixture stale-merge-parents 0 \
    'Ignoring lifecycle event whose merge commit parents are stale or do not match the current base and head.'
FAKE_FIXTURE_METADATA_BASE_SHA=dddddddddddddddddddddddddddddddddddddddd \
  run_deploy_target_fixture base-mismatch 0 \
    'Ignoring render artifact bound to a stale or different pull-request base.'
FAKE_FIXTURE_METADATA_MERGE_SHA=eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee \
  run_deploy_target_fixture merge-mismatch 0 \
    'Ignoring render artifact bound to a stale or different pull-request merge.'
retry_nonce=01234567-0123-4123-8123-0123456789ab
retry_source_run_json="$(jq -c --arg nonce "$retry_nonce" '
  . + {event:"repository_dispatch",head_branch:"develop",
    display_title:("Preview retry " + $nonce + " pr-900-base-" + ("b" * 40) + "-head-" + .head_sha + "-merge-" + .head_sha)}
' <<<"$valid_workflow_run_json")"
for retry_image_case in advanced retargeted retargeted-wrong-ref unreadable; do
  retry_image_status=0
  case "$retry_image_case" in
    advanced) retry_image_message='Ignoring retry render whose base advanced during image resolution.' ;;
    retargeted) retry_image_message='Ignoring retry render whose PR was retargeted during image resolution.' ;;
    *)
      retry_image_status=1
      retry_image_message='refusing to select base images'
      ;;
  esac
  TEST_PR_IMAGE_BASE_SCENARIO="$retry_image_case" FAKE_FIXTURE_WORKFLOW_RUN_JSON="$retry_source_run_json" \
    FAKE_METADATA_EVENT=repository_dispatch FAKE_METADATA_ACTION=deploy FAKE_METADATA_RETRY_NONCE="$retry_nonce" \
    run_deploy_target_fixture "retry-image-$retry_image_case" "$retry_image_status" "$retry_image_message"
  retry_image_output="$TEMP_DIR/deploy-target-retry-image-$retry_image_case.output"
  if [[ "$retry_image_status" -eq 0 ]]; then
    grep -Fxq "stale_comparison_retry_nonce=$retry_nonce" "$retry_image_output"
    grep -Fxq 'action=none' "$retry_image_output"
  else
    test ! -s "$retry_image_output"
  fi
done
FAKE_FIXTURE_WORKFLOW_RUN_JSON="$retry_source_run_json" FAKE_METADATA_EVENT=repository_dispatch \
  FAKE_METADATA_ACTION=deploy FAKE_METADATA_RETRY_NONCE="$retry_nonce" TEST_PR_HEAD_SHA="$distinct_source_sha" \
  run_deploy_target_fixture retry-stale-head 0 'Ignoring stale lifecycle event for an earlier PR head.'
grep -Fxq 'action=none' "$TEMP_DIR/deploy-target-retry-stale-head.output"
grep -Fxq "stale_head_retry_nonce=${retry_nonce}" "$TEMP_DIR/deploy-target-retry-stale-head.output"

for closed_retry_case in exact wrong-number missing-number superseded; do
  closed_retry_number=900
  closed_retry_source=''
  closed_retry_message='Source render completed after PR closure; no preview activation is required.'
  closed_retry_output=$'action=none\nretire_identity=false\ncleanup_state=none'
  case "$closed_retry_case" in
    exact)
      closed_retry_output="stale_comparison_retry_nonce=$retry_nonce"$'\n'"$closed_retry_output"
      ;;
    wrong-number|missing-number)
      closed_retry_number=901
      [[ "$closed_retry_case" != missing-number ]] || closed_retry_number=null
      closed_retry_message='Ignoring retry render because the current PR identity is unavailable.'
      ;;
    superseded)
      closed_retry_source="$(jq -c '.run_attempt = 2' <<<"$retry_source_run_json")"
      ;;
  esac
  TEST_PR_STATE=closed TEST_PR_NUMBER="$closed_retry_number" TEST_PR_BASE_REF=main \
    TEST_PR_BASE_REF_UNAVAILABLE=true TEST_PR_MERGE_SHA=null TEST_PR_MERGEABLE=null \
    FAKE_FIXTURE_WORKFLOW_RUN_JSON="$retry_source_run_json" \
    FAKE_FIXTURE_REFRESHED_WORKFLOW_RUN_JSON="$closed_retry_source" \
    FAKE_METADATA_EVENT=repository_dispatch FAKE_METADATA_ACTION=deploy FAKE_METADATA_RETRY_NONCE="$retry_nonce" \
    run_deploy_target_fixture "retry-closed-$closed_retry_case" 0 "$closed_retry_message"
  closed_retry_result="$TEMP_DIR/deploy-target-retry-closed-$closed_retry_case"
  test "$(cat "$closed_retry_result.output")" = "$closed_retry_output"
  if grep -Fq '/git/ref/heads/main' "$closed_retry_result.gh.log"; then
    echo "closed retry unexpectedly queried the live main ref: $closed_retry_case" >&2
    exit 1
  fi
done

for retry_eligibility_case in priority removed malformed superseded missing number invalid newline; do
  case "$retry_eligibility_case" in
    priority)
      retry_labels='[{"name":"preview:priority"}]'
      expected_message='action=deploy'
      ;;
    malformed)
      retry_labels='{}'
      expected_message='Refusing hosted preview lifecycle action: PR label metadata is missing or malformed.'
      ;;
    missing|number|invalid|newline)
      retry_labels='[]'
      expected_message='Ignoring lifecycle event with an invalid current base ref.'
      ;;
    *)
      retry_labels='[]'
      expected_message='Refusing hosted preview lifecycle action: PR is not preview-eligible.'
      ;;
  esac
  refreshed_retry_source=''
  if [[ "$retry_eligibility_case" == superseded ]]; then
    refreshed_retry_source="$(jq -c '.run_attempt = 2' <<<"$retry_source_run_json")"
  fi
  retry_base_ref=feature/stack
  retry_base_unavailable=false
  case "$retry_eligibility_case" in
    removed|superseded) retry_base_ref=feature+parent; retry_base_unavailable=true ;;
    invalid) retry_base_ref=feature..parent; retry_base_unavailable=true ;;
    newline) retry_base_ref=$'feature+parent\n'; retry_base_unavailable=true ;;
    missing|number) retry_base_unavailable=true ;;
  esac
  TEST_PR_BASE_REF="$retry_base_ref" TEST_PR_BASE_REF_UNAVAILABLE="$retry_base_unavailable" \
    TEST_PR_INVALID_BASE_REF="$retry_eligibility_case" \
    FAKE_FIXTURE_PR_LABELS_JSON="$retry_labels" \
    FAKE_FIXTURE_WORKFLOW_RUN_JSON="$retry_source_run_json" \
    FAKE_FIXTURE_REFRESHED_WORKFLOW_RUN_JSON="$refreshed_retry_source" \
    FAKE_METADATA_EVENT=repository_dispatch FAKE_METADATA_ACTION=deploy FAKE_METADATA_RETRY_NONCE="$retry_nonce" \
    FAKE_METADATA_IMAGE_TAG="pr-merge-cccccccccccccccccccccccccccccccccccccccc" \
    run_deploy_target_fixture "retry-eligibility-$retry_eligibility_case" 0 "$expected_message"
  retry_eligibility_output="$TEMP_DIR/deploy-target-retry-eligibility-$retry_eligibility_case.output"
  if [[ "$retry_base_unavailable" == true ]] &&
    grep -Fq '/git/ref/heads/' "${retry_eligibility_output%.output}.gh.log"; then
    echo "Ineligible retry performed a deployment-only ref lookup" >&2
    exit 1
  fi
  if [[ "$retry_eligibility_case" == removed ]]; then
    grep -Fxq 'action=none' "$retry_eligibility_output"
    grep -Fxq "ineligible_retry_nonce=$retry_nonce" "$retry_eligibility_output"
  else
    test -z "$(sed -n '/^ineligible_retry_nonce=/p' "$retry_eligibility_output")"
    if [[ "$retry_eligibility_case" != priority ]]; then
      grep -Fxq 'action=none' "$retry_eligibility_output"
    fi
  fi
done

retry_old_base=dddddddddddddddddddddddddddddddddddddddd
retry_old_merge=eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee
for comparison_case in base merge pending-merge stale-parents; do
  artifact_base=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb
  artifact_merge="$retry_old_merge"
  if [[ "$comparison_case" == base ]]; then
    artifact_base="$retry_old_base"
    artifact_merge=cccccccccccccccccccccccccccccccccccccccc
  fi
  retry_old_comparison_run_json="$(jq -c --arg base "$artifact_base" --arg merge "$artifact_merge" '
    .display_title |= sub("-base-[0-9a-f]{40}"; "-base-" + $base)
      | .display_title |= sub("-merge-[0-9a-f]{40}"; "-merge-" + $merge)
  ' <<<"$retry_source_run_json")"
  case "$comparison_case" in
    base)
      expected_message='Ignoring retry render bound to a stale or different pull-request base.'
      ;;
    merge)
      expected_message="Ignoring render artifact bound to a stale or different pull-request ${comparison_case}."
      ;;
    pending-merge)
      expected_message='Ignoring lifecycle event because pull-request mergeability is unavailable.'
      ;;
    stale-parents)
      expected_message='Ignoring lifecycle event whose merge commit parents are stale or do not match the current base and head.'
      ;;
  esac
  mergeable_state=clean
  stale_parents=false
  if [[ "$comparison_case" == pending-merge ]]; then mergeable_state=unknown; fi
  if [[ "$comparison_case" == stale-parents ]]; then stale_parents=true; fi
  FAKE_FIXTURE_WORKFLOW_RUN_JSON="$retry_old_comparison_run_json" FAKE_METADATA_EVENT=repository_dispatch \
    FAKE_METADATA_ACTION=deploy FAKE_METADATA_RETRY_NONCE="$retry_nonce" \
    FAKE_FIXTURE_METADATA_BASE_SHA="$artifact_base" FAKE_FIXTURE_METADATA_MERGE_SHA="$artifact_merge" \
    TEST_PR_BASE_SHA=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb \
    TEST_PR_MERGEABLE_STATE="$mergeable_state" FAKE_STALE_MERGE_PARENTS="$stale_parents" \
    run_deploy_target_fixture "retry-comparison-${comparison_case}" 0 "$expected_message"
  comparison_output="$TEMP_DIR/deploy-target-retry-comparison-${comparison_case}.output"
  grep -Fxq 'action=none' "$comparison_output"
  if [[ "$comparison_case" == base || "$comparison_case" == merge ]]; then
    grep -Fxq "stale_comparison_retry_nonce=${retry_nonce}" "$comparison_output"
  else
    test "$(cat "$comparison_output")" = $'action=none\nretire_identity=false\ncleanup_state=none'
  fi
done

FAKE_FIXTURE_WORKFLOW_RUN_JSON="$retry_source_run_json" FAKE_METADATA_EVENT=repository_dispatch \
  FAKE_METADATA_ACTION=deploy FAKE_METADATA_RETRY_NONCE="$retry_nonce" FAKE_FIXTURE_METADATA_SOURCE_ATTEMPT=2 \
  TEST_PR_HEAD_SHA="$distinct_source_sha" \
  run_deploy_target_fixture retry-unbound-stale-head 0 'Ignoring render metadata not bound to the current source attempt.'
test "$(cat "$TEMP_DIR/deploy-target-retry-unbound-stale-head.output")" = $'action=none\nretire_identity=false\ncleanup_state=none'
FAKE_FIXTURE_PR_LABELS_JSON='{}' \
  run_deploy_target_fixture malformed-labels 0 \
    'Refusing hosted preview lifecycle action: PR label metadata is missing or malformed.'
TEST_PR_MERGEABLE_STATE=unknown \
  run_deploy_target_fixture unknown-mergeability 0 \
    'Ignoring lifecycle event because pull-request mergeability is unavailable.'
TEST_PR_MERGEABLE=false TEST_PR_MERGEABLE_STATE=dirty \
  run_deploy_target_fixture explicit-conflict 0 \
    'Ignoring lifecycle event because the current pull request is conflicting.'
TEST_PR_MERGEABLE='"true"' \
  run_deploy_target_fixture nonboolean-mergeability 0 \
    'Ignoring lifecycle event because pull-request mergeability is unavailable.'
TEST_PR_MERGEABLE=true TEST_PR_MERGEABLE_STATE=true \
  run_deploy_target_fixture nonstring-mergeability-state 0 \
    'Ignoring lifecycle event because pull-request mergeability is unavailable.'
FAKE_FIXTURE_WORKFLOW_RUN_JSON='{"conclusion":"success","head_sha":"cccccccccccccccccccccccccccccccccccccccc","path":".github/workflows/preview.yml","event":"push","repository":{"full_name":"example/FireMUD"}}' \
  run_deploy_target_fixture unsupported-event 0 \
    'Ignoring source run with unsupported event push.'
unset FAKE_FIXTURE_ARTIFACTS_JSON FAKE_FIXTURE_ARTIFACT_FILES \
  FAKE_FIXTURE_METADATA_BASE_SHA FAKE_FIXTURE_METADATA_MERGE_SHA \
  FAKE_FIXTURE_PR_LABELS_JSON FAKE_FIXTURE_WORKFLOW_RUN_JSON FAKE_STALE_MERGE_PARENTS
unset TEST_PR_MERGEABLE TEST_PR_MERGEABLE_STATE

run_target_without_pull_request_metadata() {
  local scenario="$1"
  local workflow_run_json="$2"
  local callback_attempt="${3:-}"
  local expected_api_calls="${4:-1}"
  local output="$TEMP_DIR/target-${scenario}.output"
  local gh_log="$TEMP_DIR/target-${scenario}.gh.log"

  : >"$output"
  : >"$gh_log"
  (
    cd "$ROOT_DIR"
    PATH="$TEMP_DIR/bin:$PATH" \
      GH_TOKEN=fake \
      GITHUB_REPOSITORY=example/FireMUD \
      EVENT_NAME=workflow_run \
      EVENT_ACTION=completed \
      WORKFLOW_RUN_ID=42 \
      WORKFLOW_RUN_ATTEMPT="$callback_attempt" \
      DEFAULT_BRANCH=develop \
      WORKFLOW_RUN_HEAD_SHA=cccccccccccccccccccccccccccccccccccccccc \
      EVENT_PR_NUMBER='' \
      EVENT_HEAD_SHA='' \
      INPUT_PR_NUMBER='' \
      INPUT_HEAD_SHA='' \
      INPUT_ACTION='' \
      FAKE_WORKFLOW_RUN_JSON="$workflow_run_json" \
      SOURCE_GH_LOG="$gh_log" \
      GITHUB_OUTPUT="$output" \
      bash "$TEMP_DIR/target.sh"
  )
  test "$(cat "$output")" = $'action=none\nretire_identity=false\ncleanup_state=none'
  test "$(wc -l < "$gh_log")" = "$expected_api_calls"
  test "$(head -n 1 "$gh_log")" = 'api repos/example/FireMUD/actions/runs/42'
}

run_target_without_pull_request_metadata \
  missing \
  '{"conclusion":"success","head_sha":"cccccccccccccccccccccccccccccccccccccccc","path":".github/workflows/preview.yml","event":"pull_request","repository":{"full_name":"example/FireMUD"}}'
run_target_without_pull_request_metadata \
  empty \
  '{"conclusion":"success","head_sha":"cccccccccccccccccccccccccccccccccccccccc","path":".github/workflows/preview.yml","event":"pull_request","repository":{"full_name":"example/FireMUD"},"pull_requests":[]}'

# An old completion callback must never validate artifacts from a newer retry attempt.
retry_workflow_run='{"id":42,"status":"completed","conclusion":"success","run_attempt":2,"display_title":"Preview retry 12345678-1234-4234-8234-123456789abc pr-900-base-bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-head-cccccccccccccccccccccccccccccccccccccccc-merge-dddddddddddddddddddddddddddddddddddddddd","head_sha":"cccccccccccccccccccccccccccccccccccccccc","head_branch":"develop","path":".github/workflows/preview.yml@refs/heads/develop","event":"repository_dispatch","repository":{"full_name":"example/FireMUD"}}'
run_target_without_pull_request_metadata retry-stale-callback "$retry_workflow_run" 1
run_target_without_pull_request_metadata retry-malformed-callback "$retry_workflow_run" 02
run_target_without_pull_request_metadata retry-exact-callback "$retry_workflow_run" 2 2
test "$(sed -n '2p' "$TEMP_DIR/target-retry-exact-callback.gh.log")" = \
  'api --paginate --slurp repos/example/FireMUD/actions/runs/42/artifacts?per_page=100'

# Source validation is integrated into the target step. Reject invalid source
# identity before downloading any artifact or considering a privileged action.
run_invalid_source_field() {
  local scenario="$1"
  local source_json="$2"
  local expected_diagnostic="$3"
  local output="$TEMP_DIR/source-${scenario}.output"
  local stderr="$TEMP_DIR/source-${scenario}.stderr"
  local gh_log="$TEMP_DIR/source-${scenario}.gh.log"

  : >"$output"
  : >"$gh_log"
  if (
    cd "$ROOT_DIR"
    PATH="$TEMP_DIR/bin:$PATH" \
      GH_TOKEN=fake \
      GITHUB_REPOSITORY=example/FireMUD \
      EVENT_NAME=workflow_run \
      WORKFLOW_RUN_ID=42 \
      WORKFLOW_RUN_HEAD_SHA=cccccccccccccccccccccccccccccccccccccccc \
      FAKE_WORKFLOW_RUN_JSON="$source_json" \
      SOURCE_GH_LOG="$gh_log" \
      GITHUB_OUTPUT="$output" \
      bash "$TEMP_DIR/target.sh"
  ) 2>"$stderr"; then
    echo "trusted target accepted an invalid source ${scenario}" >&2
    exit 1
  fi
  grep -Fxq "$expected_diagnostic" "$stderr"
  test ! -s "$output"
  test "$(cat "$gh_log")" = 'api repos/example/FireMUD/actions/runs/42'
}

run_invalid_source_field \
  conclusion \
  '{"conclusion":"failure","head_sha":"cccccccccccccccccccccccccccccccccccccccc","path":".github/workflows/preview.yml","event":"pull_request","repository":{"full_name":"example/FireMUD"}}' \
  '::error title=Unexpected source run conclusion::Expected success; actual failure.'
run_invalid_source_field \
  head \
  '{"conclusion":"success","head_sha":"dddddddddddddddddddddddddddddddddddddddd","path":".github/workflows/preview.yml","event":"pull_request","repository":{"full_name":"example/FireMUD"}}' \
  '::error title=Unexpected source run head::Expected cccccccccccccccccccccccccccccccccccccccc; actual dddddddddddddddddddddddddddddddddddddddd.'
run_invalid_source_field \
  path \
  '{"conclusion":"success","head_sha":"cccccccccccccccccccccccccccccccccccccccc","path":".github/workflows/other.yml","event":"pull_request","repository":{"full_name":"example/FireMUD"}}' \
  '::error title=Unexpected source run path::Expected .github/workflows/preview.yml; actual .github/workflows/other.yml.'
run_invalid_source_field \
  dispatch-qualified-path \
  '{"conclusion":"success","head_sha":"cccccccccccccccccccccccccccccccccccccccc","path":".github/workflows/preview.yml@refs/pull/7/merge","event":"repository_dispatch","repository":{"full_name":"example/FireMUD"}}' \
  '::error title=Unexpected source run path::Expected .github/workflows/preview.yml; actual .github/workflows/preview.yml@refs/pull/7/merge.'
run_invalid_source_field \
  repository \
  '{"conclusion":"success","head_sha":"cccccccccccccccccccccccccccccccccccccccc","path":".github/workflows/preview.yml","event":"pull_request","repository":{"full_name":"fork/FireMUD"}}' \
  '::error title=Unexpected source run repository::Expected example/FireMUD; actual fork/FireMUD.'

target_python_log="$TEMP_DIR/closed-target-python.log"
closed_target_bin="$TEMP_DIR/closed-target-bin"
mkdir -p "$closed_target_bin"
cat >"$closed_target_bin/python3" <<SH
#!/usr/bin/env bash
printf 'unexpected label parser invocation\n' >>"$target_python_log"
printf 'labels_valid=true\npriority=false\n'
SH
chmod +x "$closed_target_bin/python3"

run_closed_target_fixture() {
  local scenario="$1"
  local state="$2"
  local head_repository="$3"
  local base_ref="$4"
  local current_head_sha="$5"
  local event_head_sha="$6"
  local expected_status="$7"
  local output="$TEMP_DIR/closed-target-${scenario}.output"
  local error="$TEMP_DIR/closed-target-${scenario}.error"
  local status

  : >"$output"
  set +e
  (
    cd "$ROOT_DIR"
    env \
      PATH="$closed_target_bin:$TEMP_DIR/bin:$PATH" \
      GH_TOKEN=fake \
      GITHUB_REPOSITORY=example/FireMUD \
      EVENT_NAME=pull_request_target \
      EVENT_ACTION=closed \
      WORKFLOW_RUN_ID='' \
      WORKFLOW_RUN_HEAD_SHA='' \
      EVENT_PR_NUMBER=900 \
      EVENT_HEAD_SHA="$event_head_sha" \
      TEST_PR_LABELS_JSON='{}' \
      INPUT_PR_NUMBER='' \
      INPUT_HEAD_SHA='' \
      INPUT_ACTION='' \
      TEST_PR_STATE="$state" \
      TEST_PR_HEAD_REPOSITORY="$head_repository" \
      TEST_PR_BASE_REF="$base_ref" \
      TEST_PR_HEAD_SHA="$current_head_sha" \
      GITHUB_OUTPUT="$output" \
      bash "$TEMP_DIR/target.sh"
  ) >"$TEMP_DIR/closed-target-${scenario}.stdout" 2>"$error"
  status=$?
  set -e

  [[ "$status" -eq "$expected_status" ]]
}

closed_head=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
run_closed_target_fixture accepted closed example/FireMUD develop \
  "$closed_head" "$closed_head" 0
test ! -s "$target_python_log"
test "$(cat "$TEMP_DIR/closed-target-accepted.output")" = "$(cat <<EOF
action=destroy
v2_schema_migration_change=false
pr_number=900
base_sha=
head_sha=${closed_head}
merge_sha=cccccccccccccccccccccccccccccccccccccccc
image_tag=${closed_head}
namespace=pr-900
hostname=pr-900.preview.firedevops.net
render_run_id=
artifact_id=
retire_identity=true
cleanup_state=closed
EOF
)"
run_closed_target_fixture open-state open example/FireMUD develop \
  "$closed_head" "$closed_head" 0
test "$(cat "$TEMP_DIR/closed-target-open-state.output")" = $'action=none\nretire_identity=false\ncleanup_state=none'
grep -Fxq '::notice::Ignoring closed pull request because it has been reopened.' \
  "$TEMP_DIR/closed-target-open-state.stdout"
run_closed_target_fixture fork closed attacker/Fork develop \
  "$closed_head" "$closed_head" 0
test "$(cat "$TEMP_DIR/closed-target-fork.output")" = $'action=none\nretire_identity=false\ncleanup_state=none'
uppercase_head=AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA
run_closed_target_fixture uppercase-head closed example/FireMUD develop \
  "$uppercase_head" "$uppercase_head" 0
grep -Fxq "head_sha=${closed_head}" "$TEMP_DIR/closed-target-uppercase-head.output"
grep -Fxq "image_tag=${closed_head}" "$TEMP_DIR/closed-target-uppercase-head.output"
run_closed_target_fixture invalid-head closed example/FireMUD develop \
  not-a-sha not-a-sha 0
test "$(cat "$TEMP_DIR/closed-target-invalid-head.output")" = $'action=none\nretire_identity=false\ncleanup_state=none'
run_closed_target_fixture unsupported-base closed example/FireMUD feature \
  "$closed_head" "$closed_head" 0
grep -Fxq 'action=destroy' "$TEMP_DIR/closed-target-unsupported-base.output"
grep -Fxq 'base_sha=' "$TEMP_DIR/closed-target-unsupported-base.output"
grep -Fxq 'cleanup_state=closed' "$TEMP_DIR/closed-target-unsupported-base.output"
run_closed_target_fixture stale-head closed example/FireMUD develop \
  "$closed_head" bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb 0
test "$(cat "$TEMP_DIR/closed-target-stale-head.output")" = $'action=none\nretire_identity=false\ncleanup_state=none'
grep -Fxq '::notice::Ignoring stale lifecycle event for an earlier PR head.' \
  "$TEMP_DIR/closed-target-stale-head.stdout"

echo 'hosted identity controller workflow contract passed'
