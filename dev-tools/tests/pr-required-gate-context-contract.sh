#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
ACTION="$ROOT_DIR/.github/actions/preserve-required-gate/action.yml"
ASSESS_SCRIPT="$ROOT_DIR/.github/actions/preserve-required-gate/assess-required-gate.sh"

[[ -f "$ACTION" ]] || {
  echo "required-gate preservation composite action is missing: $ACTION" >&2
  exit 1
}
[[ -f "$ASSESS_SCRIPT" ]] || {
  echo "required-gate preservation assessment script is missing: $ASSESS_SCRIPT" >&2
  exit 1
}
# shellcheck disable=SC2016 # Assert literal composite action runtime path.
grep -Fxq '      run: bash "$GITHUB_ACTION_PATH/assess-required-gate.sh"' "$ACTION" || {
  echo "required-gate action must invoke its checked-in assessment script" >&2
  exit 1
}
grep -Fq 'using: composite' "$ACTION" || {
  echo "required-gate preservation must be a composite action" >&2
  exit 1
}
grep -Fq '  gate-name:' "$ACTION" || {
  echo "required-gate preservation action must expose a gate-name input" >&2
  exit 1
}
if grep -Fq 'allow-pending' "$ACTION" || grep -Fq 'ALLOW_PENDING' "$ASSESS_SCRIPT"; then
  echo "required-gate preservation must not expose a pending-predecessor success override" >&2
  exit 1
fi

assert_required_input_declaration() {
  local action_path="$1"
  local input_name="$2"
  local input_block

  input_block="$(awk -v expected_input="$input_name" '
    /^inputs:$/ {
      in_inputs = 1
      next
    }
    in_inputs && /^[^[:space:]][A-Za-z0-9_-]*:/ {
      exit
    }
    in_inputs && $0 == "  " expected_input ":" {
      capture = 1
      print
      next
    }
    capture && /^ ? ?[A-Za-z0-9_-]+:/ {
      exit
    }
    capture {
      print
    }
  ' "$action_path")"
  if [[ -z "$input_block" ]] ||
    ! grep -Fxq "  ${input_name}:" <<<"$input_block" ||
    ! grep -Fxq '    required: true' <<<"$input_block"; then
    echo "required-gate preservation action must declare ${input_name} as a required input" >&2
    exit 1
  fi
}

for input_name in workflow-name workflow-file workflow-path; do
  assert_required_input_declaration "$ACTION" "$input_name"
done
# Keep a required declaration outside the inputs mapping from satisfying the
# final input's block-local requirement.
malformed_action="$(mktemp)"
sed \
  -e '/^  workflow-path:/,/^runs:/ s/^    required: true$/    required: false/' \
  -e '/^runs:/a\
    required: true' \
  "$ACTION" >"$malformed_action"
malformed_input_status=0
if (assert_required_input_declaration "$malformed_action" workflow-path) >/dev/null 2>&1; then
  malformed_input_status=0
else
  malformed_input_status=$?
fi
rm -f "$malformed_action"
if [[ "$malformed_input_status" -eq 0 ]]; then
  echo "required-gate preservation action accepted a required declaration outside its inputs block" >&2
  exit 1
fi
# shellcheck disable=SC2016 # Assert literal action input interpolation syntax.
if ! grep -Fq 'GH_TOKEN: ${{ github.token }}' "$ACTION" ||
  ! grep -Fq 'BASE_SHA: ${{ github.event.pull_request.base.sha }}' "$ACTION" ||
  ! grep -Fq 'HEAD_SHA: ${{ github.event.pull_request.head.sha }}' "$ACTION" ||
  ! grep -Fq 'REQUIRED_GATE_NAME: ${{ inputs.gate-name }}' "$ACTION" ||
  ! grep -Fq 'PR_NUMBER: ${{ github.event.pull_request.number }}' "$ACTION" ||
  ! grep -Fq 'EXPECTED_WORKFLOW_NAME: ${{ inputs.workflow-name }}' "$ACTION" ||
  ! grep -Fq 'EXPECTED_WORKFLOW_FILE: ${{ inputs.workflow-file }}' "$ACTION" ||
  ! grep -Fq 'EXPECTED_WORKFLOW_PATH: ${{ inputs.workflow-path }}' "$ACTION" ||
  grep -Fq 'EXPECTED_JOB_ID' "$ACTION"; then
  echo "required-gate action must retain caller, head, gate, and workflow identity inputs without local job identity" >&2
  exit 1
fi

python3 - "$ROOT_DIR/.github/workflows/ci.yml" <<'PY_LANE'
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import yaml

workflow = yaml.safe_load(Path(sys.argv[1]).read_text())
step = next(step for step in workflow["jobs"]["validation-gate"]["steps"] if step["name"] == "Explain validation lane")
assert step["env"]["FIREMUD_METADATA_ONLY"] == "${{ github.event_name == 'pull_request' && github.event.action == 'edited' && github.event.changes.base.ref == null }}"
with tempfile.TemporaryDirectory(prefix="firemud-ci-lane-") as directory:
    for value, heading in [("true", "## Metadata-only PR edit"), ("false", "## Source validation")]:
        summary = Path(directory) / f"summary-{value}.md"
        environment = dict(os.environ, FIREMUD_METADATA_ONLY=value, GITHUB_STEP_SUMMARY=str(summary))
        subprocess.run(["bash", "-e", "-c", step["run"]], check=True, env=environment)
        text = summary.read_text()
        assert text.startswith(heading + "\n"), text
        assert "qualified source validation" in text if value == "true" else "applicable source checks" in text
PY_LANE

while IFS='|' read -r workflow gate_job_id gate workflow_name workflow_file workflow_path; do
  [[ -n "$workflow" ]] || continue
  path="$ROOT_DIR/.github/workflows/$workflow"
  [[ -f "$path" ]] || {
    echo "required-gate caller workflow is missing: $path" >&2
    exit 1
  }
  expected_run_name="run-name: ${workflow_name} \${{ github.event_name == 'pull_request' && format('pr-{0} base-{1} head-{2}', github.event.pull_request.number, github.event.pull_request.base.sha, github.event.pull_request.head.sha) || github.ref_name }}"
  grep -Fxq "$expected_run_name" "$path" || {
    echo "$workflow must publish its canonical pull-request run title" >&2
    exit 1
  }
  gate_block="$(awk -v expected_job_id="$gate_job_id" '
    /^  [A-Za-z0-9_-]+:$/ {
      if (capture) {
        exit
      }
      capture = ($0 == "  " expected_job_id ":")
    }
    capture {
      print
    }
  ' "$path")"
  [[ -n "$gate_block" ]] || {
    echo "$workflow must contain required gate job ID $gate_job_id" >&2
    exit 1
  }
  if grep -Fq 'allow-pending:' <<<"$gate_block"; then
    echo "$workflow must retain fail-closed required-gate polling" >&2
    exit 1
  fi
  if ! grep -Fxq "    name: $gate" <<<"$gate_block"; then
    echo "$workflow must always emit the required $gate context" >&2
    exit 1
  fi
  if ! grep -Fq "Preserve successful required gate on metadata-only edit" <<<"$gate_block"; then
    echo "$workflow must preserve the required $gate context on metadata-only edits" >&2
    exit 1
  fi
  grep -Fq 'uses: ./.github/actions/preserve-required-gate' <<<"$gate_block" || {
    echo "$workflow must call the shared required-gate action" >&2
    exit 1
  }
  grep -Fxq "          gate-name: $gate" <<<"$gate_block" || {
    echo "$workflow must pass its required gate name to the shared action" >&2
    exit 1
  }
  grep -Fxq "          workflow-name: $workflow_name" <<<"$gate_block" || {
    echo "$workflow must pass its exact workflow name to the shared action" >&2
    exit 1
  }
  grep -Fxq "          workflow-file: $workflow_file" <<<"$gate_block" || {
    echo "$workflow must pass its workflow filename to the shared action" >&2
    exit 1
  }
  grep -Fxq "          workflow-path: $workflow_path" <<<"$gate_block" || {
    echo "$workflow must pass its exact workflow path to the shared action" >&2
    exit 1
  }
  preserve_block="$(awk '
    /^      - name: Preserve successful required gate on metadata-only edit$/ {
      if (found) exit
      found=1
      capture=1
    }
    capture {
      if (/^      - / && $0 != "      - name: Preserve successful required gate on metadata-only edit") exit
      print
    }
  ' <<<"$gate_block")"
  if [[ "$workflow" == "smoke.yml" ]]; then
    # shellcheck disable=SC2016 # Assert literal smoke classification output syntax.
    expected_preserve_condition="        if: \${{ steps.smoke_gate_context.outputs.required != 'true' }}"
  else
    # shellcheck disable=SC2016 # Assert literal metadata-only pull request syntax.
    expected_preserve_condition="        if: \${{ github.event_name == 'pull_request' && github.event.action == 'edited' && github.event.changes.base.ref == null }}"
    if [[ "$workflow" == "codeql.yml" ]]; then
      # CodeQL is pull-request-only at this gate, so its condition omits the redundant event-name check.
      expected_preserve_condition="        if: \${{ github.event.action == 'edited' && github.event.changes.base.ref == null }}"
    fi
  fi
  grep -Fq "$expected_preserve_condition" <<<"$preserve_block" || {
    echo "$workflow $gate preservation must retain its metadata-only condition" >&2
    exit 1
  }
  if grep -Fq 'allow-pending:' <<<"$preserve_block"; then
    echo "$workflow must retain fail-closed required-gate polling" >&2
    exit 1
  fi
  checkout_block="$(awk '
    /^      - name: Check out required-gate action$/ {
      if (found) exit
      found=1
      capture=1
    }
    capture {
      if (/^      - / && $0 != "      - name: Check out required-gate action") exit
      print
    }
  ' <<<"$gate_block")"
  # shellcheck disable=SC2016 # Assert literal trusted pull request base expression.
  grep -Fq '          ref: ${{ github.event.pull_request.base.sha }}' <<<"$checkout_block" || {
    echo "$workflow $gate must load the shared action from the trusted pull request base SHA" >&2
    exit 1
  }
  # shellcheck disable=SC2016 # Assert literal polling syntax is absent from gate callers.
  if grep -Fq 'gh api' <<<"$gate_block" ||
    grep -Eq 'for[[:space:]]+(attempt|poll_attempt|retry_attempt)[[:space:]]+in|while[[:space:]]+.*(attempt|poll|retry)' <<<"$gate_block"; then
    echo "$workflow must delegate required-gate polling to the shared action" >&2
    exit 1
  fi

  first_step="$(awk '/^    steps:$/ {in_steps=1; next} in_steps && /^      - / {print; exit}' <<<"$gate_block")"
  [[ "$first_step" == '      - name: Harden runner' ]] || {
    echo "$workflow $gate must harden the runner as its unconditional first step" >&2
    exit 1
  }
  harden_block="$(awk '/^      - name: Harden runner$/{in_harden=1} in_harden{if (/^      - / && $0 != "      - name: Harden runner") exit; print}' <<<"$gate_block")"
  harden_action_pattern='^        uses: step-security/harden-runner@[0-9a-f]{40}([[:blank:]]+#.*)?[[:blank:]]*$'
  fixture_sha=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
  for annotation in '' ' # v2.19.3' ' # verified upstream ref'; do
    fixture_uses="        uses: step-security/harden-runner@${fixture_sha}${annotation}"
    grep -Eq "$harden_action_pattern" <<<"$fixture_uses" || {
      echo "required-gate hardening pin rejected a valid immutable SHA annotation form" >&2
      exit 1
    }
  done
  for invalid_uses in \
    "        uses: actions/harden-runner@${fixture_sha}" \
    '        uses: step-security/harden-runner@v2' \
    "        uses: step-security/harden-runner@${fixture_sha%?}"; do
    if grep -Eq "$harden_action_pattern" <<<"$invalid_uses"; then
      echo "required-gate hardening pin accepted an invalid action reference: $invalid_uses" >&2
      exit 1
    fi
  done
  if grep -Fq '        if:' <<<"$harden_block" ||
    ! grep -Eq "$harden_action_pattern" <<<"$harden_block" ||
    ! grep -Fq '          egress-policy: audit' <<<"$harden_block"; then
    echo "$workflow $gate hardening must remain unconditional and retain its pinned audit configuration" >&2
    exit 1
  fi
  grep -Fq '      checks: read' <<<"$gate_block" || {
    echo "$workflow $gate caller must retain checks: read" >&2
    exit 1
  }
  grep -Fq '      actions: read' <<<"$gate_block" || {
    echo "$workflow $gate caller must retain actions: read for job-step classification" >&2
    exit 1
  }
  grep -Fq '      contents: read' <<<"$gate_block" || {
    echo "$workflow $gate caller must retain contents: read" >&2
    exit 1
  }
  python3 - "$path" "$gate_job_id" "$workflow" "$gate" "$workflow_name" <<'PY'
from pathlib import Path
import sys

import yaml


expected_job_if = {
    "validation-gate": "${{ always() }}",
    "security-gate": "${{ always() }}",
    "license-gate": "${{ always() }}",
    "smoke-gate": "${{ always() && github.event_name == 'pull_request' }}",
    "codeql-gate": "${{ always() && github.event_name == 'pull_request' }}",
}
result_step_names = {
    "validation-gate": "Enforce validation success",
    "security-gate": "Enforce security success",
    "license-gate": "Verify ORT results",
    "smoke-gate": "Classify smoke gate execution",
    "codeql-gate": "Enforce successful CodeQL analysis",
}
change_job_names = {
    "ci.yml": "Detect CI-Relevant Changes",
    "security.yml": "Detect Security-Relevant Changes",
    "license-scan.yml": "Detect License-Relevant Changes",
    "smoke.yml": "Detect Smoke-Relevant Changes",
    "codeql.yml": "Detect CodeQL-Relevant Changes",
}

path = Path(sys.argv[1])
job_id = sys.argv[2]
workflow = sys.argv[3]
gate = sys.argv[4]
expected_workflow_name = sys.argv[5]
try:
    data = yaml.load(path.read_text(encoding="utf-8"), Loader=yaml.BaseLoader)
    job = data["jobs"][job_id]
except (KeyError, TypeError, yaml.YAMLError) as exc:
    raise SystemExit(f"{workflow} must contain a structured {gate} job: {exc}") from exc

if not isinstance(job, dict):
    raise SystemExit(f"{workflow} {gate} job must be a mapping")
if data.get("name") != expected_workflow_name:
    raise SystemExit(
        f"{workflow} must declare the caller-supplied workflow name {expected_workflow_name!r}; "
        f"found {data.get('name')!r}"
    )
if data.get("jobs", {}).get("changes", {}).get("name") != change_job_names[workflow]:
    raise SystemExit(
        f"{workflow} changes job name must match the selector's expected "
        f"{change_job_names[workflow]!r} pattern"
    )
if job_id not in expected_job_if or job_id not in result_step_names:
    raise SystemExit(
        f"{workflow} {gate}: unknown gate job ID {job_id!r}; "
        "add it to expected_job_if and result_step_names"
    )

preserve_steps = [step for step in job["steps"] if step.get("name") == "Preserve successful required gate on metadata-only edit"]
deferred_steps = [step for step in job["steps"] if step.get("name") == "Report dependency-deferred required gate"]
if len(preserve_steps) != 1 or preserve_steps[0].get("id") != "preserved_gate":
    raise SystemExit(f"{workflow} must bind the preservation output")
if "assessment-mode" in preserve_steps[0].get("with", {}):
    raise SystemExit(f"{workflow} must use canonical assessment without a mode opt-in")
if len(deferred_steps) != 1 or deferred_steps[0].get("if") != preserve_steps[0]["if"].replace("${{ ", "${{ !cancelled() && ", 1):
    raise SystemExit(f"{workflow} must guard every metadata assessment and publication outcome")
if "exit 1" not in deferred_steps[0].get("run", ""):
    raise SystemExit(f"{workflow} must fail distinctly for unacknowledged dependency deferral")

if job.get("if") != expected_job_if[job_id]:
    raise SystemExit(
        f"{workflow} {gate} must retain its exact job if condition: "
        f"{expected_job_if[job_id]!r}"
    )

needs = job.get("needs")
if isinstance(needs, str):
    dependencies = [needs]
elif isinstance(needs, list):
    dependencies = needs
else:
    raise SystemExit(f"{workflow} {gate} must define needs as a scalar or list")
if "changes" not in dependencies:
    raise SystemExit(f"{workflow} {gate} must depend on the changes job")

steps = job.get("steps")
if not isinstance(steps, list):
    raise SystemExit(f"{workflow} {gate} must define steps as a list")
result_steps = [
    step
    for step in steps
    if isinstance(step, dict) and step.get("name") == result_step_names[job_id]
]
if len(result_steps) != 1:
    raise SystemExit(
        f"{workflow} {gate} must contain exactly one {result_step_names[job_id]!r} step"
    )
result_env = result_steps[0].get("env")
if not isinstance(result_env, dict) or result_env.get("CHANGES_RESULT") != "${{ needs.changes.result }}":
    raise SystemExit(
        f"{workflow} {gate} must read needs.changes.result through the exact "
        f"{result_step_names[job_id]!r} CHANGES_RESULT field"
    )
PY

  group_line=$(grep -m1 '^  group:' "$path" || true)
  if [[ "$workflow" == "ci.yml" || "$workflow" == "security.yml" || "$workflow" == "smoke.yml" ]]; then
    if [[ "$group_line" != *"format('metadata-{0}', github.run_id) || 'required' }}"* ]]; then
      echo "$workflow concurrency group must give every metadata-only run a unique namespace" >&2
      exit 1
    fi
  elif [[ "$group_line" != *"&& 'metadata' || 'required' }}"* ]]; then
    echo "$workflow concurrency group must separate metadata and required PR runs" >&2
    exit 1
  fi
  if [[ "$group_line" != *"github.event.pull_request.number"* ]]; then
    echo "$workflow concurrency group must remain scoped to the PR number" >&2
    exit 1
  fi
  if ! grep -Fq '  cancel-in-progress: true' "$path"; then
    echo "$workflow must cancel only within its metadata/required concurrency namespace" >&2
    exit 1
  fi
  if grep -Fq "cancel-in-progress: \${{ github.event_name != 'pull_request' || github.event.action != 'edited'" "$path"; then
    echo "$workflow still uses shared-group conditional cancellation that can race required contexts" >&2
    exit 1
  fi
done <<'EOF'
ci.yml|validation-gate|Validation Gate|CI — Validation|ci.yml|.github/workflows/ci.yml
security.yml|security-gate|Security Gate|Security Gate|security.yml|.github/workflows/security.yml
license-scan.yml|license-gate|License Gate|License Gate|license-scan.yml|.github/workflows/license-scan.yml
smoke.yml|smoke-gate|Smoke Gate|PR Smoke Gate|smoke.yml|.github/workflows/smoke.yml
codeql.yml|codeql-gate|CodeQL Gate|CodeQL Analysis|codeql.yml|.github/workflows/codeql.yml
EOF

# Model two rapid metadata edits against the unchanged head. Each lightweight
# run gets an independent namespace, while the required gate contexts remain
# the sole authoritative checks and optional summaries cannot leave cancelled
# or failed residue in the aggregate rollup.
python3 - "$ROOT_DIR" <<'PY'
from pathlib import Path
import sys

import yaml

root = Path(sys.argv[1])
workflows = {
    "ci.yml": ("validation-gate", "Validation Gate", True),
    "security.yml": ("security-gate", "Security Gate", True),
    "license-scan.yml": ("license-gate", "License Gate", False),
    "smoke.yml": ("smoke-gate", "Smoke Gate", True),
    "codeql.yml": ("codeql-gate", "CodeQL Gate", False),
}

metadata_guard = "github.event.action != 'edited' || github.event.changes.base.ref != null"
for workflow, (gate_job, gate_name, run_scoped_metadata) in workflows.items():
    path = root / ".github" / "workflows" / workflow
    data = yaml.load(path.read_text(encoding="utf-8"), Loader=yaml.BaseLoader)
    concurrency = data["concurrency"]
    group = concurrency["group"]
    required_group_parts = (
        "github.event.pull_request.number",
        "github.event.action == 'edited'",
        "github.event.changes.base.ref == null",
        "|| 'required'",
    )
    if any(part not in group for part in required_group_parts):
        raise SystemExit(f"{workflow} concurrency expression lost PR-scoped metadata isolation")
    metadata_suffix = "format('metadata-{0}', github.run_id)" if run_scoped_metadata else "&& 'metadata' || 'required'"
    if metadata_suffix not in group:
        raise SystemExit(f"{workflow} concurrency expression changed its metadata group")
    if concurrency.get("cancel-in-progress") != "true":
        raise SystemExit(f"{workflow} must cancel obsolete required-gate runs")

    gate = data["jobs"][gate_job]
    if gate.get("name") != gate_name:
        raise SystemExit(f"{workflow} required gate context changed")

for workflow in ("ci.yml", "security.yml", "smoke.yml"):
    path = root / ".github" / "workflows" / workflow
    data = yaml.load(path.read_text(encoding="utf-8"), Loader=yaml.BaseLoader)
    for job_name, job in data["jobs"].items():
        if job_name == workflows[workflow][0]:
            continue
        condition = job.get("if", "") if isinstance(job, dict) else ""
        if metadata_guard not in condition:
            raise SystemExit(
                f"{workflow} job {job_name} can run for a metadata-only edited event"
            )
PY

# shellcheck disable=SC2016 # Match the checked-in arithmetic assignment literally.
CODEQL_WORKFLOW="$ROOT_DIR/.github/workflows/codeql.yml"
OVERLAY_WORKFLOW="$ROOT_DIR/.github/workflows/validate-kustomize-overlays.yml"

grep -Fq 'needs: [changes, analyze]' "$CODEQL_WORKFLOW" || {
  echo "CodeQL gate must depend directly on change detection" >&2
  exit 1
}
# The structured caller check above requires CodeQL Gate for every PR base.
grep -Fq 'types: [opened, synchronize, reopened, edited]' "$OVERLAY_WORKFLOW" || {
  echo "Overlay validation must rerun when a pull request base is edited" >&2
  exit 1
}
grep -Fq "github.actor != 'dependabot[bot]' && (github.event_name != 'pull_request' || github.event.action != 'edited' || github.event.changes.base.ref != null)" "$OVERLAY_WORKFLOW" || {
  echo "Overlay validation must skip metadata-only edits without replacing the required context" >&2
  exit 1
}
grep -Fq "name: \${{ github.event_name == 'pull_request' && github.event.action == 'edited' && github.event.changes.base.ref == null && 'PR Metadata Edit (validate-overlays)' || 'validate-overlays' }}" "$OVERLAY_WORKFLOW" || {
  echo "Overlay validation must isolate metadata-only edits from its optional context" >&2
  exit 1
}

tmp_dir="$(mktemp -d)"
trap 'rm -rf "$tmp_dir"' EXIT

# The Smoke consumer must outlive its producer and still terminate fail closed.
smoke_clock_fixture="$tmp_dir/smoke-clock.js"
python3 - "$ROOT_DIR" "$smoke_clock_fixture" <<'PY'
from pathlib import Path
import base64
import hashlib
import json
import re
import sys
import textwrap
import yaml

root = Path(sys.argv[1])
smoke = yaml.load((root / ".github/workflows/smoke.yml").read_text(), Loader=yaml.BaseLoader)
producer = yaml.load((root / ".github/workflows/runtime-images.yml").read_text(), Loader=yaml.BaseLoader)
job = smoke["jobs"]["smoke-gate"]
steps = {step.get("name"): step for step in job["steps"]}
track = steps["Track full-stack smoke result from Build Runtime Images"]
checkout = steps["Check out exact Smoke workflow revision"]
verify_revision = steps["Verify exact Smoke workflow revision"]
assert checkout["if"] == verify_revision["if"] == track["if"]
assert re.fullmatch(r"actions/checkout@[0-9a-f]{40}", checkout["uses"])
assert checkout["with"] == {"ref": "${{ github.workflow_sha }}", "persist-credentials": "false"}
assert verify_revision["run"] == 'test "$(git rev-parse HEAD)" = "$GITHUB_WORKFLOW_SHA"'
assert job["steps"].index(checkout) < job["steps"].index(verify_revision) < job["steps"].index(track)
wrapper = track["with"]["script"]
assert len(wrapper.encode("utf-8")) <= 512
assert wrapper.splitlines() == [
    "const trackRuntimeSmoke = require(`${process.env.GITHUB_WORKSPACE}/.github/scripts/track-runtime-smoke.cjs`);",
    "return trackRuntimeSmoke({github, context, core});",
]
module = (root / ".github/scripts/track-runtime-smoke.cjs").read_text()
entry = "module.exports = async function trackRuntimeSmoke({github, context, core}) {\n"
assert module.startswith(entry) and module.endswith("};\n")
script = textwrap.dedent(module.removeprefix(entry).removesuffix("};\n"))
producer_minutes = int(re.search(r"const producerTimeoutMinutes = ([0-9]+);", script)[1])
overhead_minutes = int(re.search(r"const prerequisiteAndQueueAllowanceMinutes = ([0-9]+);", script)[1])
if producer_minutes != int(producer["jobs"]["pr-local-smoke"]["timeout-minutes"]):
    raise SystemExit("Smoke polling producer budget must match the actual full-stack producer timeout")
if overhead_minutes != 45 or int(job["timeout-minutes"]) < producer_minutes + overhead_minutes + 5:
    raise SystemExit("Smoke polling must retain bounded scheduling overhead and five-minute job margin")
if "const timeoutMs = (producerTimeoutMinutes + prerequisiteAndQueueAllowanceMinutes) * 60 * 1000;" not in script:
    raise SystemExit("Smoke polling deadline must use the checked producer and overhead authorities")
fingerprint = re.search(r'const canonicalRuntimeWorkflowSha256 = "([0-9a-f]{64})";', script)
expected = hashlib.sha256((root / ".github/workflows/runtime-images.yml").read_bytes()).hexdigest()
if fingerprint is None or fingerprint[1] != expected:
    raise SystemExit(
        "Smoke Gate producer fingerprint is stale: after reviewing runtime-images.yml, update "
        f"canonicalRuntimeWorkflowSha256 in track-runtime-smoke.cjs to {expected} and rerun this contract."
    )
classifier_paths = (
    "dev-tools/verify-smoke-images.sh",
    "dev-tools/smoke/smoke_common.py",
    "services/game-session-service/websocket-login-look-smoke.sh",
    "dev-tools/smoke/demo-smoke-defaults.sh",
    "dev-tools/smoke/held-admission-qualification.sh",
    "dev-tools/smoke/held_admission_qualification.py",
    "dev-tools/smoke/run-owned-compose.sh",
    "dev-tools/certs/ensure-dev-certs.sh",
    ".env.sample",
    "docker/docker-compose.yml",
    "docker/docker-compose.override.yml",
    "docker/docker-compose.smoke-images.override.yml",
    "docker/docker-compose.pr-local-minio.override.yml",
    "docker/docker-compose.grpc-mtls.override.yml",
)
classifier_fingerprints = re.search(r"const canonicalPlayClassifierSha256 = (\{[\s\S]*?\});", script)
if classifier_fingerprints is None:
    raise SystemExit("Smoke Gate must fingerprint the canonical PLAY classifier files")
classifiers = json.loads(classifier_fingerprints[1])
if set(classifiers) != set(classifier_paths):
    raise SystemExit("Smoke Gate PLAY classifier fingerprint paths must match the canonical classifier, qualification, cleanup, and configuration inputs")
classifier_definitions = {}
for path in classifier_paths:
    classifier_bytes = (root / path).read_bytes()
    expected = hashlib.sha256(classifier_bytes).hexdigest()
    if classifiers[path] != expected:
        raise SystemExit(
            f"Smoke Gate PLAY classifier fingerprint is stale: after reviewing {path}, update "
            f"canonicalPlayClassifierSha256 in .github/scripts/track-runtime-smoke.cjs to {expected} for that path and rerun this contract."
        )
    classifier_definitions[path] = {
        "type": "file", "path": path, "encoding": "base64",
        "content": base64.b64encode(classifier_bytes).decode("ascii"), "size": len(classifier_bytes),
    }
Path(sys.argv[2] + ".classifiers.json").write_text(json.dumps(classifier_definitions))
producer_job = producer["jobs"]["pr-local-smoke"]
if producer["jobs"]["image-meta"]["outputs"].get("canonical_play_transition") != "${{ steps.meta.outputs.canonical_play_transition }}":
    raise SystemExit("Typed-refresh PLAY marker authority must come from verified image metadata")
cancelled_inventory = re.search(
    r"const preExecutionCancelledJobNames = new Set\(\[([\s\S]*?)\]\);", script
)
if cancelled_inventory is None:
    raise SystemExit("Smoke Gate must declare its bounded pre-execution cancellation inventory")
producer_job_names = [job["name"] for job in producer["jobs"].values()]
Path(sys.argv[2] + ".cancelled-job-names.json").write_text(json.dumps(producer_job_names))
if producer_job["name"] != "PR Full-Stack Smoke (runtime-required=${{ needs.image-meta.outputs.runtime_smoke_required }})":
    raise SystemExit("Native producer name must affirm runtime smoke scope")
steps = producer_job["steps"]
smoke_step = next(step for step in steps if step.get("id") == "runtime-smoke")
cleanup_step = next(step for step in steps if step.get("id") == "runtime-cleanup")
guard = steps[-1]
if smoke_step.get("continue-on-error") != "true":
    raise SystemExit("Probe failure must reach the exact transition terminal guard")
if any(step.get("continue-on-error") not in (None, "false") for step in (cleanup_step, guard)):
    raise SystemExit("Cleanup and terminal enforcement cannot ignore failures")
for name in ("Export fixed-tag preview image artifact", "Upload preview image artifact", "Summarize secure PR runtime artifact"):
    artifact = next(step for step in steps if step.get("name") == name)
    if artifact.get("if") != "${{ success() && (needs.image-meta.outputs.runtime_smoke_required == 'false' || steps.runtime-smoke.outcome == 'success') }}":
        raise SystemExit("Failed probe must never export, upload or summarize publishable images")
if smoke_step["run"] != "bash ./dev-tools/verify-smoke-images.sh --keep-running":
    raise SystemExit("Native smoke outcome must belong to the canonical smoke invocation")
if guard["if"] != "${{ always() }}" or guard["name"] != "Require successful runtime smoke and authenticated cleanup":
    raise SystemExit("Producer must finish with its mandatory always terminal guard")
if guard["env"] != {
    "RUNTIME_SMOKE_REQUIRED": "${{ needs.image-meta.outputs.runtime_smoke_required }}",
    "RUNTIME_SMOKE_OUTCOME": "${{ steps.runtime-smoke.outcome }}",
    "RUNTIME_CLEANUP_OUTCOME": "${{ steps.runtime-cleanup.outcome }}",
    "KNOWN_PLAY_EXCEPTION_OUTCOME": "${{ steps.canonical-play-transition.outcome }}",
}:
    raise SystemExit("Terminal guard must consume native Actions outcomes, never command-written outputs")
Path(sys.argv[2] + ".guard").write_text(guard["with"]["script"])
marker = next(step for step in steps if step.get("name") == "Known canonical transition PLAY failure with successful authenticated cleanup")
for clause in (
    "always()", "github.event_name == 'pull_request'", "github.repository == 'benhook1013/FireMUD'",
    "contains(github.event.pull_request.labels.*.name, 'canonical-play-transition')", "needs.image-meta.outputs.runtime_smoke_required == 'true'",
    "github.event_name == 'repository_dispatch'", "github.event.action == 'pr-runtime-base-refresh'",
    "needs.image-meta.outputs.canonical_play_transition == 'true'",
    "steps.runtime-smoke.outcome == 'failure'", "steps.runtime-cleanup.outcome == 'success'",
    "steps.runtime-smoke.outputs.known_play_failure == 'direct-backend-play-entitlement-unavailable-after-login'",
):
    if clause not in marker["if"]:
        raise SystemExit(f"Temporary PLAY marker lacks fail-closed clause: {clause}")
Path(sys.argv[2] + ".marker").write_text(marker["if"])
Path(sys.argv[2] + ".producer").write_bytes((root / ".github/workflows/runtime-images.yml").read_bytes())
# Exact bytes are required for the positive native historical digest test.
fixture_directory = root / "dev-tools/tests/fixtures/trusted-runtime-workflow-definitions"
legacy_fixture = fixture_directory / "2c5bfc6129723cff130081a66a25986cf18555bc.yml"
Path(sys.argv[2] + ".legacy-producer").write_bytes(legacy_fixture.read_bytes())
Path(sys.argv[2]).write_text(script)
PY

node - "$smoke_clock_fixture" <<'NODE'
const assert = require("node:assert/strict");
function claimJobFor(source) {
  return {id: source.id + 1000000, run_id: source.id, run_attempt: source.run_attempt,
    name: "Derive Runtime Image Metadata", head_sha: source.head_sha, status: "completed", conclusion: "success",
    steps: [{name: `Runtime refresh claim generation 1 attempt ${source.run_attempt} tag ${"f".repeat(40)}`,
      status: "completed", conclusion: "success"}]};
}
function currentClaim(ref, merge) {
  const hash = require("node:crypto").createHash("sha256").update("develop").digest("hex");
  assert.match(ref, new RegExp(`^tags/firemud-runtime-refresh-intent/v1/pr-[1-9][0-9]*/${merge}/${hash}/g1$`));
  return {data: {ref: `refs/${ref}`, object: {type: "tag", sha: "f".repeat(40)}}};
}
const script = require("node:fs").readFileSync(process.argv[2], "utf8");
const head = "a".repeat(40), base = "b".repeat(40), merge = "c".repeat(40);
const title = `Build Runtime Images secure-pr-artifact pr-42 base-${base} head-${head} merge-${merge} mode-required`;
const cancellationInventoryBody = script.match(/const preExecutionCancelledJobNames = new Set\(\[([\s\S]*?)\]\);/)[1];
const cancellationInventory = new Function(`return [${cancellationInventoryBody}];`)();
const canonicalCancellationInventory = JSON.parse(require("node:fs").readFileSync(process.argv[2] + ".cancelled-job-names.json", "utf8"));
assert.equal(cancellationInventory.length, 13);
assert.deepEqual([...cancellationInventory].sort(), canonicalCancellationInventory.sort(),
  "bounded cancellation inventory must match all canonical runtime workflow job names");
  const context = { repo: { owner: "example", repo: "firemud" }, sha: merge,
    payload: { repository: {default_branch: "develop"},
      pull_request: { number: 42, head: { sha: head, ref: "feature", repo: {full_name: "example/firemud"}},
      base: { ref: "develop", sha: base }, created_at: "2026-09-01T00:00:00Z" } } };
const execute = new Function("github", "context", "core", "Date", "setTimeout", `return (async () => {\n${script}\n})()`);
async function scenario(outcome, completedAtMinutes, selectionCase = "single", typedSmokeConclusion = "success") {
  let now = 1000;
  const start = now;
  const failures = [];
  let typedCurrentChecks = 0;
  let nativeCurrentChecks = 0;
  let primaryInventoryReads = 0;
  const typedJobAttempts = [];
  const listRuns = async () => {}, listJobs = async () => {};
  const cancelledSource = runId => ({id: runId, workflow_id: 7, run_attempt: 1, event: "pull_request",
    status: "completed", conclusion: "cancelled", path: ".github/workflows/runtime-images.yml",
    name: "Build Runtime Images", repository: {full_name: "example/firemud"},
    head_repository: {full_name: "example/firemud"}, head_sha: head, head_branch: "feature",
    display_title: title, created_at: "2026-09-01T00:00:00Z",
    pull_requests: [{number: 42, base: {ref: "develop", sha: base}, head: {sha: head}}]});
  const currentPullRun = (runId, runAttempt, status, conclusion) => ({
    ...cancelledSource(runId), run_attempt: runAttempt, status, conclusion,
  });
  const originalRerunComplete = () => selectionCase === "recoverable-original-rerun" &&
    now - start >= completedAtMinutes * 60 * 1000;
  const refreshSource = (runAttempt, status = "completed", conclusion = "success") => ({
    id: 44, workflow_id: 7, run_attempt: runAttempt, event: "repository_dispatch",
    status, conclusion, path: ".github/workflows/runtime-images.yml", name: "Build Runtime Images",
    repository: {full_name: "example/firemud"}, head_repository: {full_name: "example/firemud"},
    head_sha: "d".repeat(40), head_branch: "develop", display_title: title,
    created_at: "2026-09-01T00:00:01Z", run_started_at: "2026-09-01T00:00:02Z",
    updated_at: status === "completed" ? "2026-09-01T00:30:02Z" : "2026-09-01T00:05:00Z",
    pull_requests: [],
  });
  const rerunFailure = ["recoverable-failed-typed-rerun", "recoverable-mixed-marker-time"].includes(selectionCase);
  const failedTyped = {...refreshSource(rerunFailure ? 2 : 1, "completed", "failure"),
    id: 43, created_at: "2026-09-01T00:00:00Z"};
  const smokeJob = (runId, runAttempt, smokeConclusion, typed = runId === 44) => {
    const jobConclusion = runId === 44 ? "success" : smokeConclusion;
    const jobId = runId === 44 ? 144 : runId * 100 + 1;
    return {id: jobId, run_id: runId, run_attempt: runAttempt,
      head_sha: typed ? "d".repeat(40) : head,
      workflow_name: "Build Runtime Images", name: "PR Full-Stack Smoke (runtime-required=true)",
      status: "completed", conclusion: jobConclusion,
      created_at: "2026-09-01T00:00:01Z", started_at: "2026-09-01T00:00:02Z",
      completed_at: "2026-09-01T00:30:02Z",
      url: `https://api.github.com/repos/example/firemud/actions/jobs/${jobId}`,
      html_url: `https://github.com/example/firemud/actions/runs/${runId}/job/${jobId}`,
      check_run_url: `https://api.github.com/repos/example/firemud/check-runs/${jobId}`,
      steps: [
        {name: "Set up job", number: 1, status: "completed", conclusion: "success",
          started_at: "2026-09-01T00:00:02Z", completed_at: "2026-09-01T00:00:03Z"},
        {name: "Run credential-free full-stack smoke", number: 2, status: "completed",
          conclusion: smokeConclusion, started_at: "2026-09-01T00:05:00Z", completed_at: "2026-09-01T00:25:00Z"},
        {name: "Stop smoke stack", number: 3, status: "completed", conclusion: "success",
          started_at: "2026-09-01T00:25:00Z", completed_at: "2026-09-01T00:29:00Z"},
        {name: "Known canonical transition PLAY failure with successful authenticated cleanup", number: 4,
          status: "completed", conclusion: "skipped", started_at: null, completed_at: null},
        {name: "Export fixed-tag preview image artifact", number: 5, status: "completed",
          conclusion: jobConclusion === "success" ? "success" : "skipped",
          started_at: jobConclusion === "success" ? "2026-09-01T00:29:00Z" : null,
          completed_at: jobConclusion === "success" ? "2026-09-01T00:29:30Z" : null},
        {name: "Upload preview image artifact", number: 6, status: "completed",
          conclusion: jobConclusion === "success" ? "success" : "skipped",
          started_at: jobConclusion === "success" ? "2026-09-01T00:29:30Z" : null,
          completed_at: jobConclusion === "success" ? "2026-09-01T00:29:45Z" : null},
        {name: "Summarize secure PR runtime artifact", number: 7, status: "completed",
          conclusion: jobConclusion === "success" ? "success" : "skipped",
          started_at: jobConclusion === "success" ? "2026-09-01T00:29:45Z" : null,
          completed_at: jobConclusion === "success" ? "2026-09-01T00:29:55Z" : null},
        {name: "Require successful runtime smoke and authenticated cleanup", number: 8,
          status: "completed", conclusion: jobConclusion,
          started_at: "2026-09-01T00:30:00Z", completed_at: "2026-09-01T00:30:01Z"},
      ]};
  };
  const isPreExecutionCancelledRun = runId => {
    if (selectionCase === "duplicate") return runId === 42;
    if (["cancelled-higher-id", "cancelled-older-success", "cancelled-executed", "cancelled-partial-inventory",
      "cancelled-empty-inventory", "cancelled-unknown-outcome", "cancelled-changed-attempt"].includes(selectionCase)) return runId === 43;
    if (selectionCase === "recoverable-original-rerun") return runId === 42 && !originalRerunComplete();
    if (selectionCase.startsWith("recoverable-")) return runId === 42;
    return runId === 42 && outcome === "cancelled";
  };
  const cancellationJobs = runId => {
    if (selectionCase === "cancelled-empty-inventory") return [];
    const names = selectionCase === "cancelled-partial-inventory" ? cancellationInventory.slice(1) : cancellationInventory;
    return names.map((name, index) => {
      const id = runId * 100 + index + 1;
      return {id, run_id: runId, run_attempt: 1, head_sha: head, workflow_name: "Build Runtime Images",
        name, status: "completed", conclusion: selectionCase === "cancelled-unknown-outcome" && index === 0
        ? "failure" : index % 2 === 0 ? "cancelled" : "skipped",
        created_at: "2026-09-01T00:00:00Z", started_at: null, completed_at: "2026-09-01T00:00:10Z",
        html_url: `https://github.com/example/firemud/actions/runs/${runId}/job/${id}`,
        check_run_url: `https://api.github.com/repos/example/firemud/check-runs/${id}`,
        steps: selectionCase === "cancelled-executed" && index === 0
          ? [{name: "Set up job", number: 1, status: "completed", conclusion: "success",
            started_at: "2026-09-01T00:00:02Z", completed_at: "2026-09-01T00:00:03Z"}]
          : []};
    });
  };
  let failedTypedJobReads = 0;
  const github = { rest: {
    pulls: { get: async () => ({ data: { state: "open", head: { sha: head }, base: { ref: "develop", sha: base }, merge_commit_sha: merge } }) },
    repos: {
      getCommit: async () => ({ data: { sha: merge, parents: [{ sha: base }, { sha: head }] } }),
      getContent: async ({path, ref}) => {
        assert.equal(path, ".github/workflows/runtime-images.yml");
        assert.ok([merge, "d".repeat(40)].includes(ref), ref);
        const bytes = require("node:fs").readFileSync(process.argv[2] + ".producer");
        return {data: {type: "file", path, encoding: "base64", content: bytes.toString("base64"), size: bytes.length}};
      },
    },
    git: {getRef: async ({ref}) => ref.startsWith("tags/") ? currentClaim(ref, merge) :
      {data: {ref: "refs/heads/develop", object: {sha: base}}}},
    actions: { listWorkflowRuns: listRuns, listJobsForWorkflowRun: listJobs,
      getWorkflow: async () => ({data: {id: 7, path: ".github/workflows/runtime-images.yml", name: "Build Runtime Images"}}),
      listJobsForWorkflowRunAttempt: async input => {
        assert.equal(input.run_id, failedTyped.id);
        assert.equal(input.attempt_number, failedTyped.run_attempt);
        const job = smokeJob(failedTyped.id, failedTyped.run_attempt, failedTyped.conclusion, true);
        const marker = job.steps.find(step => step.name.startsWith("Known canonical transition"));
        failedTypedJobReads++;
        if (selectionCase === "recoverable-ambiguous-failure" ||
            selectionCase === "recoverable-converging-failure" && failedTypedJobReads === 1) marker.conclusion = null;
        if (selectionCase === "recoverable-mixed-marker-time") delete marker.completed_at;
        return {data: {total_count: 2, jobs: [job, claimJobFor(failedTyped)]}};
      },
      getWorkflowRun: async ({run_id}) => {
        if (run_id === failedTyped.id && selectionCase.startsWith("recoverable-")) return {data: failedTyped};
        if (run_id === 44) {
          typedCurrentChecks++;
          const rerunning = selectionCase === "recoverable-replacement-rerun" && typedCurrentChecks === 1;
          const attempt = rerunning || selectionCase === "recoverable-replacement-rerun" ? 2 : 1;
          return {data: refreshSource(attempt, rerunning ? "in_progress" : "completed",
            rerunning ? null : "success")};
        }
        if (run_id === 42 && originalRerunComplete()) {
          return {data: currentPullRun(42, 2, "completed", "success")};
        }
        if (selectionCase === "native-rerun-after-job-read") {
          nativeCurrentChecks++;
          return {data: currentPullRun(run_id, 2, nativeCurrentChecks === 1 ? "in_progress" : "completed",
            nativeCurrentChecks === 1 ? null : outcome)};
        }
        if (!isPreExecutionCancelledRun(run_id)) return {data: currentPullRun(run_id, 1, "completed", outcome)};
        return {data: {...cancelledSource(run_id),
          run_attempt: selectionCase === "cancelled-changed-attempt" ? 2 : 1}};
      } },
  }, request: async (route, input) => {
    assert.equal(route, "GET /repos/{owner}/{repo}/actions/runs/{run_id}/attempts/{attempt_number}");
      if (input.run_id === failedTyped.id && selectionCase.startsWith("recoverable-")) {
        assert.equal(input.attempt_number, failedTyped.run_attempt);
        return {data: rerunFailure ? {...failedTyped, created_at: "2026-09-01T00:00:02Z"} : failedTyped};
      }
      if (input.run_id === 44) {
        assert.ok([1, ...(selectionCase === "recoverable-replacement-rerun" ? [2] : [])].includes(input.attempt_number));
        return {data: refreshSource(input.attempt_number)};
      }
      if (input.run_id === 42 && originalRerunComplete()) {
        assert.equal(input.attempt_number, 2);
        return {data: currentPullRun(42, 2, "completed", "success")};
      }
      assert.equal(input.attempt_number, 1);
      return {data: cancelledSource(input.run_id)};
  }, paginate: async (method, input) => {
    assert.equal(method, "GET /repos/{owner}/{repo}/actions/runs/{run_id}/attempts/{attempt_number}/jobs");
    if (input.run_id === failedTyped.id && selectionCase.startsWith("recoverable-")) {
      assert.equal(input.attempt_number, failedTyped.run_attempt);
      return cancellationJobs(input.run_id);
    }
    if (input.run_id !== 44) {
      if (isPreExecutionCancelledRun(input.run_id)) return cancellationJobs(input.run_id);
      const runConclusion = selectionCase === "newer-failure-over-success" && input.run_id === 43 ? "failure" : outcome;
      const expectedAttempt = originalRerunComplete() && input.run_id === 42 || nativeCurrentChecks > 0 ? 2 : 1;
      assert.equal(input.attempt_number, expectedAttempt);
      return [smokeJob(input.run_id, expectedAttempt, runConclusion)];
    }
    if (input.run_id === 44) {
      assert.ok([1, ...(selectionCase === "recoverable-replacement-rerun" ? [2] : [])].includes(input.attempt_number));
      typedJobAttempts.push(input.attempt_number);
      const claimJob = claimJobFor(refreshSource(input.attempt_number));
      if (selectionCase === "recoverable-delayed-claim" && typedJobAttempts.length <= 2) {
        if (typedJobAttempts.length === 1) claimJob.steps = [];
        else delete claimJob.steps[0].conclusion;
      }
      return [smokeJob(44, input.attempt_number, input.attempt_number === 1 ? "success" : typedSmokeConclusion), claimJob];
    }
    return cancellationJobs(input.run_id);
  } };
  github.paginate.iterator = async function* (method, input) {
    assert.equal(method, listRuns);
    assert.equal(input.workflow_id, "runtime-images.yml");
    if (input.event === "repository_dispatch") {
      if (["recoverable-failed-typed", "recoverable-ambiguous-failure", "recoverable-converging-failure"].includes(selectionCase) || rerunFailure) {
        yield {data: now - start >= 6 * 60 * 1000 ? [refreshSource(1), failedTyped] : [failedTyped]};
        return;
      }
      const originalRerun = selectionCase === "recoverable-original-rerun";
      const replacementRerun = selectionCase === "recoverable-replacement-rerun";
      const ready = originalRerun || replacementRerun ||
        ["recoverable-delayed", "recoverable-delayed-claim"].includes(selectionCase) && now - start >= 6 * 60 * 1000;
      const waiting = originalRerun && now === start;
      yield {data: ready ? [refreshSource(replacementRerun && typedCurrentChecks > 0 ? 2 : 1,
        waiting ? "queued" : "completed", waiting ? null : originalRerun ? "failure" : "success")] : []};
      return;
    }
    assert.equal(input.head_sha, head);
    if (selectionCase === "transient-primary-inventory" && ++primaryInventoryReads <= 4) {
      throw Object.assign(new Error("fixture transient primary inventory"), {code: "ECONNRESET"});
    }
    const complete = now - start >= completedAtMinutes * 60 * 1000;
    const makeRun = (id, createdAt, status, conclusion) => ({id, workflow_id: 7, run_attempt: 1,
      event: "pull_request", head_sha: head, display_title: title, created_at: createdAt,
      pull_requests: [{number: 42, head: {sha: head}}], status, conclusion,
      ...(selectionCase.startsWith("recoverable-") ? {repository: {full_name: "example/firemud"},
        head_repository: {full_name: "example/firemud"}, head_branch: "feature",
        path: ".github/workflows/runtime-images.yml"} : {})});
    const active = makeRun(42, "2026-09-01T00:00:00Z", complete ? "completed" : "in_progress", complete ? outcome : null);
    const cancelled = makeRun(43, "2026-09-01T00:00:00Z", "completed", "cancelled");
    if (selectionCase === "native-rerun-after-job-read") {
      yield {data: [{...active, run_attempt: nativeCurrentChecks > 0 ? 2 : 1}]};
      return;
    }
    if (selectionCase === "recoverable-original-rerun" || selectionCase === "recoverable-replacement-rerun") {
      const originalPassing = selectionCase === "recoverable-original-rerun" && complete;
      yield {data: [{...cancelled, id: 42, run_attempt: originalPassing ? 2 : 1,
        conclusion: originalPassing ? "success" : "cancelled"}]};
      return;
    }
    if (selectionCase === "duplicate" || selectionCase === "cancelled-higher-id") {
      yield { data: selectionCase === "duplicate" ? [
        {...active, status: "completed", conclusion: "cancelled"}, {...active, id: 43},
      ] : [cancelled, active] };
      return;
    }
    if (selectionCase === "newer-failure-over-success") {
      yield {data: [
        makeRun(42, "2026-09-01T00:00:00Z", "completed", "success"),
        makeRun(43, "2026-09-01T00:00:01Z", "completed", "failure"),
      ]};
      return;
    }
    if (selectionCase === "newer-pending-over-success") {
      yield {data: [
        makeRun(42, "2026-09-01T00:00:00Z", "completed", "success"),
        makeRun(43, "2026-09-01T00:00:01Z", complete ? "completed" : "in_progress", complete ? outcome : null),
      ]};
      return;
    }
    if (selectionCase === "wrong-base-only") {
      const staleBase = makeRun(43, "2026-09-01T00:00:01Z", "completed", "failure");
      staleBase.display_title = title.replace(base, "f".repeat(40));
      yield {data: [staleBase, makeRun(42, "2026-09-01T00:00:00Z", "completed", "success")]};
      return;
    }
    if (["cancelled-executed", "cancelled-partial-inventory", "cancelled-empty-inventory",
      "cancelled-unknown-outcome", "cancelled-changed-attempt", "cancelled-older-success"].includes(selectionCase)) {
      yield {data: [
        makeRun(42, "2026-09-01T00:00:00Z", "completed", "success"),
        makeRun(43, "2026-09-01T00:00:01Z", "completed", "cancelled"),
      ]};
      return;
    }
    if (selectionCase === "wrong-tuple-event") {
      yield { data: [
        {...active, id: 99, event: "push", status: "completed", conclusion: "failure"},
        {...active, id: 98, head_sha: "f".repeat(40), status: "completed", conclusion: "failure"},
        active,
      ] };
      return;
    }
    yield { data: [makeRun(42, "2026-09-01T00:00:00Z",
      complete ? "completed" : "in_progress", complete ? outcome : null)] };
  };
  const core = { info: () => {}, warning: () => {}, setFailed: message => failures.push(message) };
  const clock = class extends Date { static now() { return now; } };
  const sleep = (callback, duration) => { now += duration; queueMicrotask(callback); };
  await execute(github, context, core, clock, sleep);
  return { failures, minutes: (now - start) / 60000, typedJobAttempts };
}
(async () => {
  const success = await scenario("success", 30);
  assert.deepEqual(success.failures, [], "exact producer success after 25 minutes must be admitted");
  assert.equal(success.minutes, 30);
  const transientInventory = await scenario("success", 0, "transient-primary-inventory");
  assert.deepEqual(transientInventory.failures, []);
  assert(transientInventory.minutes > 0.5, "an exhausted transport retry returns to bounded polling");
  const nativeRerun = await scenario("success", 0, "native-rerun-after-job-read");
  assert.deepEqual(nativeRerun.failures, []);
  assert.equal(nativeRerun.minutes, 0.5, "superseded attempt proof must wait for a new exact selection");
  const failed = await scenario("failure", 30);
  assert.equal(failed.failures.length, 1);
  assert.match(failed.failures[0], /did not complete successfully/);
  assert.equal(failed.minutes, 30, "terminal failure must stop polling promptly");
  const replacement = await scenario("success", 1, "duplicate");
  assert.deepEqual(replacement.failures, [], "newer same-time exact run must replace older cancelled run despite API order");
  assert.equal(replacement.minutes, 1, "newer in-progress run must be tracked until it succeeds");
  const oppositeIdOrdering = await scenario("success", 0, "cancelled-higher-id");
  assert.deepEqual(oppositeIdOrdering.failures, [], "pre-execution cancellation must not hide a same-time lower-ID active run");
  const newerPending = await scenario("success", 1, "newer-pending-over-success");
  assert.deepEqual(newerPending.failures, [], "newer pending run must remain authoritative over older success until it completes");
  assert.equal(newerPending.minutes, 1);
  const newerFailure = await scenario("failure", 0, "newer-failure-over-success");
  assert.equal(newerFailure.failures.length, 1);
  assert.match(newerFailure.failures[0], /did not complete successfully/,
    "newer exact failure must remain authoritative over older success");
  for (const kind of ["cancelled-executed", "cancelled-partial-inventory", "cancelled-empty-inventory",
    "cancelled-unknown-outcome", "cancelled-changed-attempt"]) {
    const unsafeCancellation = await scenario("success", 0, kind);
    assert.equal(unsafeCancellation.failures.length, 1, `${kind} cannot be excluded to reveal older success`);
    assert.ok(unsafeCancellation.minutes <= 5.25, `${kind} remains bounded while replacement is absent`);
  }
  const olderSuccess = await scenario("success", 0, "cancelled-older-success");
  assert.deepEqual(olderSuccess.failures, [], "only a complete no-step cancellation may be excluded from authority");
  const ignoredDistractors = await scenario("success", 0, "wrong-tuple-event");
  assert.deepEqual(ignoredDistractors.failures, [], "wrong-event and wrong-head runs must not displace the exact run");
  const baseOnlyDistractor = await scenario("success", 0, "wrong-base-only");
  assert.deepEqual(baseOnlyDistractor.failures, [], "a same-event, same-head stale base tuple must not displace exact-base proof");
  const cancelled = await scenario("cancelled", 0);
  assert.equal(cancelled.failures.length, 1);
  assert.match(cancelled.failures[0], /cancelled/i);
  assert.ok(cancelled.minutes <= 5.25, "cancelled source without an exact replacement remains bounded");
  const recoverable = await scenario("cancelled", 0, "recoverable-missing");
  assert.equal(recoverable.minutes, 45, "eligible cancellation reuses existing prerequisite allowance only");
  assert.equal(recoverable.failures.length, 1);
  const delayedRecovery = await scenario("cancelled", 0, "recoverable-delayed");
  assert.deepEqual(delayedRecovery.failures, []);
  assert.equal(delayedRecovery.minutes, 6, "Validation may dispatch an exact replacement after five minutes");
  const delayedClaim = await scenario("cancelled", 0, "recoverable-delayed-claim");
  assert.deepEqual(delayedClaim.failures, []);
  assert(delayedClaim.typedJobAttempts.length > 2, "the first sparse exact marker snapshots must be reread");
  const delayedAfterTypedFailure = await scenario("cancelled", 0, "recoverable-failed-typed");
  assert.deepEqual(delayedAfterTypedFailure.failures, []);
  assert.equal(delayedAfterTypedFailure.minutes, 6, "an authenticated ordinary typed failure waits beyond snapshot convergence for its replacement");
  assert.deepEqual(delayedAfterTypedFailure.typedJobAttempts, [1, 1], "the newer run still needs exact terminal smoke proof");
  const convergingFailure = await scenario("cancelled", 0, "recoverable-converging-failure");
  assert.deepEqual(convergingFailure.failures, [], "a sparse failure marker can converge and authorize replacement discovery");
  assert.equal(convergingFailure.minutes, 6.25, "one sparse marker observation adds one snapshot interval");
  const failedTypedRerun = await scenario("cancelled", 0, "recoverable-failed-typed-rerun");
  assert.deepEqual(failedTypedRerun.failures, []);
  assert.equal(failedTypedRerun.minutes, 6, "a failed exact rerun may report a distinct creation time");
  const mixedMarkerTime = await scenario("cancelled", 0, "recoverable-mixed-marker-time");
  assert.equal(mixedMarkerTime.failures.length, 1);
  assert.ok(mixedMarkerTime.minutes < 6, "a skipped marker with mixed timestamp presence cannot authorize waiting for a replacement");
  const ambiguousTypedFailure = await scenario("cancelled", 0, "recoverable-ambiguous-failure");
  assert.equal(ambiguousTypedFailure.failures.length, 1);
  assert.ok(ambiguousTypedFailure.minutes < 6, "an ambiguous failure does not get the replacement allowance");
  const originalRerun = await scenario("success", 1, "recoverable-original-rerun");
  assert.deepEqual(originalRerun.failures, [], "a queued then failed same-tuple replacement cannot hide the successful original rerun");
  assert.equal(originalRerun.minutes, 1);
  const replacementRerun = await scenario("cancelled", 0, "recoverable-replacement-rerun");
  assert.deepEqual(replacementRerun.failures, [], "a stale ordinary typed attempt must poll again and use the current one");
  assert.ok(replacementRerun.minutes > 0, "the first passing jobs snapshot belonged to an attempt that was no longer current");
  assert.equal(replacementRerun.typedJobAttempts.at(-1), 2, "only the current attempt can finish the gate");
  const failedCurrentTypedSmoke = await scenario("cancelled", 0, "recoverable-replacement-rerun", "failure");
  assert.equal(failedCurrentTypedSmoke.failures.length, 1,
    "a current typed refresh with a failed full-stack smoke step must not be accepted as ordinary proof");
  assert.deepEqual([...new Set(failedCurrentTypedSmoke.typedJobAttempts)], [1, 2],
    "read passing attempt 1 evidence before rejecting the failed smoke step on attempt 2");
  assert.match(failedCurrentTypedSmoke.failures[0], /contradictory identity or invalid terminal smoke proof/);
  const lateCancellation = await scenario("cancelled", 80, "recoverable-missing");
  assert.equal(lateCancellation.minutes, 90, "late cancellation cannot extend global deadline");
  assert.match(lateCancellation.failures[0], /Timed out waiting for the exact/);
  const deadline = await scenario("success", Infinity);
  assert.equal(deadline.failures.length, 1);
  assert.match(deadline.failures[0], /Timed out waiting for the exact/);
  assert.equal(deadline.minutes, 90, "active producers cannot escape the total deadline");
  console.log("Smoke clock contract passed: late success, prompt failure, bounded cancellation and deadline");
})().catch(error => { console.error(error); process.exitCode = 1; });
NODE

node - "$smoke_clock_fixture" "$ROOT_DIR/.github/workflows/runtime-images.yml" <<'NODE'
const assert = require("node:assert/strict");
function claimJobFor(source) {
  return {id: source.id + 1000000, run_id: source.id, run_attempt: source.run_attempt,
    name: "Derive Runtime Image Metadata", head_sha: source.head_sha, status: "completed", conclusion: "success",
    steps: [{name: `Runtime refresh claim generation 1 attempt ${source.run_attempt} tag ${"f".repeat(40)}`,
      status: "completed", conclusion: "success"}]};
}
function currentClaim(ref, merge) {
  const hash = require("node:crypto").createHash("sha256").update("develop").digest("hex");
  assert.match(ref, new RegExp(`^tags/firemud-runtime-refresh-intent/v1/pr-[1-9][0-9]*/${merge}/${hash}/g1$`));
  return {data: {ref: `refs/${ref}`, object: {type: "tag", sha: "f".repeat(40)}}};
}
const fs = require("node:fs");
const script = fs.readFileSync(process.argv[2], "utf8");
const definition = fs.readFileSync(process.argv[3]);
const guard = new Function("process", "core", fs.readFileSync(process.argv[2] + ".guard", "utf8"));
for (const smoke of ["success", "failure", "skipped", "cancelled", "unknown", ""]) {
  for (const cleanup of ["success", "failure", "skipped", "cancelled", "unknown", ""]) {
    const failures = [];
    guard({env: {RUNTIME_SMOKE_REQUIRED: "true", RUNTIME_SMOKE_OUTCOME: smoke, RUNTIME_CLEANUP_OUTCOME: cleanup}},
      {setFailed: message => failures.push(message)});
    assert.equal(failures.length === 0, smoke === "success" && cleanup === "success");
  }
}
for (const required of ["false", "", "unknown"]) {
  const failures = [];
  guard({env: {RUNTIME_SMOKE_REQUIRED: required}}, {setFailed: message => failures.push(message)});
  assert.equal(failures.length === 0, required === "false");
}
for (const smoke of ["success", "failure", "skipped", "cancelled", ""]) {
  for (const cleanup of ["success", "failure", "skipped", "cancelled", ""]) {
    for (const marker of ["success", "failure", "skipped", ""]) {
      const failures = [], warnings = [];
      guard({env: {RUNTIME_SMOKE_REQUIRED: "true", RUNTIME_SMOKE_OUTCOME: smoke,
        RUNTIME_CLEANUP_OUTCOME: cleanup, KNOWN_PLAY_EXCEPTION_OUTCOME: marker}},
        {setFailed: message => failures.push(message), warning: message => warnings.push(message)});
      const exception = smoke === "failure" && marker === "success" && cleanup === "success";
      assert.equal(failures.length === 0, cleanup === "success" && (smoke === "success" || exception));
      assert.equal(warnings.length, Number(exception));
    }
  }
}
const execute = new Function("github", "context", "core", "Date", "setTimeout", "require", `return (async () => {\n${script}\n})()`);
const head = "a".repeat(40), base = "b".repeat(40), merge = "c".repeat(40), defaultSha = "d".repeat(40);
const repository = "example/firemud";
const title = `Build Runtime Images secure-pr-artifact pr-42 base-${base} head-${head} merge-${merge} mode-required`;
async function scenario(kind, event = "pull_request", listedConclusion = null) {
  let now = 1000, snapshots = 0, reads = 0;
  let qualifiedAttemptReads = 0, observedBaseMove = false, observedAttemptMove = false, waitedMillis = 0;
  let typedListReads = 0, listedAttempt = 1, postAttemptIdentityReads = 0;
  const sparseAttempts = {
    "ordinary-missing-attempt": undefined, "ordinary-null-attempt": null,
    "ordinary-persistent-missing-attempt": undefined, "ordinary-persistent-null-attempt": null,
    "ordinary-invalid-attempt": "1", "ordinary-zero-attempt": 0,
    "ordinary-negative-attempt": -1, "ordinary-fractional-attempt": 1.5,
  };
  const finalGetDrift = kind.startsWith("ordinary-final-get-");
  const ordinary = kind.startsWith("ordinary-");
  const movedBase = "e".repeat(40), movedMerge = "f".repeat(40);
  const failures = [], refs = [], infos = [];
  const context = {repo: {owner: "example", repo: "firemud"}, sha: ordinary ? null : merge, payload: {
    repository: {default_branch: "develop"},
    pull_request: {number: 42, head: {sha: head, repo: {full_name: repository}},
      base: {ref: "develop", sha: base}, created_at: "2026-09-01T00:00:00Z"},
  }};
  const source = {id: 42, workflow_id: 7, run_attempt: 1, repository: {full_name: repository},
    created_at: "2026-09-01T00:00:00Z", run_started_at: "2026-09-01T00:00:01Z",
    updated_at: "2026-09-01T00:30:01Z",
    head_repository: {full_name: repository}, path: ".github/workflows/runtime-images.yml",
    name: "Build Runtime Images", event, head_sha: event === "pull_request" ? head : defaultSha,
    head_branch: event === "pull_request" ? "feature" : "develop", display_title: title,
    status: "completed", conclusion: "success",
    pull_requests: event === "pull_request" ? [{number: 42, base: {ref: "develop", sha: base}, head: {sha: head}}] : []};
  const cancelledOriginal = {...source, id: 41, event: "pull_request", head_sha: head,
    head_branch: "feature", conclusion: "cancelled", pull_requests: [{number: 42, head: {sha: head}}]};
  const job = {id: 100, run_id: 42, run_attempt: 1, head_sha: source.head_sha,
    workflow_name: "Build Runtime Images", created_at: "2026-09-01T00:00:00Z",
    started_at: "2026-09-01T00:00:01Z", completed_at: "2026-09-01T00:30:01Z",
    url: `https://api.github.com/repos/${repository}/actions/jobs/100`,
    html_url: `https://github.com/${repository}/actions/runs/42/job/100`,
    check_run_url: `https://api.github.com/repos/${repository}/check-runs/100`,
    name: "PR Full-Stack Smoke (runtime-required=true)", status: "completed", conclusion: "success",
    steps: [
      {name: "Known canonical transition PLAY failure with successful authenticated cleanup", number: 1,
        status: "completed", conclusion: "skipped", started_at: null, completed_at: null},
      {name: "Run credential-free full-stack smoke", number: 2, status: "completed", conclusion: "success",
        started_at: "2026-09-01T00:05:00Z", completed_at: "2026-09-01T00:25:00Z"},
      {name: "Stop smoke stack", number: 3, status: "completed", conclusion: "success",
        started_at: "2026-09-01T00:25:00Z", completed_at: "2026-09-01T00:29:00Z"},
      {name: "Export fixed-tag preview image artifact", number: 4, status: "completed", conclusion: "success",
        started_at: "2026-09-01T00:29:00Z", completed_at: "2026-09-01T00:29:30Z"},
      {name: "Upload preview image artifact", number: 5, status: "completed", conclusion: "success",
        started_at: "2026-09-01T00:29:30Z", completed_at: "2026-09-01T00:29:45Z"},
      {name: "Summarize secure PR runtime artifact", number: 6, status: "completed", conclusion: "success",
        started_at: "2026-09-01T00:29:45Z", completed_at: "2026-09-01T00:29:55Z"},
      {name: "Require successful runtime smoke and authenticated cleanup", number: 7, status: "completed",
        conclusion: "success", started_at: "2026-09-01T00:30:00Z", completed_at: "2026-09-01T00:30:01Z"},
    ]};
  if (kind.startsWith("replacement-omitted-job-attempt")) {
    delete job.run_attempt;
    if (kind.endsWith("-rounded-start")) source.run_started_at = "2026-09-01T00:00:01.329Z";
    if (kind.endsWith("-outside-interval")) job.started_at = source.created_at;
  }
  if (kind === "marker-missing") job.steps = [];
  if (kind === "marker-success") job.steps[0].conclusion = "success";
  if (kind.startsWith("legacy")) job.name = "PR Full-Stack Smoke";
  if (kind === "legacy-missing") job.steps = [];
  if (kind === "not-required") job.name = "PR Full-Stack Smoke (runtime-required=false)";
  if (kind === "step-skipped") job.steps = [{name: "Run credential-free full-stack smoke", status: "completed", conclusion: "skipped"}];
  if (kind === "legacy-positive") job.steps = [{name: "Run credential-free full-stack smoke", status: "completed", conclusion: "success"}];
  if (["failed-smoke-step", "ordinary-failed-smoke-step"].includes(kind)) job.steps[1].conclusion = "failure";
  if (kind === "ordinary-skipped-smoke-step") job.steps[1].conclusion = "skipped";
  if (kind === "ordinary-omitted-smoke-failed-cleanup") {
    job.steps = job.steps.filter(step => step.name !== "Run credential-free full-stack smoke");
    job.steps.find(step => step.name === "Stop smoke stack").conclusion = "failure";
  }
  if (kind === "ordinary-duplicate-smoke-step") job.steps.push({...job.steps[1]});
  if (kind === "failed-run") source.conclusion = "failure";
  const sourceMutations = {
    "wrong-repository": {repository: {full_name: "other/repo"}},
    "wrong-workflow": {workflow_id: 8}, "wrong-path": {path: ".github/workflows/fake.yml"},
    "wrong-event": {event: "push"}, "wrong-head": {head_sha: "e".repeat(40)},
    "wrong-head-repository": {head_repository: {full_name: "other/repo"}},
    "wrong-title": {display_title: title + " unrelated"}, "wrong-source-attempt": {run_attempt: 2},
    "wrong-dispatch-branch": {head_branch: "feature"},
  };
  const listRuns = async () => {}, listJobs = async () => {};
  let exactAttemptReads = 0;
  const github = {rest: {
    pulls: {get: async () => {
      reads += 1;
      const afterFinalGet = finalGetDrift && qualifiedAttemptReads >=
        (kind === "ordinary-final-get-cutoff-base-drift" ? 4 : 2);
      if (afterFinalGet) postAttemptIdentityReads++;
      if (kind === "ordinary-final-comparison-deadline" && qualifiedAttemptReads === 3) {
        now += 90 * 60 * 1000;
      }
      const moved = kind === "ordinary-final-base-drift" && qualifiedAttemptReads > 0 ||
        ["ordinary-final-get-base-drift", "ordinary-final-get-cutoff-base-drift"].includes(kind) && afterFinalGet;
      observedBaseMove ||= moved;
      observedAttemptMove ||= kind === "ordinary-final-attempt-drift" && qualifiedAttemptReads >= 2 ||
        kind === "ordinary-final-attempt-after-last-comparison" && qualifiedAttemptReads >= 3;
      return {data: {state: afterFinalGet && kind === "ordinary-final-get-closed" ? "closed" : "open",
        head: {sha: afterFinalGet && kind === "ordinary-final-get-head" ? "e".repeat(40) : head},
        base: {ref: kind === "stale-final" && reads > 3 ||
          afterFinalGet && kind === "ordinary-final-get-retarget" ? "other" : "develop", sha: moved ? movedBase : base},
        merge_commit_sha: moved ? movedMerge : merge}};
    }},
    git: {getRef: async ({ref}) => {
      if (ref.startsWith("tags/")) return currentClaim(ref, observedBaseMove ? movedMerge : merge);
      observedBaseMove ||= kind === "ordinary-final-get-ref-drift" && qualifiedAttemptReads >= 2;
      return {data: {ref: "refs/heads/develop", object: {sha: observedBaseMove ? movedBase : base}}};
    }},
    repos: {
      getCommit: async ({ref}) => ({data: {sha: ref, parents: [
        {sha: kind === "bad-parents" ? defaultSha : ref === movedMerge ? movedBase : base}, {sha: head}]}}),
      getContent: async ({ref, path}) => {
        refs.push(ref);
        assert.equal(path, source.path);
        if (kind === "unavailable-definition") throw Object.assign(new Error("definition unavailable"), {status: 404});
        const bytes = kind === "changed-definition" ? Buffer.concat([definition, Buffer.from("\n# altered")]) : definition;
        return {data: {type: "file", path, encoding: "base64", content: bytes.toString("base64"), size: bytes.length}};
      },
    },
    actions: {
      listWorkflowRuns: listRuns, listJobsForWorkflowRun: listJobs,
      listJobsForWorkflowRunAttempt: async ({run_id, attempt_number}) => {
        if (event === "repository_dispatch" && run_id === cancelledOriginal.id) {
          return {data: {total_count: 0, jobs: []}};
        }
        assert.equal(run_id, source.id); assert.equal(attempt_number, source.run_attempt);
        return {data: {total_count: 1, jobs: [job]}};
      },
      getWorkflow: async () => ({data: {id: 7, path: source.path, name: "Build Runtime Images"}}),
      getWorkflowRun: async () => {
        if (refs.length) qualifiedAttemptReads++;
        observedAttemptMove ||= kind === "ordinary-final-attempt-after-comparison-drift" && qualifiedAttemptReads >= 3;
        if (kind === "ordinary-final-attempt-deadline" && qualifiedAttemptReads === 3) {
          now += 90 * 60 * 1000;
        }
        return {data: {...source, run_attempt: kind === "newer-attempt" || observedAttemptMove ? 2 : 1}};
      },
    },
  }, request: async (route, input) => {
    assert.equal(route, "GET /repos/{owner}/{repo}/actions/runs/{run_id}/attempts/{attempt_number}");
    assert.equal(input.attempt_number, 1);
    exactAttemptReads++;
    if (kind === "transient-exact-attempt" && exactAttemptReads <= 4) {
      throw Object.assign(new Error("temporary exact-attempt lookup"), {status: 502});
    }
    if (event === "repository_dispatch" && input.run_id === cancelledOriginal.id) {
      return {data: cancelledOriginal};
    }
    assert.equal(input.run_id, source.id);
    if (ordinary) assert.equal(listedAttempt, 1, "attempt proof cannot precede complete typed list identity");
    // The first exact-attempt read classifies the cancelled original.
    if (kind === "sparse-exact-attempt-source" && exactAttemptReads === 2) {
      return {data: {...source, run_attempt: undefined}};
    }
    if (kind === "sparse-exact-attempt-status" && exactAttemptReads === 2) {
      return {data: {...source, status: undefined}};
    }
    return {data: {...source, ...(sourceMutations[kind] || {})}};
  }, paginate: async (method, input) => {
    assert.equal(method, "GET /repos/{owner}/{repo}/actions/runs/{run_id}/attempts/{attempt_number}/jobs");
    if (event === "repository_dispatch" && input.run_id === cancelledOriginal.id) return [];
    assert.equal(input.run_id, 42); assert.equal(input.attempt_number, 1);
    if (ordinary) assert.equal(listedAttempt, 1, "attempt jobs cannot precede complete typed list identity");
    snapshots++;
    const claimJobs = source.event === "repository_dispatch" ? [claimJobFor(source)] : [];
    if (kind === "ordinary-missing-smoke-step" || kind === "ordinary-delayed-smoke-step" && snapshots <= 2) {
      return [{...job, steps: job.steps.filter(step => step.name !== "Run credential-free full-stack smoke")}, ...claimJobs];
    }
    if (kind === "lagging-cleanup" && snapshots <= 2) {
      return [{...job, steps: job.steps.filter(step => step.name !== "Stop smoke stack")}];
    }
    if (kind === "lagging-terminal-guard" && snapshots <= 2) {
      return [{...job, steps: job.steps.map(step => step.name === "Require successful runtime smoke and authenticated cleanup"
        ? {...step, status: "in_progress", conclusion: null} : step)}];
    }
    if (kind === "transient-exact-job-list" && snapshots <= 4) {
      throw Object.assign(new Error("temporary exact-attempt jobs lookup"), {status: 502});
    }
    if (kind === "transient-canonical-job-list" && snapshots >= 2 && snapshots <= 5) {
      throw Object.assign(new Error("temporary canonical attempt jobs lookup"), {status: 502});
    }
    if (kind === "sparse-exact-job-snapshots" && snapshots === 2) {
      return [{...job, steps: job.steps.filter(step =>
        step.name !== "Known canonical transition PLAY failure with successful authenticated cleanup")}];
    }
    if (kind === "sparse-exact-cleanup" && snapshots === 2) {
      return [{...job, steps: job.steps.filter(step => step.name !== "Stop smoke stack")}];
    }
    if (kind === "sparse-exact-job-identity" && snapshots === 2) {
      return [{...job, run_id: undefined}];
    }
    if (kind === "cross-snapshot-changed-job-id" && snapshots === 2) {
      const changed = {...job, id: job.id + 1};
      changed.check_run_url = `https://api.github.com/repos/${repository}/check-runs/${changed.id}`;
      changed.url = `https://api.github.com/repos/${repository}/actions/jobs/${changed.id}`;
      changed.html_url = `https://github.com/${repository}/actions/runs/${changed.run_id}/job/${changed.id}`;
      return [changed];
    }
    const mutations = {
      "wrong-job-run": {run_id: 43}, "wrong-job-attempt": {run_attempt: 2},
      "wrong-job-head": {head_sha: "e".repeat(40)}, "wrong-check-url": {check_run_url: "https://example.com/check"},
      "failed-job": {conclusion: "failure"}, "pending-job": {status: "in_progress", conclusion: null},
    };
    return ["duplicate-jobs", "duplicate-attempt-jobs"].includes(kind)
      ? [job, {...job, id: 101}, ...claimJobs] : [{...job, ...(mutations[kind] || {})}, ...claimJobs];
  }};
  github.paginate.iterator = async function* (method, input) {
    assert.equal(method, listRuns);
    if (ordinary) {
      typedListReads++;
      if ((kind.startsWith("ordinary-cancelled-") || kind.startsWith("ordinary-timed-out-")) &&
          (!["ordinary-cancelled-replacement", "ordinary-timed-out-replacement"].includes(kind) || now < 61000)) {
        yield {data: [{...source, id: kind.endsWith("-chain") ? 41 + Math.floor((now - 1000) / 60000) : 41,
          conclusion: kind.startsWith("ordinary-timed-out-") ? "timed_out" : "cancelled", ...(kind.endsWith("-invalid-source")
            ? {head_repository: {full_name: "other/repo"}} : {})}]};
        return;
      }
      if (kind.startsWith("ordinary-list-conclusion-") && (typedListReads === 1 || kind.endsWith("-persistent") ||
          kind.endsWith("-invalid"))) {
        yield {data: [{...source, conclusion: kind.endsWith("-undefined") ? undefined
          : kind.endsWith("-persistent") ? typedListReads % 2 === 0 ? undefined : null
          : kind.endsWith("-invalid") ? listedConclusion : null,
          ...(kind.endsWith("-invalid-attempt") ? {run_attempt: 0} : {})}]};
        return;
      }
      if (Object.hasOwn(sparseAttempts, kind) && (typedListReads === 1 ||
          kind.startsWith("ordinary-persistent-") || kind.includes("invalid") ||
          kind.includes("zero") || kind.includes("negative") || kind.includes("fractional"))) {
        listedAttempt = sparseAttempts[kind];
        yield {data: [{...source, run_attempt: listedAttempt}]}; return;
      }
      listedAttempt = 1;
      if (typedListReads === 1 && kind === "ordinary-sparse-head") {
        yield {data: [{...source, head_sha: undefined}]}; return;
      }
    }
    if (event === "repository_dispatch" && input.event === "pull_request") {
      yield {data: [cancelledOriginal]}; return;
    }
    yield {data: [source]};
  };
  const clock = {now: () => now, parse: Date.parse};
  await execute(github, context, {info: message => infos.push(message), warning: () => {}, setFailed: message => failures.push(message)},
    clock, (callback, duration) => {now += duration; waitedMillis += duration; queueMicrotask(callback);}, require);
  return {failures, refs, infos, snapshots, exactAttemptReads, observedBaseMove, observedAttemptMove, waitedMillis,
    typedListReads, postAttemptIdentityReads};
}
(async () => {
  for (const event of ["pull_request", "repository_dispatch"]) {
    const success = await scenario("success", event);
    assert.deepEqual(success.failures, []);
    assert.deepEqual(success.refs, event === "pull_request" ? [] : [defaultSha],
      "typed refresh definition must come from its current source revision; native PR proof remains step-based");
  }
  assert.deepEqual((await scenario("legacy-positive")).failures, []);
  for (const kind of ["marker-missing", "marker-success", "legacy-missing", "not-required", "step-skipped", "wrong-repository", "wrong-workflow",
     "wrong-path", "wrong-event", "wrong-head", "wrong-head-repository", "wrong-title", "wrong-source-attempt", "failed-smoke-step", "failed-run",
     "changed-definition", "unavailable-definition", "wrong-job-run", "wrong-job-head",
     "wrong-check-url", "failed-job", "pending-job", "duplicate-jobs", "duplicate-attempt-jobs", "newer-attempt", "bad-parents"]) {
    assert.equal((await scenario(kind, "repository_dispatch")).failures.length, 1,
      `${kind} must not supply successful current typed refresh proof`);
  }
  assert.equal((await scenario("wrong-dispatch-branch", "repository_dispatch")).failures.length, 1);
  const stale = await scenario("stale-final");
  assert.deepEqual(stale.failures, [], "obsolete gate exits without publishing proof for changed base ref");
  for (const kind of ["lagging-cleanup", "lagging-terminal-guard"]) {
    const result = await scenario(kind, "repository_dispatch");
    assert.deepEqual(result.failures, [], `${kind} must wait for exact terminal step evidence to converge`);
    assert(result.snapshots >= 4 && result.waitedMillis > 0, `${kind} retries only after a bounded pause`);
  }
  for (const kind of ["transient-exact-attempt", "transient-exact-job-list",
    "transient-canonical-job-list", "sparse-exact-attempt-source", "sparse-exact-attempt-status",
    "sparse-exact-job-snapshots", "sparse-exact-cleanup", "sparse-exact-job-identity"]) {
    const result = await scenario(kind, "repository_dispatch");
    assert.deepEqual(result.failures, [], `${kind} remains pending until fresh exact-attempt proof is available`);
    assert(result.snapshots >= 2 && result.waitedMillis > 0, `${kind} retries within the existing proof budget`);
    if (kind === "transient-exact-attempt") assert(result.exactAttemptReads >= 5);
    if (kind.startsWith("sparse-exact-attempt-")) assert(result.exactAttemptReads >= 3);
  }
  for (const kind of ["replacement-omitted-job-attempt", "replacement-omitted-job-attempt-rounded-start"]) {
    const omittedAttempt = await scenario(kind, "repository_dispatch");
    assert.deepEqual(omittedAttempt.failures, [], kind);
    assert.equal(omittedAttempt.waitedMillis, 0, "exact attempt timestamps qualify an ordinary replacement");
    assert(omittedAttempt.snapshots >= 2, "the omitted attempt must reach the ordinary exact-attempt verifier");
  }
  for (const kind of ["replacement-omitted-job-attempt-outside-interval", "wrong-job-attempt"]) {
    const result = await scenario(kind, "repository_dispatch");
    assert.equal(result.waitedMillis, 0);
    assert.equal(result.failures.length, 1);
    assert.match(result.failures[0], /Cancelled runtime replacement has contradictory identity/, kind);
  }
  const changedJobId = await scenario("cross-snapshot-changed-job-id", "repository_dispatch");
  assert.equal(changedJobId.failures.length, 1,
    "a job ID that changes between exact-attempt snapshots is contradictory, not a successful proof");
  assert.match(changedJobId.failures[0], /Cancelled runtime replacement has contradictory identity/);
  const ordinary = await scenario("ordinary-stable", "repository_dispatch");
  assert.deepEqual(ordinary.failures, [], "unchanged ordinary typed proof passes");
  assert.equal(ordinary.waitedMillis, 0);
  const lateOrdinary = await scenario("ordinary-final-attempt-deadline", "repository_dispatch");
  assert.equal(lateOrdinary.waitedMillis, 0);
  assert.equal(lateOrdinary.failures.length, 1);
  assert.match(lateOrdinary.failures[0], /^Timed out waiting for the exact runtime-images/,
    "an exact final attempt result after the overall deadline cannot pass the gate");
  const lateComparison = await scenario("ordinary-final-comparison-deadline", "repository_dispatch");
  assert.equal(lateComparison.waitedMillis, 0);
  assert.equal(lateComparison.failures.length, 1);
  assert.match(lateComparison.failures[0], /^Timed out waiting for the exact runtime-images/,
    "an exact final comparison after the overall deadline cannot pass the gate");
  assert.equal(ordinary.infos.some(message => message.startsWith("Stopping stale smoke gate before accepting full-stack proof ")), false,
    "unchanged proof clears without the obsolete identity message");
  const delayedSmoke = await scenario("ordinary-delayed-smoke-step", "repository_dispatch");
  assert.deepEqual(delayedSmoke.failures, []);
  assert.equal(delayedSmoke.waitedMillis, 0, "the fingerprinted native terminal guard attests an omitted smoke row");
  const missingSmoke = await scenario("ordinary-missing-smoke-step", "repository_dispatch");
  assert.deepEqual(missingSmoke.failures, []);
  assert.equal(missingSmoke.waitedMillis, 0, "an omitted smoke row is allowed only with complete canonical native proof");
  for (const kind of ["ordinary-duplicate-smoke-step", "ordinary-failed-smoke-step", "ordinary-skipped-smoke-step",
    "ordinary-omitted-smoke-failed-cleanup"]) {
    const invalidSmoke = await scenario(kind, "repository_dispatch");
    assert.equal(invalidSmoke.failures.length, 1, `${kind} is not ordinary runtime proof`);
    assert.equal(invalidSmoke.waitedMillis, 0, `${kind} is terminal, not delayed metadata`);
  }
  for (const ending of ["cancelled", "timed-out"]) {
    const replacement = await scenario(`ordinary-${ending}-replacement`, "repository_dispatch");
    assert.deepEqual(replacement.failures, [], "a newer exact typed producer can replace a known cancellation or timeout");
    assert.equal(replacement.waitedMillis, 60000);
    for (const suffix of ["no-replacement", "chain"]) {
      const unusable = await scenario(`ordinary-${ending}-${suffix}`, "repository_dispatch");
      assert.deepEqual(unusable.failures,
        ["Cancelled or timed-out typed runtime producer has no newer exact producer within the recovery allowance."]);
      assert.equal(unusable.waitedMillis, 45 * 60000, "more unusable producers cannot renew the same tuple's recovery budget");
      assert.equal(unusable.exactAttemptReads, 0, "cancelled/timed-out attempts supply no successful proof");
    }
    const ambiguous = await scenario(`ordinary-${ending}-invalid-source`, "repository_dispatch");
    assert.deepEqual(ambiguous.failures, ["Cancelled or timed-out typed runtime producer has an invalid source identity."]);
    assert.equal(ambiguous.waitedMillis, 0);
  }
  for (const suffix of ["null", "undefined"]) {
    const sparse = await scenario(`ordinary-list-conclusion-${suffix}`, "repository_dispatch");
    assert.deepEqual(sparse.failures, []);
    assert.equal(sparse.typedListReads, 2, "completed typed rows must be re-listed before routing by conclusion");
    assert.equal(sparse.waitedMillis, 15000);
    assert(sparse.exactAttemptReads > 0 && sparse.snapshots > 0);
  }
  const persistentConclusion = await scenario("ordinary-list-conclusion-persistent", "repository_dispatch");
  assert.deepEqual(persistentConclusion.failures,
    ["Completed typed runtime producer lacks a conclusion within the snapshot convergence allowance."]);
  assert.equal(persistentConclusion.waitedMillis, 120000, "null/absent alternation cannot reset the snapshot bound");
  assert.equal(persistentConclusion.exactAttemptReads, 0);
  assert.equal(persistentConclusion.snapshots, 0, "job proof cannot fill a missing run-list conclusion");
  const invalidSparseAttempt = await scenario("ordinary-list-conclusion-invalid-attempt", "repository_dispatch");
  assert.deepEqual(invalidSparseAttempt.failures, ["Typed runtime smoke producer lacks an exact attempt."]);
  assert.equal(invalidSparseAttempt.waitedMillis, 0);
  for (const conclusion of ["", false, 0, {}, "neutral", "unknown"]) {
    const invalid = await scenario("ordinary-list-conclusion-invalid", "repository_dispatch", conclusion);
    assert.equal(invalid.failures.length, 1, "an explicit invalid conclusion is not sparse metadata");
    assert.equal(invalid.waitedMillis, 0);
    assert.equal(invalid.exactAttemptReads, 0);
    assert.equal(invalid.snapshots, 0);
  }
  const sparseHead = await scenario("ordinary-sparse-head", "repository_dispatch");
  assert.deepEqual(sparseHead.failures, [], "a temporarily missing typed list head waits for a complete run row");
  assert(sparseHead.waitedMillis > 0);
  for (const kind of ["ordinary-missing-attempt", "ordinary-null-attempt"]) {
    const sparse = await scenario(kind, "repository_dispatch");
    assert.deepEqual(sparse.failures, [], `${kind} must re-list before reading exact attempt proof`);
    assert.equal(sparse.typedListReads, 2);
    assert.equal(sparse.waitedMillis, 15000);
    assert(sparse.snapshots > 0 && sparse.exactAttemptReads > 0);
  }
  for (const kind of ["ordinary-persistent-missing-attempt", "ordinary-persistent-null-attempt"]) {
    const sparse = await scenario(kind, "repository_dispatch");
    assert.equal(sparse.failures.length, 1);
    assert.match(sparse.failures[0], /without the typed run-list attempt or head SHA/);
    assert.equal(sparse.waitedMillis, 120000, "sparse list identity retains the existing snapshot allowance");
    assert.equal(sparse.snapshots, 0);
    assert.equal(sparse.exactAttemptReads, 0);
  }
  for (const kind of ["ordinary-invalid-attempt", "ordinary-zero-attempt", "ordinary-negative-attempt", "ordinary-fractional-attempt"]) {
    const invalid = await scenario(kind, "repository_dispatch");
    assert.deepEqual(invalid.failures, ["Typed runtime smoke producer lacks an exact attempt."]);
    assert.equal(invalid.waitedMillis, 0);
    assert.equal(invalid.snapshots, 0);
    assert.equal(invalid.exactAttemptReads, 0);
  }
  for (const kind of ["ordinary-final-base-drift", "ordinary-final-attempt-drift", "ordinary-final-attempt-after-comparison-drift",
    "ordinary-final-attempt-after-last-comparison"]) {
    const moved = await scenario(kind, "repository_dispatch");
    assert(kind.endsWith("base-drift") ? moved.observedBaseMove : moved.observedAttemptMove);
    assert.equal(moved.failures.length, 1);
    assert.match(moved.failures[0], /^Timed out waiting for the exact runtime-images/);
  }
  const finalGetBase = await scenario("ordinary-final-get-base-drift", "repository_dispatch");
  assert(finalGetBase.observedBaseMove && finalGetBase.postAttemptIdentityReads > 0);
  assert.equal(finalGetBase.failures.length, 1);
  assert.match(finalGetBase.failures[0], /^Timed out waiting for the exact runtime-images/,
    "base movement between source observations cannot accept the old typed proof");
  const finalCutoffBase = await scenario("ordinary-final-get-cutoff-base-drift", "repository_dispatch");
  assert(finalCutoffBase.observedBaseMove && finalCutoffBase.postAttemptIdentityReads > 0);
  assert.match(finalCutoffBase.failures[0], /^Timed out waiting for the exact runtime-images/,
    "base movement during the last attempt observation blocks the old typed proof");
  const finalGetRef = await scenario("ordinary-final-get-ref-drift", "repository_dispatch");
  assert(finalGetRef.observedBaseMove && finalGetRef.postAttemptIdentityReads > 0);
  assert.equal(finalGetRef.failures.length, 1);
  assert.match(finalGetRef.failures[0], /^Timed out waiting for the exact runtime-images/,
    "base ref movement must refuse old proof even when GitHub PR comparison metadata lags");
  for (const change of ["closed", "head", "retarget"]) {
    const obsolete = await scenario(`ordinary-final-get-${change}`, "repository_dispatch");
    assert(obsolete.postAttemptIdentityReads > 0, `${change} during the final GET must reach the repeated PR fence`);
    assert.deepEqual(obsolete.failures, [], "obsolete gates exit rather than failing the new PR identity");
    assert.ok(obsolete.infos.includes(
      `Stopping stale smoke gate before accepting full-stack proof develop@${base}...${head}; ` +
      `current PR state/base/head is ${change === "closed" ? "closed" : "open"}/` +
      `${change === "retarget" ? "other" : "develop"}/${change === "head" ? "e".repeat(40) : head}`
    ), `${change} must exit through the existing obsolete identity diagnostic, not silently accept proof`);
  }
  console.log("Smoke producer contract passed: native outcomes, exact immutable definition/attempt, legacy proof and fail-closed cases");
})().catch(error => {console.error(error); process.exitCode = 1;});
NODE

cat >"$tmp_dir/gh" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
count_file="${GH_RETRY_COUNT_FILE:?}"
if [[ "${GH_SCENARIO:-}" == attempt-fallback-* ]]; then
  python3 - "${GH_SCENARIO}" "$@" <<'ATTEMPT_FALLBACK_FIXTURE'
import json
import os
import sys

scenario = sys.argv[1]
args = sys.argv[2:]
endpoint = next(argument for argument in args if argument.startswith("/repos/"))
if os.environ.get("GH_CALL_COUNT_DIR"):
    from pathlib import Path
    Path(os.environ["GH_CALL_COUNT_DIR"]).mkdir(parents=True, exist_ok=True)
    if "/actions/runs/" in endpoint and "/attempts/" in endpoint:
        with (Path(os.environ["GH_CALL_COUNT_DIR"]) / "attempt-endpoints").open("a") as stream:
            stream.write(endpoint + "\n")
    if scenario == "attempt-fallback-recovery-limit" and "/actions/jobs/" in endpoint:
        with (Path(os.environ["GH_CALL_COUNT_DIR"]) / "candidate-direct-jobs").open("a") as stream:
            stream.write(endpoint + "\n")
repo = "example/firemud"
head = "a" * 40
base = "b" * 40
title = f"CI — Validation pr-123 base-{base} head-{head}"
attempt = 2 if "attempt-two" in scenario else 1
if scenario == "attempt-fallback-newer-failure":
    ids = [100, 101]
elif scenario == "attempt-fallback-recovery-limit":
    ids = [100, 101, 102, 103]
else:
    ids = [100]
rows = []
for index, identity in enumerate(ids):
    conclusion = "failure" if identity == 101 else "success"
    start = f"2026-07-30T0{index + 1}:00:00Z"
    finish = f"2026-07-30T0{index + 1}:30:00Z"
    rows.append({"app": {"slug": "github-actions"}, "name": "Validation Gate", "id": identity,
                 "details_url": f"https://github.com/{repo}/actions/runs/{identity}/job/{identity}",
                 "status": "completed", "conclusion": conclusion, "completed_at": finish,
                 "started_at": start, "created_at": start})
if endpoint.endswith("/actions/workflows/ci.yml"):
    result = {"id": 42, "name": "CI — Validation", "path": ".github/workflows/ci.yml"}
elif endpoint.endswith(f"/commits/{head}/check-runs"):
    result = [{"total_count": len(rows), "check_runs": rows}]
elif "/actions/runs/" in endpoint and endpoint.endswith(f"/attempts/{attempt}/jobs"):
    call_number = 1
    if os.environ.get("GH_CALL_COUNT_DIR"):
        from pathlib import Path
        Path(os.environ["GH_CALL_COUNT_DIR"]).mkdir(parents=True, exist_ok=True)
        call_file = Path(os.environ["GH_CALL_COUNT_DIR"]) / f"attempt-jobs-{endpoint.split('/actions/runs/')[1].split('/')[0]}-{attempt}"
        call_number = int(call_file.read_text()) + 1 if call_file.exists() else 1
        call_file.write_text(str(call_number))
    assert "per_page=100" in args and "--paginate" not in args and "--slurp" not in args, args
    assert scenario != "attempt-fallback-known-skipped", "known preservation evidence must stay on the ordinary path"
    identity = int(endpoint.split("/actions/runs/")[1].split("/")[0])
    candidate = next(row for row in rows if row["id"] == identity)
    index = ids.index(identity)
    steps = [{"name": "Preserve successful required gate on metadata-only edit", "status": "completed",
              "conclusion": "skipped" if scenario != "attempt-fallback-metadata" else "success"}]
    job = {"id": identity, "run_id": identity,
           "run_attempt": 1 if scenario == "attempt-fallback-attempt-two-mismatch" else attempt, "head_sha": head, "head_branch": "proof-branch",
           "workflow_name": "CI — Validation", "name": "Validation Gate", "status": "completed",
           "conclusion": candidate["conclusion"], "created_at": candidate["created_at"],
           "started_at": candidate["started_at"], "completed_at": candidate["completed_at"],
           "html_url": candidate["details_url"], "check_run_url": f"https://api.github.com/repos/{repo}/check-runs/{identity}",
           "steps": steps}
    if scenario == "attempt-fallback-empty":
        job["steps"] = []
    if scenario == "attempt-fallback-no-steps":
        job.pop("steps")
    if scenario == "attempt-fallback-wrong-check-url":
        job["check_run_url"] = f"https://api.github.com/repos/{repo}/check-runs/999"
    if scenario == "attempt-fallback-duplicate":
        result = {"total_count": 2, "jobs": [job, dict(job)]}
    elif scenario == "attempt-fallback-malformed":
        result = {"total_count": "1", "jobs": [job]}
    elif scenario == "attempt-fallback-oversized":
        others = [{"id": 1000 + index, "run_id": identity, "run_attempt": 1, "head_sha": head, "head_branch": "proof-branch",
                   "workflow_name": "CI — Validation", "name": f"Build and Test (module-{index:03d})",
                   "status": "completed", "conclusion": "success",
                   "check_run_url": f"https://api.github.com/repos/{repo}/check-runs/{1000 + index}"}
                  for index in range(100)]
        result = {"total_count": 101, "jobs": [job, *others]}
    elif scenario == "attempt-fallback-incomplete":
        result = {"total_count": 2, "jobs": [job]}
    else:
        if scenario == "attempt-fallback-wrong-attempt":
            job["run_attempt"] = 2
        if scenario == "attempt-fallback-wrong-head":
            job["head_sha"] = "d" * 40
        if scenario == "attempt-fallback-wrong-workflow":
            job["workflow_name"] = "Security Checks"
        result = {"total_count": 1, "jobs": [job]}
elif "/actions/runs/" in endpoint and "/attempts/" in endpoint:
    identity = int(endpoint.split("/actions/runs/")[1].split("/")[0])
    if scenario == "attempt-fallback-attempt-two-api-error":
        raise SystemExit(31)
    result = {"id": identity, "workflow_id": 42,
              "run_attempt": 1 if scenario == "attempt-fallback-attempt-two-mismatch" else attempt, "name": "CI — Validation",
              "path": ".github/workflows/ci.yml", "head_sha": head, "head_branch": "proof-branch", "display_title": title,
              "repository": {"full_name": repo}, "head_repository": {"full_name": repo}, "event": "pull_request",
              "status": "completed",
              "pull_requests": [{"number": 123, "base": {"sha": base}, "head": {"sha": head}}]}
    if scenario == "attempt-fallback-stale-tuple":
        result["display_title"] = result["display_title"].replace(base, "c" * 40)
elif "/actions/runs/" in endpoint:
    identity = int(endpoint.rsplit("/", 1)[1])
    result = {"id": identity, "workflow_id": 42, "run_attempt": attempt, "name": "CI — Validation",
              "path": ".github/workflows/ci.yml", "head_sha": head, "head_branch": "proof-branch", "display_title": title,
              "repository": {"full_name": repo}, "head_repository": {"full_name": repo}, "event": "pull_request",
              "pull_requests": [{"number": 123, "base": {"sha": base}, "head": {"sha": head}}]}
elif "/actions/jobs/" in endpoint:
    identity = int(endpoint.rsplit("/", 1)[1])
    candidate = next(row for row in rows if row["id"] == identity)
    result = {"id": identity, "run_id": identity, "run_attempt": attempt, "head_sha": head,
              "workflow_name": "CI — Validation", "name": "Validation Gate", "status": "completed",
              "conclusion": candidate["conclusion"], "check_run_url": f"https://api.github.com/repos/{repo}/check-runs/{identity}",
              "steps": []}
    if scenario == "attempt-fallback-known-skipped":
        result["steps"] = [
            {"name": "Preserve successful required gate on metadata-only edit", "status": "completed", "conclusion": "skipped"},
        ]
    if scenario == "attempt-fallback-duplicate-direct":
        result["steps"] = [
            {"name": "Preserve successful required gate on metadata-only edit", "status": "completed", "conclusion": "skipped"},
            {"name": "Preserve successful required gate on metadata-only edit", "status": "completed", "conclusion": "failure"},
        ]
    if scenario == "attempt-fallback-malformed-direct":
        result["steps"] = "unavailable"
elif "/check-runs/" in endpoint:
    identity = int(endpoint.rsplit("/", 1)[1])
    candidate = next(row for row in rows if row["id"] == identity)
    result = {"id": identity, "app": {"id": 15368, "slug": "github-actions"}, "head_sha": head,
              "name": "Validation Gate", "status": "completed", "conclusion": candidate["conclusion"],
              "details_url": candidate["details_url"], "started_at": candidate["started_at"],
              "completed_at": candidate["completed_at"]}
    if scenario == "attempt-fallback-wrong-app":
        result["app"]["id"] = 1
    if scenario == "attempt-fallback-wrong-check-details":
        result["details_url"] += "?changed=true"
else:
    raise AssertionError(endpoint)
print(json.dumps(result))
ATTEMPT_FALLBACK_FIXTURE
  exit 0
fi
if [[ "${GH_SCENARIO:-}" == cancellation-* ]]; then
  python3 - "$GH_SCENARIO" "$@" <<'CANCELLATION_FIXTURE'
import copy
import json
import os
import sys
scenario = sys.argv[1]
endpoint = next(argument for argument in sys.argv[2:] if argument.startswith("/repos/"))
head, base = os.environ["HEAD_SHA"], os.environ["BASE_SHA"]
repo = os.environ["GITHUB_REPOSITORY"]
title = f"CI — Validation pr-{os.environ['PR_NUMBER']} base-{base} head-{head}"
names = ["Detect CI-Relevant Changes", "GitHub Workflow Lint", "Buf Generation", "Dev Tools README Contract",
         "Build and Test ($" + "{{ matrix.module }} / $" + "{{ matrix.partition }})",
         "Build and Test (account-service / $" + "{{ matrix.partition }})",
         "Build and Test (world-management-service / $" + "{{ matrix.partition }})",
         "Build and Test (game-session-service / $" + "{{ matrix.partition }})", "Metrics Cardinality Policy Check", "Flyway Migration Sanity Checks",
         "gRPC Transport Configuration Sanity Checks", "PostgreSQL Runtime Upgrade Proof", "Validate Documentation",
         "YAML Lint", "Dockerfile Lint", "Helm Render Validation", "Helm Chart Lint", "Python Script Validation",
         "ShellCheck", "Frontend Checks", "Dev Tool Contract Checks", "Helm Transaction Proof",
         "Account Coverage Aggregate", "Game Session Coverage Aggregate", "World Coverage Aggregate", "Validation Gate"]
# Retain the exact old 26-job inventory; the new split adds exactly one name.
if scenario.startswith("cancellation-dev-tool-"):
    names.insert(-1, "Dev Tool Validation Contracts")
def step(name, conclusion):
    return {"name": name, "status": "completed", "conclusion": conclusion}
# Exact split-matrix cancellation shape: prerequisites never reached a step;
# slow-service aggregation prerequisites were skipped without running,
# while the always() gate failed only its enforcement step after cancellation.
jobs = [{"id": 500 + index, "run_id": 100, "run_attempt": 1, "head_sha": head,
         "name": name, "workflow_name": "CI — Validation", "status": "completed",
         "conclusion": "cancelled", "steps": [],
         "html_url": f"https://github.com/{repo}/actions/runs/100/job/{500 + index}",
         "check_run_url": f"https://api.github.com/repos/{repo}/check-runs/{600 + index}"}
        for index, name in enumerate(names)]
aggregate = next(job for job in jobs if job["name"] == "Account Coverage Aggregate")
aggregate["conclusion"] = "skipped"
game_session_aggregate = next(job for job in jobs if job["name"] == "Game Session Coverage Aggregate")
game_session_aggregate["conclusion"] = "skipped"
gate = jobs[-1]
gate["conclusion"] = "failure"
gate["steps"] = [step("Set up job", "success"), step("Pre Harden runner", "success"),
                 step("Harden runner", "success"), step("Check out required-gate action", "skipped"),
                 step("Preserve successful required gate on metadata-only edit", "skipped"),
                 step("Publish pending required gate status", "skipped"),
                 step("Report dependency-deferred required gate", "skipped"),
                 step("Enforce validation success", "failure"), step("Post Harden runner", "success"),
                 step("Complete job", "success")]
if scenario.startswith("cancellation-dev-tool-"):
    gate["steps"].append(step("Declare dev tool contract split", "skipped"))
if scenario == "cancellation-dev-tool-duplicate-marker":
    gate["steps"].append(step("Declare dev tool contract split", "skipped"))
if scenario == "cancellation-old-shape":
    jobs = [job for job in jobs if job["name"] not in (
        "Build and Test (account-service / $" + "{{ matrix.partition }})",
        "Build and Test (game-session-service / $" + "{{ matrix.partition }})")]
if scenario == "cancellation-partial-new-shape":
    jobs = [job for job in jobs if job["name"] !=
            "Build and Test (game-session-service / $" + "{{ matrix.partition }})"]
if scenario == "cancellation-pre-world-shape":
    jobs = [job for job in jobs if job["name"] not in (
        "Build and Test (world-management-service / $" + "{{ matrix.partition }})",
        "World Coverage Aggregate")]
if scenario == "cancellation-world-missing-partition":
    jobs = [job for job in jobs if job["name"] !=
            "Build and Test (world-management-service / $" + "{{ matrix.partition }})"]
if scenario == "cancellation-world-aggregate-executed":
    world = next(job for job in jobs if job["name"] == "World Coverage Aggregate")
    world["steps"] = [step("Verify complete World partition and report union", "success")]
if scenario == "cancellation-world-aggregate-failed":
    world = next(job for job in jobs if job["name"] == "World Coverage Aggregate")
    world["conclusion"] = "failure"
if scenario == "cancellation-real-failure":
    jobs[1]["conclusion"] = "failure"
    jobs[1]["steps"] = [step("Run lint", "failure")]
if scenario == "cancellation-hidden-step-failure":
    jobs[1]["steps"] = [step("Assert", "failure")]
if scenario == "cancellation-executed-check":
    jobs[1]["steps"] = [step("Assert", "success")]
if scenario == "cancellation-gate-other-failure":
    gate["steps"][2]["conclusion"] = "failure"
if scenario == "cancellation-unknown-assertion":
    jobs[1]["steps"] = [step("Assert", "unknown")]
if scenario == "cancellation-timed-out":
    jobs[1]["conclusion"] = "timed_out"
if scenario == "cancellation-action-required":
    jobs[1]["conclusion"] = "action_required"
if scenario == "cancellation-metadata":
    gate["steps"][4]["conclusion"] = "failure"
if scenario == "cancellation-aggregate-executed":
    aggregate["steps"] = [step("Verify complete Account partition and report union", "success")]
if scenario == "cancellation-aggregate-failed":
    aggregate["conclusion"] = "failure"
    aggregate["steps"] = [step("Verify complete Account partition and report union", "failure")]
if scenario == "cancellation-game-session-aggregate-executed":
    game_session_aggregate["steps"] = [step("Verify complete Game Session partition and report union", "success")]
if scenario == "cancellation-game-session-aggregate-failed":
    game_session_aggregate["conclusion"] = "failure"
    game_session_aggregate["steps"] = [step("Verify complete Game Session partition and report union", "failure")]
if scenario == "cancellation-dev-tool-real-failure":
    sibling = next(job for job in jobs if job["name"] == "Dev Tool Validation Contracts")
    sibling["conclusion"] = "failure"
    sibling["steps"] = [step("Validate dev tool validation contracts", "failure")]
if scenario == "cancellation-dev-tool-executed":
    next(job for job in jobs if job["name"] == "Dev Tool Validation Contracts")["steps"] = [step("Set up Python", "success")]
if scenario == "cancellation-dev-tool-skipped":
    next(job for job in jobs if job["name"] == "Dev Tool Validation Contracts")["conclusion"] = "skipped"
run = {"id": 100, "workflow_id": 42, "run_attempt": 1, "name": "CI — Validation",
       "path": ".github/workflows/ci.yml", "head_sha": head, "display_title": title,
       "repository": {"full_name": repo}, "event": "pull_request", "pull_requests": [],
       "status": "completed", "conclusion": "cancelled"}
def check(job):
    return {"id": int(job["check_run_url"].rsplit("/", 1)[1]), "app": {"slug": "github-actions", "id": 15368},
            "name": job["name"], "head_sha": head, "details_url": job["html_url"],
            "status": job["status"], "conclusion": job["conclusion"],
            "started_at": "2026-07-30T01:00:00Z", "completed_at": "2026-07-30T02:00:00Z"}
if endpoint.endswith("/actions/workflows/ci.yml"):
    output = {"id": 42, "name": "CI — Validation", "path": ".github/workflows/ci.yml"}
elif endpoint.endswith("/commits/" + head + "/check-runs"):
    with open(os.environ["GH_RETRY_COUNT_FILE"], "w") as stream:
        stream.write("1")
    checks = [check(gate)]
    if scenario in ("cancellation-pending", "cancellation-recovery", "cancellation-older-success"):
        replacement = check(gate)
        replacement.update(id=420, details_url=f"https://github.com/{repo}/actions/runs/101/job/221",
                           status="queued", conclusion=None, started_at=None, completed_at=None)
        if os.environ.get("GH_CANCELLATION_RECOVERED") == "true" or scenario == "cancellation-older-success":
            replacement.update(status="completed", conclusion="success", started_at="2026-07-30T03:00:00Z",
                               completed_at="2026-07-30T04:00:00Z" if scenario != "cancellation-older-success" else "2026-07-30T00:30:00Z")
        checks.append(replacement)
    output = [{"total_count": len(checks), "check_runs": checks}]
elif endpoint.endswith("/actions/jobs/220"):
    output = gate
elif endpoint.endswith("/actions/jobs/221"):
    output = copy.deepcopy(gate)
    output.update(id=221, run_id=101, check_run_url=f"https://api.github.com/repos/{repo}/check-runs/420")
    output["steps"][4]["conclusion"] = "skipped"
elif "/actions/jobs/" in endpoint:
    job_id = int(endpoint.rsplit("/", 1)[1])
    output = copy.deepcopy(next(job for job in jobs if job["id"] == job_id))
elif "/attempts/1/jobs" in endpoint:
    snapshot = copy.deepcopy(jobs)
    if scenario == "cancellation-partial":
        snapshot.pop(0)
    if scenario == "cancellation-wrong-attempt":
        snapshot[0]["run_attempt"] = 2
    if scenario == "cancellation-wrong-head":
        snapshot[0]["head_sha"] = "c" * 40
    if scenario == "cancellation-duplicate":
        snapshot[0] = snapshot[1]
    if scenario == "cancellation-missing-steps":
        del snapshot[0]["steps"]
    if scenario == "cancellation-dev-tool-wrong-name":
        snapshot[-2]["name"] = "Unknown Contract Checks"
    if scenario == "cancellation-dev-tool-duplicate-name":
        snapshot[-2]["name"] = "Dev Tool Contract Checks"
    if scenario == "cancellation-dev-tool-missing-sibling":
        snapshot = [job for job in snapshot if job["name"] != "Dev Tool Validation Contracts"]
    if scenario == "cancellation-dev-tool-missing-original":
        snapshot = [job for job in snapshot if job["name"] != "Dev Tool Contract Checks"]
    if scenario == "cancellation-dev-tool-missing-other":
        snapshot = [job for job in snapshot if job["name"] != "ShellCheck"]
    if scenario == "cancellation-dev-tool-extra-name":
        extra = copy.deepcopy(snapshot[-2])
        extra.update(id=900, name="Unknown Contract Checks")
        snapshot.append(extra)
    output = [{"total_count": len(snapshot), "jobs": snapshot}]
elif "/check-runs/" in endpoint:
    output = check(next(job for job in jobs if job["check_run_url"].endswith("/" + endpoint.rsplit("/", 1)[1])))
    if scenario == "cancellation-wrong-app":
        output["app"]["id"] = 1
    if scenario == "cancellation-check-conflict":
        output["conclusion"] = "success"
elif "/actions/runs/" in endpoint:
    output = copy.deepcopy(run)
    if endpoint.endswith("/101"):
        output.update(id=101, conclusion=None, status="queued")
    if scenario == "cancellation-run-conflict" and "/attempts/" in endpoint:
        output["display_title"] = "unbound"
    if scenario in ("cancellation-later-attempt", "cancellation-later-attempt-failed-source"):
        # Latest run is attempt 2; candidate gate belongs to retained attempt 1.
        if "/attempts/" not in endpoint:
            output.update(run_attempt=2, conclusion="success")
        elif scenario == "cancellation-later-attempt-failed-source":
            output["conclusion"] = "failure"
else:
    raise AssertionError(endpoint)
print(json.dumps(output))
CANCELLATION_FIXTURE
  exit 0
fi
if [[ -n "${GH_CALL_COUNT_DIR:-}" ]]; then
  mkdir -p "$GH_CALL_COUNT_DIR"
fi
if [[ "$*" == *"/actions/workflows/${EXPECTED_WORKFLOW_FILE}/runs"* ]]; then
  if [[ "$*" == *"head_sha="* || "$*" != *"event=pull_request"* ||
    "$*" != *"--paginate"* || "$*" != *"--slurp"* ]]; then
    echo "simulated active workflow lookup used a branch-tip filter or omitted event/pagination" >&2
    exit 90
  fi
  active_status=""
  for argument in "$@"; do
    case "$argument" in
      status=*) active_status="${argument#status=}" ;;
    esac
  done
  case "$active_status" in
    in_progress|queued|requested|waiting|pending) ;;
    *)
      echo "simulated active workflow lookup omitted a single supported status filter" >&2
      exit 90
      ;;
  esac
  if [[ -n "${GH_CALL_COUNT_DIR:-}" ]]; then
    active_call_file="$GH_CALL_COUNT_DIR/active-$active_status"
    active_call_count=0
    [[ -f "$active_call_file" ]] && active_call_count="$(<"$active_call_file")"
    printf '%s' "$((active_call_count + 1))" >"$active_call_file"
  fi
  case "${GH_SCENARIO:-}" in
    active-workflow-delayed-gate|active-workflow-late-arrival|active-workflow-wrong-base|active-workflow-metadata-only|active-workflow-mismatched-tuple)
      if [[ "${GH_SCENARIO}" == "active-workflow-late-arrival" &&
        "$(<"$count_file")" -ne 92 ]]; then
        printf '[{"workflow_runs":[]} ]\n'
        exit 0
      fi
      if [[ "$active_status" != "in_progress" ]]; then
        printf '[{"workflow_runs":[]} ]\n'
        exit 0
      fi
      display_title="CI — Validation pr-${PR_NUMBER} base-${BASE_SHA} head-${HEAD_SHA}"
      [[ "${GH_SCENARIO}" == "active-workflow-wrong-base" ]] && display_title="CI — Validation pr-${PR_NUMBER} base-cccccccccccccccccccccccccccccccccccccccc head-${HEAD_SHA}"
      run_head_sha="${HEAD_SHA}"
      pull_requests='[]'
      if [[ "${GH_SCENARIO}" == "active-workflow-delayed-gate" ||
        "${GH_SCENARIO}" == "active-workflow-late-arrival" ]]; then
        # GitHub may report the synthetic merge SHA for pull_request runs;
        # the populated PR tuple remains the authoritative identity.
        run_head_sha=eeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeeee
        pull_requests="[{\"number\":${PR_NUMBER},\"base\":{\"sha\":\"${BASE_SHA}\"},\"head\":{\"sha\":\"${HEAD_SHA}\"}}]"
      elif [[ "${GH_SCENARIO}" == "active-workflow-mismatched-tuple" ]]; then
        pull_requests="[{\"number\":${PR_NUMBER},\"base\":{\"sha\":\"${BASE_SHA}\"},\"head\":{\"sha\":\"dddddddddddddddddddddddddddddddddddddddd\"}}]"
      fi
      printf '[{"workflow_runs":[{"id":100,"workflow_id":42,"name":"%s","path":".github/workflows/ci.yml","head_sha":"%s","display_title":"%s","repository":{"full_name":"example/firemud"},"event":"pull_request","status":"in_progress","pull_requests":%s}]}]\n' "$display_title" "$run_head_sha" "$display_title" "$pull_requests"
      ;;
    active-workflow-malformed-list)
      printf '[{"workflow_runs":"invalid"}]\n'
      ;;
    *)
      printf '[{"workflow_runs":[]}]\n'
      ;;
  esac
  exit 0
fi
if [[ "$*" == *"/actions/workflows/"* ]]; then
  if [[ "$*" != *"/actions/workflows/${EXPECTED_WORKFLOW_FILE}"* ]]; then
    echo "simulated workflow lookup did not target the expected workflow filename" >&2
    exit 90
  fi
  if [[ "${GH_SCENARIO:-}" == "no-local-workflow-file" ]]; then
    : >"$count_file"
  fi
  if [[ "${GH_SCENARIO:-}" == "workflow-identity-mismatch" ]]; then
    cat <<'JSON'
{"id":99,"name":"Security Checks","path":".github/workflows/security.yml"}
JSON
  else
    cat <<'JSON'
{"id":42,"name":"CI — Validation","path":".github/workflows/ci.yml"}
JSON
  fi
  exit 0
fi
if [[ "$*" == *"/actions/runs/100/jobs"* ]]; then
  if [[ "$*" != *"--paginate"* || "$*" != *"--slurp"* ]]; then
    echo "simulated workflow jobs lookup omitted pagination" >&2
    exit 90
  fi
  if [[ -n "${GH_CALL_COUNT_DIR:-}" ]]; then
    active_jobs_file="$GH_CALL_COUNT_DIR/run-jobs-100"
    active_jobs_count=0
    [[ -f "$active_jobs_file" ]] && active_jobs_count="$(<"$active_jobs_file")"
    printf '%s' "$((active_jobs_count + 1))" >"$active_jobs_file"
  fi
  change_conclusion=success
  [[ "${GH_SCENARIO:-}" == "active-workflow-metadata-only" ]] && change_conclusion=skipped
  printf '[{"jobs":[{"id":20,"name":"Detect CI-Relevant Changes","status":"completed","conclusion":"%s"}]}]\n' "$change_conclusion"
  exit 0
fi
if [[ "$*" == *"/actions/jobs/"* ]]; then
  job_endpoint="${!#}"
  job_id="${job_endpoint##*/}"
  run_id="$job_id"
  if [[ -n "${GH_CALL_COUNT_DIR:-}" ]]; then
    job_call_file="$GH_CALL_COUNT_DIR/jobs-$job_id"
    job_call_count=0
    [[ -f "$job_call_file" ]] && job_call_count="$(<"$job_call_file")"
    printf '%s' "$((job_call_count + 1))" >"$job_call_file"
  fi
  if [[ "${GH_SCENARIO:-}" == "job-failure-retry" && "$job_id" == "100" &&
    ! -e "${count_file}.job-failure-once" ]]; then
    : >"${count_file}.job-failure-once"
    echo "gh: HTTP 503 Service Unavailable" >&2
    exit 1
  fi
  job_workflow_name='CI — Validation'
  if [[ "${GH_SCENARIO:-}" == "dynamic-run-name" ||
    "${GH_SCENARIO:-}" == "dynamic-run-name-fork-empty" ]]; then
    job_workflow_name="${job_workflow_name} pr-${PR_NUMBER} base-${BASE_SHA} head-${HEAD_SHA}"
  elif [[ "${GH_SCENARIO:-}" == "wrong-job-workflow-name" ]]; then
    job_workflow_name='Security Checks'
  fi
  metadata=false
  if [[ "${GH_SCENARIO:-}" == "multiple-metadata" ]] ||
    [[ "${GH_SCENARIO:-}" == "latest-pending-preferred" && "${job_id}" == "101" ]] ||
    [[ "${GH_SCENARIO:-}" == "cache-metadata-across-polls" && "${job_id}" == "100" ]]; then
    metadata=true
  fi
  if [[ "${metadata}" == "true" ]]; then
    case "${GH_SCENARIO}:${job_id}" in
      multiple-metadata:100) preserve_conclusion=success ;;
      multiple-metadata:101) preserve_conclusion=failure ;;
      multiple-metadata:102) preserve_conclusion=timed_out ;;
      multiple-metadata:103) preserve_conclusion=cancelled ;;
      *) preserve_conclusion=success ;;
    esac
    printf '{"id":%s,"run_id":%s,"run_attempt":1,"name":"Validation Gate","workflow_name":"%s","head_sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","check_run_url":"https://api.github.com/repos/example/firemud/check-runs/%s","steps":[{"name":"Preserve successful required gate on metadata-only edit","status":"completed","completed_at":"2026-07-30T02:00:00Z","conclusion":"%s"}]}\n' "$job_id" "$run_id" "$job_workflow_name" "$job_id" "$preserve_conclusion"
  elif [[ "${GH_SCENARIO:-}" == "unverified-pending-gate" && "${job_id}" == "100" ]]; then
    printf '{"id":%s,"run_id":%s,"run_attempt":1,"name":"Validation Gate","workflow_name":"CI — Validation","head_sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","check_run_url":"https://api.github.com/repos/example/firemud/check-runs/%s","steps":[{"name":"Preserve successful required gate on metadata-only edit","status":"in_progress","completed_at":null,"conclusion":null}]}\n' "$job_id" "$run_id" "$job_id"
  elif [[ "${GH_SCENARIO:-}" == "pending-preservation-step-not-concluded" &&
    "${job_id}" == "100" && "$(<"$count_file")" -le 3 ]]; then
    printf '{"id":%s,"run_id":%s,"run_attempt":1,"name":"Validation Gate","workflow_name":"CI — Validation","head_sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","check_run_url":"https://api.github.com/repos/example/firemud/check-runs/%s","steps":[{"name":"Preserve successful required gate on metadata-only edit","status":"in_progress","completed_at":null,"conclusion":null}]}\n' "$job_id" "$run_id" "$job_id"
  elif [[ "${GH_SCENARIO:-}" == "pending-gate-discovery-throttle" &&
    "${job_id}" == "100" && "$(<"$count_file")" -le 5 ]]; then
    printf '{"id":%s,"run_id":%s,"run_attempt":1,"name":"Validation Gate","workflow_name":"CI — Validation","head_sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","check_run_url":"https://api.github.com/repos/example/firemud/check-runs/%s","steps":[{"name":"Preserve successful required gate on metadata-only edit","status":"in_progress","completed_at":null,"conclusion":null}]}\n' "$job_id" "$run_id" "$job_id"
  elif [[ "${GH_SCENARIO:-}" == "pending-missing-step-with-failed-substantive" &&
    "${job_id}" == "101" ]]; then
    printf '{"id":%s,"run_id":%s,"run_attempt":1,"name":"Validation Gate","workflow_name":"CI — Validation","head_sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","check_run_url":"https://api.github.com/repos/example/firemud/check-runs/%s","steps":[{"name":"Preserve successful required gate on metadata-only edit","status":"in_progress","completed_at":null,"conclusion":null}]}\n' "$job_id" "$run_id" "$job_id"
  elif [[ "${GH_SCENARIO:-}" == "completed-preservation-step-lag" &&
    "${job_id}" == "100" && "$(<"$count_file")" -eq 1 ]]; then
    printf '{"id":%s,"run_id":%s,"run_attempt":1,"name":"Validation Gate","workflow_name":"CI — Validation","head_sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","check_run_url":"https://api.github.com/repos/example/firemud/check-runs/%s","steps":[{"name":"Preserve successful required gate on metadata-only edit","status":"completed","completed_at":"2026-07-30T02:00:00Z","conclusion":null}]}\n' "$job_id" "$run_id" "$job_id"
  elif [[ "${GH_SCENARIO:-}" == "completed-preservation-step-persistent-lag" &&
    "${job_id}" == "100" ]]; then
    printf '{"id":%s,"run_id":%s,"run_attempt":1,"name":"Validation Gate","workflow_name":"CI — Validation","head_sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","check_run_url":"https://api.github.com/repos/example/firemud/check-runs/%s","steps":[{"name":"Preserve successful required gate on metadata-only edit","status":"completed","completed_at":"2026-07-30T02:00:00Z","conclusion":null}]}\n' "$job_id" "$run_id" "$job_id"
  elif [[ "${GH_SCENARIO:-}" =~ ^completed-(cancelled|skipped|stale)-missing-step$ &&
    "${job_id}" == "100" ]]; then
    printf '{"id":%s,"run_id":%s,"run_attempt":1,"name":"Validation Gate","workflow_name":"CI — Validation","head_sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","check_run_url":"https://api.github.com/repos/example/firemud/check-runs/%s","steps":[{"name":"Preserve successful required gate on metadata-only edit","status":"completed","completed_at":"2026-07-30T02:00:00Z","conclusion":null}]}\n' "$job_id" "$run_id" "$job_id"
  else
    printf '{"id":%s,"run_id":%s,"run_attempt":1,"name":"Validation Gate","workflow_name":"%s","head_sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","check_run_url":"https://api.github.com/repos/example/firemud/check-runs/%s","steps":[{"name":"Preserve successful required gate on metadata-only edit","status":"completed","completed_at":"2026-07-30T02:00:00Z","conclusion":"skipped"}]}\n' "$job_id" "$run_id" "$job_workflow_name" "$job_id"
  fi
  exit 0
fi
if [[ "$*" == *"/actions/runs/"* ]]; then
  run_endpoint="${!#}"
  run_id="${run_endpoint##*/}"
  if [[ -n "${GH_CALL_COUNT_DIR:-}" ]]; then
    run_call_file="$GH_CALL_COUNT_DIR/runs-$run_id"
    run_call_count=0
    [[ -f "$run_call_file" ]] && run_call_count="$(<"$run_call_file")"
    printf '%s' "$((run_call_count + 1))" >"$run_call_file"
  fi
  workflow_name='CI — Validation'
  workflow_path='.github/workflows/ci.yml'
  workflow_id=42
  run_repository='example/firemud'
  head_repository='example/firemud'
  pull_requests='[{"number":123}]'
  display_title="${workflow_name} pr-${PR_NUMBER} base-${BASE_SHA} head-${HEAD_SHA}"
  if [[ "${GH_SCENARIO:-}" == "dynamic-run-name" ||
    "${GH_SCENARIO:-}" == "dynamic-run-name-fork-empty" ]]; then
    workflow_name="$display_title"
    display_title="$workflow_name"
  elif [[ "${GH_SCENARIO:-}" == "wrong-run-name" ]]; then
    workflow_name='Security Checks'
  fi
  if [[ "${GH_SCENARIO:-}" == "valid-new-tuple" ]]; then
    pull_requests="[{\"number\":${PR_NUMBER},\"base\":{\"sha\":\"${BASE_SHA}\"},\"head\":{\"sha\":\"${HEAD_SHA}\"}}]"
  elif [[ "${GH_SCENARIO:-}" == "stale-then-current-tuple" ]]; then
    if [[ "${run_id}" == "200" ]]; then
      display_title="${workflow_name} pr-${PR_NUMBER} base-cccccccccccccccccccccccccccccccccccccccc head-${HEAD_SHA}"
      pull_requests="[{\"number\":${PR_NUMBER},\"base\":{\"sha\":\"cccccccccccccccccccccccccccccccccccccccc\"},\"head\":{\"sha\":\"${HEAD_SHA}\"}}]"
    else
      pull_requests="[{\"number\":${PR_NUMBER},\"base\":{\"sha\":\"${BASE_SHA}\"},\"head\":{\"sha\":\"${HEAD_SHA}\"}}]"
    fi
  fi
  if [[ "${GH_SCENARIO:-}" == "fork-empty-association" ||
    "${GH_SCENARIO:-}" == "dynamic-run-name-fork-empty" ]]; then
    pull_requests='[]'
    head_repository='other-owner/firemud'
  elif [[ "${GH_SCENARIO:-}" == "empty-wrong-pr" ]]; then
    pull_requests='[]'
    display_title="${workflow_name} pr-456 base-${BASE_SHA} head-${HEAD_SHA}"
  elif [[ "${GH_SCENARIO:-}" == "empty-wrong-base" ]]; then
    pull_requests='[]'
    display_title="${workflow_name} pr-${PR_NUMBER} base-cccccccccccccccccccccccccccccccccccccccc head-${HEAD_SHA}"
  elif [[ "${GH_SCENARIO:-}" == "populated-wrong-base" ]]; then
    display_title="${workflow_name} pr-${PR_NUMBER} base-cccccccccccccccccccccccccccccccccccccccc head-${HEAD_SHA}"
    pull_requests="[{\"number\":${PR_NUMBER},\"base\":{\"sha\":\"cccccccccccccccccccccccccccccccccccccccc\"},\"head\":{\"sha\":\"${HEAD_SHA}\"}}]"
  elif [[ "${GH_SCENARIO:-}" == "empty-wrong-head" ]]; then
    pull_requests='[]'
    display_title="${workflow_name} pr-${PR_NUMBER} base-${BASE_SHA} head-dddddddddddddddddddddddddddddddddddddddd"
  elif [[ "${GH_SCENARIO:-}" == "populated-wrong-head" ]]; then
    display_title="${workflow_name} pr-${PR_NUMBER} base-${BASE_SHA} head-dddddddddddddddddddddddddddddddddddddddd"
    pull_requests="[{\"number\":${PR_NUMBER},\"base\":{\"sha\":\"${BASE_SHA}\"},\"head\":{\"sha\":\"dddddddddddddddddddddddddddddddddddddddd\"}}]"
  elif [[ "${GH_SCENARIO:-}" == "empty-wrong-title" ]]; then
    pull_requests='[]'
    display_title='not the canonical run title'
  elif [[ "${GH_SCENARIO:-}" == "empty-malformed-association" ]]; then
    pull_requests='null'
  elif [[ "${GH_SCENARIO:-}" == "other-pr-association" ]]; then
    pull_requests='[{"number":456}]'
  elif [[ "${GH_SCENARIO:-}" == "cross-workflow-same-name" ||
    "${GH_SCENARIO:-}" == "duplicate-invalid-run-identity" ]]; then
    workflow_path='.github/workflows/other.yml'
    workflow_id=99
  elif [[ "${GH_SCENARIO:-}" == "run-path-ref-suffix" ]]; then
    workflow_path='.github/workflows/ci.yml@main'
  elif [[ "${GH_SCENARIO:-}" == "run-path-ref-suffix-plus" ]]; then
    workflow_path='.github/workflows/ci.yml@feature+metadata'
  elif [[ "${GH_SCENARIO:-}" == "run-path-ref-suffix-at" ]]; then
    workflow_path='.github/workflows/ci.yml@feature@metadata'
  elif [[ "${GH_SCENARIO:-}" == "malformed-run-path-ref-suffix" ]]; then
    workflow_path='.github/workflows/ci.yml@'
  elif [[ "${GH_SCENARIO:-}" == "fork-head-same-sha" ]]; then
    head_repository='other-owner/firemud'
  elif [[ "${GH_SCENARIO:-}" == "wrong-run-repository" ]]; then
    run_repository='other-owner/firemud'
    head_repository='other-owner/firemud'
  fi
  printf '{"id":%s,"workflow_id":%s,"name":"%s","path":"%s","head_sha":"%s","display_title":"%s","repository":{"full_name":"%s"},"head_repository":{"full_name":"%s"},"event":"pull_request","pull_requests":%s}\n' "$run_id" "$workflow_id" "$workflow_name" "$workflow_path" "$HEAD_SHA" "$display_title" "$run_repository" "$head_repository" "$pull_requests"
  exit 0
fi
if [[ "$*" != *"/repos/${GITHUB_REPOSITORY}/commits/${HEAD_SHA}/check-runs"* ]]; then
  echo "simulated gh api call did not target the pull request head check-runs endpoint" >&2
  exit 90
fi
if [[ "$*" != *"--paginate"* || "$*" != *"--slurp"* ]]; then
  echo "simulated gh api call omitted pagination/slurp" >&2
  exit 90
fi
if [[ "$*" != *"check_name=${REQUIRED_GATE_NAME}"* || "$*" != *"filter=all"* ]]; then
  echo "simulated gh api call did not scope the query to the required gate name" >&2
  exit 90
fi
if [[ "$*" == *"--jq"* ]]; then
  echo "simulated gh api call must leave filtering to external jq" >&2
  exit 90
fi
count=0
if [[ -f "$count_file" ]]; then
  count="$(<"$count_file")"
fi
count=$((count + 1))
printf '%s' "$count" >"$count_file"
if [[ "${GH_SCENARIO:-}" == check-coverage-* ]]; then
  python3 - "$GH_SCENARIO" <<'PYTHON'
import json
import sys
scenario = sys.argv[1]
def check(identity):
    return {"app": {"slug": "github-actions"}, "name": "Validation Gate", "id": identity,
            "details_url": f"https://github.com/example/firemud/actions/runs/{identity}/job/{identity}",
            "status": "completed", "conclusion": "success", "completed_at": "2026-07-30T02:00:00Z",
            "started_at": "2026-07-30T01:00:00Z"}
pages = [{"total_count": 1, "check_runs": [check(100)]}]
if scenario == "check-coverage-truncated":
    # Omit the newer failed original from the existing newer-failure case.
    pages[0]["total_count"] = 2
elif scenario == "check-coverage-missing-total":
    pages[0].pop("total_count")
elif scenario == "check-coverage-malformed-total":
    pages[0]["total_count"] = "1"
elif scenario == "check-coverage-overcount":
    pages[0]["total_count"] = 0
elif scenario == "check-coverage-invalid-id":
    pages[0]["check_runs"][0]["id"] = "100"
elif scenario == "check-coverage-empty-pages":
    pages = []
elif scenario == "check-coverage-duplicate":
    pages = [{"total_count": 2, "check_runs": [check(100)]}, {"total_count": 2, "check_runs": [check(100)]}]
elif scenario in {"check-coverage-multi", "check-coverage-inconsistent-total"}:
    pages = [{"total_count": 2, "check_runs": [check(100)]},
             {"total_count": 3 if scenario.endswith("inconsistent-total") else 2, "check_runs": [check(101)]}]
else:
    raise AssertionError(scenario)
print(json.dumps(pages))
PYTHON
  exit 0
fi
case "${GH_SCENARIO:-failure-retry}" in
  latest-pending-preferred)
    if [[ "$count" -eq 1 ]]; then
      cat <<'JSON'
[{"total_count":2,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"completed","completed_at":"2026-07-30T02:00:00Z","conclusion":"success","started_at":"2026-07-30T00:00:00Z","created_at":"2026-07-30T00:00:00Z"},{"app":{"slug":"github-actions"},"name":"Validation Gate","id":101,"details_url":"https://github.com/example/firemud/actions/runs/101/job/101","status":"in_progress","conclusion":null,"started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]
JSON
    else
      cat <<'JSON'
[{"total_count":2,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"completed","completed_at":"2026-07-30T02:00:00Z","conclusion":"success","started_at":"2026-07-30T00:00:00Z","created_at":"2026-07-30T00:00:00Z"},{"app":{"slug":"github-actions"},"name":"Validation Gate","id":101,"details_url":"https://github.com/example/firemud/actions/runs/101/job/101","status":"completed","completed_at":"2026-07-30T02:00:00Z","conclusion":"success","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]
JSON
    fi
    ;;
  missing-created-at)
    printf '[{"total_count":1,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"completed","completed_at":"2026-07-30T02:00:00Z","conclusion":"success","started_at":"2026-07-30T01:00:00Z"}]}]\n'
    ;;
  pending-predecessor)
    if [[ "$count" -eq 1 ]]; then
      cat <<'JSON'
[{"total_count":1,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"in_progress","conclusion":null,"started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]
JSON
    else
      cat <<'JSON'
[{"total_count":1,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"completed","completed_at":"2026-07-30T02:00:00Z","conclusion":"success","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]
JSON
    fi
    ;;
  queued-null-started-at)
    if [[ "$count" -eq 1 ]]; then
      printf '[{"total_count":1,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"queued","conclusion":null,"started_at":null,"created_at":"2026-07-30T01:00:00Z"}]}]\n'
    else
      printf '[{"total_count":1,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"completed","conclusion":"success","completed_at":"2026-07-30T02:00:00Z","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]\n'
    fi
    ;;
  retry-success)
    printf '[{"total_count":1,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":101,"details_url":"https://github.com/example/firemud/actions/runs/101/job/101","status":"completed","completed_at":"2026-07-30T03:00:00Z","conclusion":"success","started_at":"2026-07-30T02:00:00Z"}]}]\n'
    ;;
  no-local-workflow-file)
    printf '[{"total_count":1,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"completed","completed_at":"2026-07-30T02:00:00Z","conclusion":"success","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]\n'
    ;;
  no-prior|active-workflow-wrong-base|active-workflow-metadata-only|active-workflow-mismatched-tuple|active-workflow-malformed-list)
    printf '[{"total_count":0,"check_runs":[]}]\n'
    ;;
  delayed-predecessor)
    if [[ "$count" -eq 1 ]]; then
      printf '[{"total_count":0,"check_runs":[]}]\n'
    elif [[ "$count" -eq 2 ]]; then
      printf '[{"total_count":1,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"in_progress","conclusion":null,"started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]\n'
    else
      printf '[{"total_count":1,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"completed","completed_at":"2026-07-30T02:00:00Z","conclusion":"success","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]\n'
    fi
    ;;
  delayed-predecessor-after-19-minutes)
    if [[ "$count" -le 77 ]]; then
      printf '[{"total_count":0,"check_runs":[]}]\n'
    else
      printf '[{"total_count":1,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"completed","completed_at":"2026-07-30T02:20:00Z","conclusion":"success","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]\n'
    fi
    ;;
  active-workflow-delayed-gate)
    if [[ "$count" -le 97 ]]; then
      printf '[{"total_count":0,"check_runs":[]}]\n'
    else
      printf '[{"total_count":1,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"completed","completed_at":"2026-07-30T02:30:00Z","conclusion":"success","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]\n'
    fi
    ;;
  active-workflow-late-arrival)
    if [[ "$count" -le 92 ]]; then
      printf '[{"total_count":0,"check_runs":[]} ]\n'
    else
      printf '[{"total_count":1,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"completed","completed_at":"2026-07-30T02:30:00Z","conclusion":"success","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]\n'
    fi
    ;;
  failed-predecessor)
    printf '[{"total_count":1,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"completed","completed_at":"2026-07-30T02:00:00Z","conclusion":"failure","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]\n'
    ;;
  newer-failure-over-success)
    printf '[{"total_count":2,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"completed","conclusion":"success","completed_at":"2026-07-30T01:00:00Z","started_at":"2026-07-30T00:50:00Z","created_at":"2026-07-30T00:50:00Z"},{"app":{"slug":"github-actions"},"name":"Validation Gate","id":101,"details_url":"https://github.com/example/firemud/actions/runs/101/job/101","status":"completed","conclusion":"failure","completed_at":"2026-07-30T02:00:00Z","started_at":"2026-07-30T01:50:00Z","created_at":"2026-07-30T01:50:00Z"}]}]\n'
    ;;
  same-timestamp-newer-failure)
    printf '[{"total_count":2,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"completed","conclusion":"success","completed_at":"2026-07-30T02:00:00Z","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"},{"app":{"slug":"github-actions"},"name":"Validation Gate","id":101,"details_url":"https://github.com/example/firemud/actions/runs/101/job/101","status":"completed","conclusion":"failure","completed_at":"2026-07-30T02:00:00Z","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]\n'
    ;;
  stale-then-current-tuple)
    printf '[{"total_count":2,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":200,"details_url":"https://github.com/example/firemud/actions/runs/200/job/200","status":"completed","conclusion":"success","completed_at":"2026-07-30T01:00:00Z","started_at":"2026-07-30T00:00:00Z","created_at":"2026-07-30T00:00:00Z"},{"app":{"slug":"github-actions"},"name":"Validation Gate","id":201,"details_url":"https://github.com/example/firemud/actions/runs/201/job/201","status":"completed","conclusion":"success","completed_at":"2026-07-30T02:00:00Z","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]\n'
    ;;
  cross-workflow-same-name|fork-empty-association|dynamic-run-name|dynamic-run-name-fork-empty|wrong-run-name|wrong-job-workflow-name|empty-wrong-pr|empty-wrong-base|populated-wrong-base|empty-wrong-head|populated-wrong-head|empty-wrong-title|empty-malformed-association|other-pr-association|valid-new-tuple)
    printf '[{"total_count":1,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":200,"details_url":"https://github.com/example/firemud/actions/runs/200/job/200","status":"completed","conclusion":"success","completed_at":"2026-07-30T02:00:00Z","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]\n'
    ;;
  duplicate-invalid-run-identity)
    printf '[{"total_count":2,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":200,"details_url":"https://github.com/example/firemud/actions/runs/200/job/200","status":"completed","conclusion":"success","completed_at":"2026-07-30T02:00:00Z","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"},{"app":{"slug":"github-actions"},"name":"Validation Gate","id":201,"details_url":"https://github.com/example/firemud/actions/runs/200/job/201","status":"completed","conclusion":"success","completed_at":"2026-07-30T02:00:00Z","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]\n'
    ;;
  run-path-ref-suffix|run-path-ref-suffix-plus|run-path-ref-suffix-at|malformed-run-path-ref-suffix)
    printf '[{"total_count":1,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":200,"details_url":"https://github.com/example/firemud/actions/runs/200/job/200","status":"completed","conclusion":"success","completed_at":"2026-07-30T02:00:00Z","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]\n'
    ;;
  details-url-query|details-url-fragment|malformed-details-url-suffix)
    details_suffix='?check_suite_focus=true'
    [[ "${GH_SCENARIO:-}" == "details-url-fragment" ]] && details_suffix='#step:1:2'
    [[ "${GH_SCENARIO:-}" == "malformed-details-url-suffix" ]] && details_suffix='@evil'
    printf '[{"total_count":1,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":200,"details_url":"https://github.com/example/firemud/actions/runs/200/job/200%s","status":"completed","conclusion":"success","completed_at":"2026-07-30T02:00:00Z","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]\n' "$details_suffix"
    ;;
  fork-head-same-sha)
    printf '[{"total_count":1,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":200,"details_url":"https://github.com/example/firemud/actions/runs/200/job/200","status":"completed","conclusion":"success","completed_at":"2026-07-30T02:00:00Z","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]\n'
    ;;
  wrong-run-repository)
    printf '[{"total_count":1,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":200,"details_url":"https://github.com/example/firemud/actions/runs/200/job/200","status":"completed","conclusion":"success","completed_at":"2026-07-30T02:00:00Z","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]\n'
    ;;
  unknown-app)
    printf '[{"total_count":2,"check_runs":[{"app":{"slug":"other-checks"},"name":"Validation Gate","id":200,"details_url":"https://github.com/example/firemud/actions/runs/200/job/200","status":"completed","conclusion":"success","completed_at":"2026-07-30T02:00:00Z","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"},{"app":{"slug":"github-actions"},"name":"Validation Gate","id":99,"details_url":"https://github.com/example/firemud/actions/runs/99/job/99","status":"completed","conclusion":"success","completed_at":"2026-07-30T01:00:00Z","started_at":"2026-07-30T00:00:00Z","created_at":"2026-07-30T00:00:00Z"}]}]\n'
    ;;
  unknown-check-name)
    printf '[{"total_count":2,"check_runs":[{"app":{"slug":"github-actions"},"name":"Other Gate","id":200,"details_url":"https://github.com/example/firemud/actions/runs/200/job/200","status":"completed","conclusion":"success","completed_at":"2026-07-30T02:00:00Z","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"},{"app":{"slug":"github-actions"},"name":"Validation Gate","id":99,"details_url":"https://github.com/example/firemud/actions/runs/99/job/99","status":"completed","conclusion":"success","completed_at":"2026-07-30T01:00:00Z","started_at":"2026-07-30T00:00:00Z","created_at":"2026-07-30T00:00:00Z"}]}]\n'
    ;;
  invalid-job-id)
    printf '[{"total_count":2,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/not-a-number","status":"completed","conclusion":"success","completed_at":"2026-07-30T02:00:00Z","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"},{"app":{"slug":"github-actions"},"name":"Validation Gate","id":99,"details_url":"https://github.com/example/firemud/actions/runs/99/job/99","status":"completed","conclusion":"success","completed_at":"2026-07-30T01:00:00Z","started_at":"2026-07-30T00:00:00Z","created_at":"2026-07-30T00:00:00Z"}]}]\n'
    ;;
  missing-job-id)
    printf '[{"total_count":2,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100","status":"completed","conclusion":"success","completed_at":"2026-07-30T02:00:00Z","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"},{"app":{"slug":"github-actions"},"name":"Validation Gate","id":99,"details_url":"https://github.com/example/firemud/actions/runs/99/job/99","status":"completed","conclusion":"success","completed_at":"2026-07-30T01:00:00Z","started_at":"2026-07-30T00:00:00Z","created_at":"2026-07-30T00:00:00Z"}]}]\n'
    ;;
  completed-preservation-step-lag)
    printf '[{"total_count":2,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"completed","conclusion":"success","completed_at":"2026-07-30T02:00:00Z","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"},{"app":{"slug":"github-actions"},"name":"Validation Gate","id":99,"details_url":"https://github.com/example/firemud/actions/runs/99/job/99","status":"completed","conclusion":"success","completed_at":"2026-07-30T01:00:00Z","started_at":"2026-07-30T00:00:00Z","created_at":"2026-07-30T00:00:00Z"}]}]\n'
    ;;
  completed-preservation-step-persistent-lag)
    printf '[{"total_count":2,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"completed","conclusion":"success","completed_at":"2026-07-30T02:00:00Z","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"},{"app":{"slug":"github-actions"},"name":"Validation Gate","id":99,"details_url":"https://github.com/example/firemud/actions/runs/99/job/99","status":"completed","conclusion":"success","completed_at":"2026-07-30T01:00:00Z","started_at":"2026-07-30T00:00:00Z","created_at":"2026-07-30T00:00:00Z"}]}]\n'
    ;;
  completed-cancelled-missing-step|completed-skipped-missing-step|completed-stale-missing-step)
    case "${GH_SCENARIO}" in
      completed-cancelled-missing-step) non_authoritative_conclusion=cancelled ;;
      completed-skipped-missing-step) non_authoritative_conclusion=skipped ;;
      completed-stale-missing-step) non_authoritative_conclusion=stale ;;
    esac
    printf '[{"total_count":2,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"completed","conclusion":"%s","completed_at":"2026-07-30T02:00:00Z","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"},{"app":{"slug":"github-actions"},"name":"Validation Gate","id":99,"details_url":"https://github.com/example/firemud/actions/runs/99/job/99","status":"completed","conclusion":"success","completed_at":"2026-07-30T01:00:00Z","started_at":"2026-07-30T00:00:00Z","created_at":"2026-07-30T00:00:00Z"}]}]\n' "$non_authoritative_conclusion"
    ;;
  unsupported-status)
    printf '[{"total_count":2,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"mysterious","conclusion":"success","completed_at":"2026-07-30T02:00:00Z","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"},{"app":{"slug":"github-actions"},"name":"Validation Gate","id":99,"details_url":"https://github.com/example/firemud/actions/runs/99/job/99","status":"completed","conclusion":"success","completed_at":"2026-07-30T01:00:00Z","started_at":"2026-07-30T00:00:00Z","created_at":"2026-07-30T00:00:00Z"}]}]\n'
    ;;
  missing-timestamp)
    printf '[{"total_count":2,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"completed","conclusion":"success","completed_at":null,"started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"},{"app":{"slug":"github-actions"},"name":"Validation Gate","id":99,"details_url":"https://github.com/example/firemud/actions/runs/99/job/99","status":"completed","conclusion":"success","completed_at":"2026-07-30T01:00:00Z","started_at":"2026-07-30T00:00:00Z","created_at":"2026-07-30T00:00:00Z"}]}]\n'
    ;;
  multiple-metadata)
    printf '[{"total_count":4,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"completed","conclusion":"success","completed_at":"2026-07-30T01:00:00Z","started_at":"2026-07-30T00:50:00Z","created_at":"2026-07-30T00:50:00Z"},{"app":{"slug":"github-actions"},"name":"Validation Gate","id":101,"details_url":"https://github.com/example/firemud/actions/runs/101/job/101","status":"completed","conclusion":"failure","completed_at":"2026-07-30T02:00:00Z","started_at":"2026-07-30T01:50:00Z","created_at":"2026-07-30T01:50:00Z"},{"app":{"slug":"github-actions"},"name":"Validation Gate","id":102,"details_url":"https://github.com/example/firemud/actions/runs/102/job/102","status":"completed","conclusion":"timed_out","completed_at":"2026-07-30T03:00:00Z","started_at":"2026-07-30T02:50:00Z","created_at":"2026-07-30T02:50:00Z"},{"app":{"slug":"github-actions"},"name":"Validation Gate","id":103,"details_url":"https://github.com/example/firemud/actions/runs/103/job/103","status":"completed","conclusion":"cancelled","completed_at":"2026-07-30T04:00:00Z","started_at":"2026-07-30T03:50:00Z","created_at":"2026-07-30T03:50:00Z"}]}]\n'
    ;;
  self-run-excluded)
    printf '[{"total_count":2,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"completed","completed_at":"2026-07-30T02:00:00Z","conclusion":"success","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"},{"app":{"slug":"github-actions"},"name":"Validation Gate","id":1,"details_url":"https://github.com/example/firemud/actions/runs/999/job/1","status":"completed","completed_at":"2026-07-30T02:00:00Z","conclusion":"failure","started_at":"2026-07-30T02:00:00Z","created_at":"2026-07-30T02:00:00Z"}]}]\n'
    ;;
  alternate-pending)
    case "$count" in
      1) status=requested ;;
      2) status=waiting ;;
      3) status=pending ;;
      *) status=completed ;;
    esac
    if [[ "$status" == "completed" ]]; then
      conclusion='"success"'
    else
      conclusion=null
    fi
    completed_at=null
    if [[ "$status" == "completed" ]]; then
      completed_at='"2026-07-30T02:00:00Z"'
    fi
    printf '[{"total_count":1,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"%s","conclusion":%s,"completed_at":%s,"started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]\n' "$status" "$conclusion" "$completed_at"
    ;;
  pending-preservation-step-not-concluded)
    case "$count" in
      1) status=queued ;;
      2) status=in_progress ;;
      3) status=waiting ;;
      *) status=completed ;;
    esac
    if [[ "$status" == "completed" ]]; then
      conclusion='"success"'
      completed_at='"2026-07-30T02:00:00Z"'
    else
      conclusion=null
      completed_at=null
    fi
    printf '[{"total_count":1,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"%s","conclusion":%s,"completed_at":%s,"started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]\n' "$status" "$conclusion" "$completed_at"
    ;;
  pending-gate-discovery-throttle)
    if [[ "$count" -le 5 ]]; then
      printf '[{"total_count":1,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"in_progress","conclusion":null,"started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]\n'
    else
      printf '[{"total_count":1,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"completed","completed_at":"2026-07-30T02:00:00Z","conclusion":"success","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]\n'
    fi
    ;;
  cache-metadata-across-polls)
    if [[ "$count" -eq 1 ]]; then
      printf '[{"total_count":2,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"completed","conclusion":"success","completed_at":"2026-07-30T02:00:00Z","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"},{"app":{"slug":"github-actions"},"name":"Validation Gate","id":101,"details_url":"https://github.com/example/firemud/actions/runs/101/job/101","status":"in_progress","conclusion":null,"started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]\n'
    else
      printf '[{"total_count":2,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"completed","conclusion":"success","completed_at":"2026-07-30T02:00:00Z","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"},{"app":{"slug":"github-actions"},"name":"Validation Gate","id":101,"details_url":"https://github.com/example/firemud/actions/runs/101/job/101","status":"completed","conclusion":"success","completed_at":"2026-07-30T03:00:00Z","started_at":"2026-07-30T02:00:00Z","created_at":"2026-07-30T02:00:00Z"}]}]\n'
    fi
    ;;
  pending-missing-step-with-failed-substantive)
    printf '[{"total_count":2,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":101,"details_url":"https://github.com/example/firemud/actions/runs/101/job/101","status":"in_progress","conclusion":null,"completed_at":null,"started_at":"2026-07-30T02:00:00Z","created_at":"2026-07-30T02:00:00Z"},{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"completed","conclusion":"failure","completed_at":"2026-07-30T03:00:00Z","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]\n'
    ;;
  timeout-pending|unverified-pending-gate)
    printf '[{"total_count":1,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"waiting","conclusion":null,"started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]\n'
    ;;
  failure-retry)
    case "${GH_FAILURE_MODE:-transient}" in
      transient|network)
        if [[ "$count" -eq 1 ]]; then
          if [[ "${GH_FAILURE_MODE}" == "network" ]]; then
            echo "gh: error connecting to api.github.com" >&2
          else
            echo "gh: HTTP 503 Service Unavailable" >&2
          fi
          exit 1
        fi
        ;;
      rate-limit)
        if [[ "$count" -eq 1 ]]; then
          echo "gh: HTTP 403 API rate limit exceeded" >&2
          exit 1
        fi
        ;;
      permanent)
        echo "gh: HTTP 422 Unprocessable Entity" >&2
        exit 1
        ;;
      permission)
        echo "gh: HTTP 403 Resource not accessible by integration; SSO authorization required" >&2
        exit 1
        ;;
      *)
        echo "unknown simulated gh failure mode" >&2
        exit 91
        ;;
    esac
    printf '[{"total_count":1,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"completed","completed_at":"2026-07-30T02:00:00Z","conclusion":"success","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]\n'
    ;;
  job-failure-retry)
    printf '[{"total_count":1,"check_runs":[{"app":{"slug":"github-actions"},"name":"Validation Gate","id":100,"details_url":"https://github.com/example/firemud/actions/runs/100/job/100","status":"completed","completed_at":"2026-07-30T02:00:00Z","conclusion":"success","started_at":"2026-07-30T01:00:00Z","created_at":"2026-07-30T01:00:00Z"}]}]\n'
    ;;
  *)
    echo "unknown simulated gh scenario" >&2
    exit 91
    ;;
esac
EOF
cat >"$tmp_dir/sleep" <<'EOF'
#!/usr/bin/env bash
echo "one-pass assessment must never sleep" >&2
exit 97
EOF
chmod +x "$tmp_dir/gh" "$tmp_dir/sleep"

action_script="$(<"$ASSESS_SCRIPT")"
# shellcheck disable=SC2016 # Reject literal GitHub expressions in shell.
if grep -Fq '${{' <<<"$action_script"; then
  echo "assessment must receive workflow context through env" >&2; exit 1
fi
if grep -Eq 'PRESERVATION_MODE|poll_deadline|sleep_until_poll_deadline|find_active_substantive_workflow' <<<"$action_script"; then
  echo "assessment must not retain a polling mode or discovery loop" >&2; exit 1
fi
run_action() {
  local count_file="$1"
  local failure_mode="$2"
  local scenario="${3:-failure-retry}"
  local call_count_dir="${4:-}"
  # Fixture outputs must never inherit the enclosing Actions step output file.
  local assessment_output="${5:-$count_file-output}"
  GITHUB_OUTPUT="$assessment_output" \
  GH_RETRY_COUNT_FILE="$count_file" \
  GH_FAILURE_MODE="$failure_mode" \
  GH_SCENARIO="$scenario" \
  GH_CALL_COUNT_DIR="$call_count_dir" \
  PATH="$tmp_dir:$PATH" \
  GITHUB_EVENT_NAME=pull_request \
  GITHUB_REPOSITORY=example/firemud \
  GITHUB_RUN_ID=999 \
  GH_TOKEN=test-token \
  BASE_SHA=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb \
  HEAD_SHA=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
  PR_NUMBER=123 \
  REQUIRED_GATE_NAME='Validation Gate' \
  EXPECTED_WORKFLOW_NAME='CI — Validation' \
  EXPECTED_WORKFLOW_FILE=ci.yml \
  EXPECTED_WORKFLOW_PATH=.github/workflows/ci.yml \
  bash "$ASSESS_SCRIPT"
}

# Incomplete or inconsistent successful API responses cannot manufacture proof.
coverage_mode=assess
for coverage_case in truncated missing-total malformed-total overcount invalid-id empty-pages duplicate inconsistent-total; do
  coverage_scenario="check-coverage-$coverage_case"
  coverage_count="$tmp_dir/$coverage_mode-$coverage_scenario-count"
  coverage_output="$tmp_dir/$coverage_mode-$coverage_scenario-output"
  coverage_log="$tmp_dir/$coverage_mode-$coverage_scenario-log"
  if run_action "$coverage_count" none "$coverage_scenario" "" "$coverage_output" >"$coverage_log" 2>&1; then
    echo "required-gate $coverage_mode accepted invalid check coverage: $coverage_case" >&2
    exit 1
  fi
  [[ "$(<"$coverage_count")" == 1 && ! -s "$coverage_output" ]] || {
    echo "invalid check coverage was retried or emitted an assessment: $coverage_case" >&2
    exit 1
  }
  grep -Fq 'malformed or incomplete check-run data' "$coverage_log" || {
    echo "invalid check coverage did not fail at the coverage boundary: $coverage_case" >&2
    exit 1
  }
done
coverage_output="$tmp_dir/$coverage_mode-complete-multi-output"
run_action "$tmp_dir/$coverage_mode-complete-multi-count" none check-coverage-multi "" "$coverage_output"
[[ "$(<"$coverage_output")" == assessment=success ]] || {
  echo "complete multi-page check coverage lost successful proof" >&2
  exit 1
}

attempt_fallback_output="$tmp_dir/attempt-fallback-success-output"
if ! run_action "$tmp_dir/attempt-fallback-success-count" none attempt-fallback-success "" "$attempt_fallback_output" >"$tmp_dir/attempt-fallback-success-log" 2>&1; then
  cat "$tmp_dir/attempt-fallback-success-log" >&2
  echo "complete exact-attempt job snapshot did not recover the ordinary skipped preservation step" >&2
  exit 1
fi
[[ "$(<"$attempt_fallback_output")" == assessment=success ]] || {
  echo "complete exact-attempt job snapshot did not recover the ordinary skipped preservation step" >&2
  exit 1
}
attempt_two_output="$tmp_dir/attempt-fallback-attempt-two-output"
attempt_two_calls="$tmp_dir/attempt-fallback-attempt-two-calls"
REQUIRED_GATE_INCLUDE_SOURCE=true run_action "$tmp_dir/attempt-fallback-attempt-two-count" none \
  attempt-fallback-attempt-two "$attempt_two_calls" "$attempt_two_output"
[[ "$(<"$attempt_two_output")" == $'source_run_id=100\nsource_job_id=100\nsource_check_run_id=100\nsource_run_attempt=2\nassessment=success' ]] || {
  echo "successful exact-attempt recovery did not preserve attempt-2 source provenance" >&2
  exit 1
}
python3 - "$attempt_two_calls/attempt-endpoints" <<'PY_ATTEMPT_TWO'
from pathlib import Path
import sys
endpoints = Path(sys.argv[1]).read_text().splitlines()
assert any(path.endswith("/actions/runs/100/attempts/2") for path in endpoints), endpoints
assert not any("/attempts/1" in path for path in endpoints), endpoints
PY_ATTEMPT_TWO
for scenario in attempt-fallback-attempt-two-mismatch attempt-fallback-attempt-two-api-error; do
  output_file="$tmp_dir/$scenario-output"
  call_dir="$tmp_dir/$scenario-calls"
  if run_action "$tmp_dir/$scenario-count" none "$scenario" "$call_dir" "$output_file" >"$tmp_dir/$scenario-log" 2>&1; then
    echo "unbound exact-attempt source was accepted: $scenario" >&2; exit 1
  fi
  [[ ! -s "$output_file" ]] || { echo "invalid exact-attempt source emitted proof: $scenario" >&2; exit 1; }
  if [[ "$scenario" == *api-error ]]; then
    grep -Fq 'GitHub API error while reading exact-attempt workflow run.' "$tmp_dir/$scenario-log" || {
      echo "exact-attempt API failure lost its distinct diagnostic" >&2; exit 1;
    }
  else
    grep -Fq 'Malformed or unbound exact-attempt evidence:' "$tmp_dir/$scenario-log" || {
      echo "mismatched attempt identity lost its evidence diagnostic" >&2; exit 1;
    }
  fi
  ! grep -Fq 'test-token' "$tmp_dir/$scenario-log" || {
    echo "exact-attempt diagnostic exposed credentials" >&2; exit 1;
  }
  python3 - "$call_dir/attempt-endpoints" <<'PY_ATTEMPT_FAILURE'
from pathlib import Path
import sys
endpoints = Path(sys.argv[1]).read_text().splitlines()
assert len(endpoints) == 1 and endpoints[0].endswith("/actions/runs/100/attempts/2"), endpoints
PY_ATTEMPT_FAILURE
done
attempt_recovery_limit_calls="$tmp_dir/attempt-fallback-recovery-limit-calls"
if run_action "$tmp_dir/attempt-fallback-recovery-limit-count" none attempt-fallback-recovery-limit \
  "$attempt_recovery_limit_calls" "$tmp_dir/attempt-fallback-recovery-limit-output" \
  >"$tmp_dir/attempt-fallback-recovery-limit-log" 2>&1; then
  echo "historical sparse-candidate recovery exceeded its fixed budget" >&2; exit 1
fi
[[ ! -s "$tmp_dir/attempt-fallback-recovery-limit-output" ]] || {
  echo "recovery-budget exhaustion emitted proof" >&2; exit 1;
}
grep -Fq 'exhausted its 3-snapshot budget' "$tmp_dir/attempt-fallback-recovery-limit-log" || {
  echo "historical sparse-candidate exhaustion lost its explicit fail-closed diagnostic" >&2; exit 1;
}
python3 - "$attempt_recovery_limit_calls" <<'PY_RECOVERY_LIMIT'
from pathlib import Path
import sys
calls = list(Path(sys.argv[1]).glob("attempt-jobs-*"))
assert len(calls) == 3, calls
assert all(path.read_text() == "1" for path in calls), calls
candidate_jobs = Path(sys.argv[1], "candidate-direct-jobs").read_text().splitlines()
assert [path.rsplit("/", 1)[1] for path in candidate_jobs] == ["100", "101", "102", "103"], candidate_jobs
PY_RECOVERY_LIMIT
attempt_fallback_known_output="$tmp_dir/attempt-fallback-known-skipped-output"
run_action "$tmp_dir/attempt-fallback-known-skipped-count" none attempt-fallback-known-skipped "" "$attempt_fallback_known_output"
[[ "$(<"$attempt_fallback_known_output")" == assessment=success ]] || {
  echo "known skipped preservation with sparse unrelated step metadata lost the ordinary assessment path" >&2
  exit 1
}
attempt_fallback_metadata_output="$tmp_dir/attempt-fallback-metadata-output"
run_action "$tmp_dir/attempt-fallback-metadata-count" none attempt-fallback-metadata "" "$attempt_fallback_metadata_output"
[[ "$(<"$attempt_fallback_metadata_output")" == assessment=dependency-deferred ]] || {
  echo "complete exact-attempt metadata preservation was treated as substantive proof" >&2
  exit 1
}
attempt_fallback_failure_output="$tmp_dir/attempt-fallback-newer-failure-output"
if run_action "$tmp_dir/attempt-fallback-newer-failure-count" none attempt-fallback-newer-failure "" "$attempt_fallback_failure_output" >"$tmp_dir/attempt-fallback-newer-failure-log" 2>&1; then
  echo "complete exact-attempt fallback allowed newer substantive failure over older success" >&2
  exit 1
fi
[[ ! -s "$attempt_fallback_failure_output" ]] || {
  echo "newer exact-attempt failure emitted successful proof" >&2
  exit 1
}
for scenario in attempt-fallback-empty attempt-fallback-no-steps attempt-fallback-duplicate attempt-fallback-malformed attempt-fallback-oversized attempt-fallback-incomplete attempt-fallback-stale-tuple attempt-fallback-wrong-attempt attempt-fallback-wrong-head attempt-fallback-wrong-workflow attempt-fallback-wrong-app attempt-fallback-wrong-check-url attempt-fallback-wrong-check-details attempt-fallback-duplicate-direct attempt-fallback-malformed-direct; do
  output_file="$tmp_dir/$scenario-output"
  if run_action "$tmp_dir/$scenario-count" none "$scenario" "" "$output_file" >"$tmp_dir/$scenario-log" 2>&1; then
    echo "exact-attempt fallback accepted missing or unbound gate evidence: $scenario" >&2
    exit 1
  fi
  [[ ! -s "$output_file" ]] || { echo "invalid exact-attempt fallback emitted proof: $scenario" >&2; exit 1; }
done

# API uncertainty is an error, never dependency deferral or a retry.
for failure_mode in transient network rate-limit permanent permission; do
  count_file="$tmp_dir/failure-$failure_mode"
  output_file="$tmp_dir/failure-output-$failure_mode"
  if run_action "$count_file" "$failure_mode" failure-retry >"$output_file" 2>&1; then
    echo "assessment accepted an API failure: $failure_mode" >&2; exit 1
  fi
  [[ "$(<"$count_file")" == 1 && ! -s "$count_file-output" ]] || {
    echo "API failure was retried or deferred: $failure_mode" >&2; exit 1;
  }
done

for scenario in no-local-workflow-file latest-pending-preferred missing-created-at self-run-excluded fork-head-same-sha fork-empty-association dynamic-run-name dynamic-run-name-fork-empty run-path-ref-suffix run-path-ref-suffix-plus run-path-ref-suffix-at details-url-query details-url-fragment valid-new-tuple stale-then-current-tuple completed-cancelled-missing-step completed-skipped-missing-step completed-stale-missing-step; do
  count_file="$tmp_dir/success-$scenario"
  run_action "$count_file" none "$scenario"
  [[ "$(<"$count_file")" == 1 && "$(<"$count_file-output")" == assessment=success ]] || {
    echo "one assessment lost valid original proof: $scenario" >&2; exit 1;
  }
done

for scenario in no-prior pending-predecessor queued-null-started-at multiple-metadata delayed-predecessor delayed-predecessor-after-19-minutes active-workflow-delayed-gate active-workflow-late-arrival active-workflow-wrong-base active-workflow-metadata-only active-workflow-mismatched-tuple alternate-pending pending-preservation-step-not-concluded pending-gate-discovery-throttle timeout-pending unverified-pending-gate populated-wrong-base populated-wrong-head cache-metadata-across-polls; do
  count_file="$tmp_dir/deferred-$scenario"
  run_action "$count_file" none "$scenario"
  [[ "$(<"$count_file")" == 1 && "$(<"$count_file-output")" == assessment=dependency-deferred ]] || {
    echo "one assessment did not defer unresolved original proof: $scenario" >&2; exit 1;
  }
done

for scenario in job-failure-retry completed-preservation-step-lag completed-preservation-step-persistent-lag pending-missing-step-with-failed-substantive failed-predecessor newer-failure-over-success same-timestamp-newer-failure duplicate-invalid-run-identity cross-workflow-same-name malformed-run-path-ref-suffix malformed-details-url-suffix wrong-run-repository wrong-run-name wrong-job-workflow-name unknown-app unknown-check-name invalid-job-id missing-job-id unsupported-status missing-timestamp empty-wrong-pr empty-wrong-base empty-wrong-head empty-wrong-title empty-malformed-association other-pr-association; do
  count_file="$tmp_dir/rejected-$scenario"
  if run_action "$count_file" none "$scenario" >"$tmp_dir/rejected-log-$scenario" 2>&1; then
    echo "assessment accepted invalid or unavailable evidence: $scenario" >&2; exit 1
  fi
  [[ "$(<"$count_file")" == 1 && ! -s "$count_file-output" ]] || {
    echo "invalid evidence was retried or deferred: $scenario" >&2; exit 1;
  }
done
# Cancellation cannot become success: only the exact pre-execution shape is
# removed from authoritative failures, leaving existing missing/pending proof.
for scenario in cancellation-only cancellation-dev-tool-only cancellation-pending cancellation-metadata cancellation-later-attempt; do
  output_file="$tmp_dir/$scenario-output"
  run_action "$tmp_dir/$scenario-count" none "$scenario" "" "$output_file"
  [[ "$(<"$output_file")" == assessment=dependency-deferred ]] || {
    echo "cancellation lost missing-proof behavior: $scenario" >&2; exit 1;
  }
done
for scenario in cancellation-dev-tool-missing-sibling cancellation-dev-tool-duplicate-marker cancellation-dev-tool-wrong-name cancellation-dev-tool-duplicate-name cancellation-dev-tool-missing-original cancellation-dev-tool-missing-other cancellation-dev-tool-extra-name cancellation-dev-tool-real-failure cancellation-dev-tool-executed cancellation-dev-tool-skipped cancellation-pre-world-shape cancellation-world-missing-partition cancellation-world-aggregate-executed cancellation-world-aggregate-failed cancellation-old-shape cancellation-partial-new-shape cancellation-later-attempt-failed-source cancellation-real-failure cancellation-hidden-step-failure cancellation-executed-check cancellation-aggregate-executed cancellation-aggregate-failed cancellation-game-session-aggregate-executed cancellation-game-session-aggregate-failed cancellation-gate-other-failure cancellation-unknown-assertion cancellation-timed-out cancellation-action-required cancellation-partial cancellation-wrong-attempt cancellation-wrong-head cancellation-duplicate cancellation-missing-steps cancellation-wrong-app cancellation-check-conflict cancellation-run-conflict; do
  output_file="$tmp_dir/$scenario-output"
  if run_action "$tmp_dir/$scenario-count" none "$scenario" "" "$output_file" >"$tmp_dir/$scenario-log" 2>&1; then
    echo "cancellation suppressed failed or incomplete proof: $scenario" >&2; exit 1
  fi
  [[ ! -s "$output_file" ]] || { echo "invalid cancellation emitted proof: $scenario" >&2; exit 1; }
done
run_action "$tmp_dir/cancellation-older-count" none cancellation-older-success
[[ "$(<"$tmp_dir/cancellation-older-count-output")" == assessment=success ]] || {
  echo "cancellation changed older valid original policy" >&2; exit 1;
}
run_action "$tmp_dir/cancellation-recovery-count" none cancellation-recovery
[[ "$(<"$tmp_dir/cancellation-recovery-count-output")" == assessment=dependency-deferred ]] || exit 1
GH_CANCELLATION_RECOVERED=true run_action "$tmp_dir/cancellation-recovered-count" none cancellation-recovery
[[ "$(<"$tmp_dir/cancellation-recovered-count-output")" == assessment=success ]] || {
  echo "replacement completion did not recover canonical assessment" >&2; exit 1;
}

if run_action "$tmp_dir/initial-identity-count" none workflow-identity-mismatch >"$tmp_dir/initial-identity-log" 2>&1; then
  echo "assessment accepted an initial workflow identity mismatch" >&2; exit 1
fi
[[ ! -e "$tmp_dir/initial-identity-count" ]] || {
  echo "assessment queried checks before verifying workflow identity" >&2; exit 1;
}
for guard in event head output; do
  count_file="$tmp_dir/guard-count-$guard"
  if (
    export GITHUB_EVENT_NAME=pull_request GITHUB_REPOSITORY=example/firemud GITHUB_RUN_ID=999 GH_TOKEN=test-token
    export BASE_SHA=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb HEAD_SHA=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa PR_NUMBER=123
    export REQUIRED_GATE_NAME='Validation Gate' EXPECTED_WORKFLOW_NAME='CI — Validation' EXPECTED_WORKFLOW_FILE=ci.yml EXPECTED_WORKFLOW_PATH=.github/workflows/ci.yml
    export GITHUB_OUTPUT="$tmp_dir/guard-output-$guard" GH_RETRY_COUNT_FILE="$count_file" GH_SCENARIO=no-local-workflow-file GH_FAILURE_MODE=none
    case "$guard" in event) export GITHUB_EVENT_NAME=push ;; head) export HEAD_SHA=' ' ;; output) unset GITHUB_OUTPUT ;; esac
    PATH="$tmp_dir:$PATH" bash "$ASSESS_SCRIPT"
  ) >"$tmp_dir/guard-log-$guard" 2>&1; then
    echo "assessment accepted invalid $guard context" >&2; exit 1
  fi
  [[ ! -s "$tmp_dir/guard-output-$guard" ]] || { echo "invalid context emitted an assessment" >&2; exit 1; }
  if [[ "$guard" != output && -e "$count_file" ]]; then
    echo "assessment queried checks before rejecting $guard context" >&2; exit 1
  fi
done

RESOLVER="$ROOT_DIR/.github/actions/preserve-required-gate/resolve-deferred-gate.sh"
python3 - "$ROOT_DIR" "$tmp_dir/resolver-source-head.js" <<'PY'
from pathlib import Path
import sys
import yaml

root = Path(sys.argv[1])
workflow = yaml.load((root / ".github/workflows/resolve-required-gates.yml").read_text(), Loader=yaml.BaseLoader)
action = yaml.load((root / ".github/actions/preserve-required-gate/action.yml").read_text(), Loader=yaml.BaseLoader)
assert "assessment-mode" not in action["inputs"]
assert "PRESERVATION_MODE" not in action["runs"]["steps"][-1]["env"]
assert action["outputs"]["assessment"]["value"] == "${{ steps.preserve.outputs.assessment }}"
assert workflow["on"]["workflow_run"]["types"] == ["completed"]
assert set(workflow["on"]["workflow_run"]["workflows"]) == {
    "CI — Validation", "Security Gate", "CodeQL Analysis", "License Gate", "PR Smoke Gate",
}
assert workflow["concurrency"] == {
    "group": "required-gate-resolution-${{ github.event.workflow_run.workflow_id }}-${{ github.event.workflow_run.head_sha }}",
    "cancel-in-progress": "false",
}
job = workflow["jobs"]["resolve"]
assert job["if"] == "${{ github.event.workflow_run.event == 'pull_request' }}"
assert "REQUIRED_GATE_PROOF_ALLOWLIST" not in (job.get("env") or {})
assert job["permissions"] == {"contents": "read", "checks": "read", "pull-requests": "read", "actions": "write", "statuses": "write"}
checkouts = [step for step in job["steps"] if step.get("uses", "").startswith("actions/checkout@")]
assert len(checkouts) == 1 and checkouts[0]["with"] == {"ref": "${{ github.sha }}", "persist-credentials": "false"}
hardening, source_head = job["steps"][:2]
assert hardening["name"] == "Harden runner" and "if" not in hardening
assert source_head["id"] == "source-head"
assert source_head["if"] == "${{ github.event.workflow_run.conclusion == 'cancelled' }}"
assert source_head["continue-on-error"] == "true"
assert source_head["uses"].startswith("actions/github-script@")
Path(sys.argv[2]).write_text(source_head["with"]["script"])
preflight = next(step for step in job["steps"] if step["name"] == "Preflight deferred gate resolution")
for step in (*job["steps"][2:4], preflight):
    assert step["if"] == "${{ steps.source-head.outputs.obsolete != 'true' }}"
admission = next(step for step in job["steps"] if step["name"] == "Admit deferred gate reruns")
assert preflight["id"] == "preflight" and preflight["run"].endswith(" preflight")
assert admission["id"] == "admission"
assert admission["if"] == "${{ steps.preflight.outputs.eligible == 'true' }}" and admission["run"].endswith(" admit")
confirmation = job["steps"][job["steps"].index(admission) + 1]
assert confirmation["name"] == "Confirm admitted deferred gate jobs ${{ steps.admission.outputs.accepted_job_ids }}"
assert confirmation["if"] == "${{ steps.admission.outcome == 'success' }}" and confirmation["run"] == ":"
reconcile = job["steps"][-1]
assert reconcile["name"] == "Reconcile supplementary required gate status"
assert reconcile["if"] == "${{ always() && steps.source-head.outputs.obsolete != 'true' }}"
assert reconcile["run"].endswith(" reconcile")
assert job["steps"].index(reconcile) > job["steps"].index(confirmation)
PY

node - "$tmp_dir/resolver-source-head.js" <<'NODE'
const assert = require("node:assert/strict");
const fs = require("node:fs");
const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;
const checkSourceHead = new AsyncFunction("context", "github", "core", fs.readFileSync(process.argv[2], "utf8"));
const oldHead = "a".repeat(40);
const newHead = "b".repeat(40);
const repository = {id: 42, full_name: "example/firemud"};
const base = {ref: "develop", repo: {id: repository.id}};
const association = {
  number: 123, base,
  head: {ref: "feature", sha: newHead, repo: {id: repository.id}},
};
const context = {
  repo: {owner: "example", repo: "firemud"},
  payload: {
    action: "completed", repository,
    workflow_run: {
      id: 100, workflow_id: 7, name: "CI — Validation", path: ".github/workflows/ci.yml",
      display_title: `CI — Validation pr-123 base-${"c".repeat(40)} head-${oldHead}`,
      event: "pull_request", status: "completed", conclusion: "cancelled",
      head_sha: oldHead, head_branch: "feature", repository, head_repository: repository,
      pull_requests: [association],
    },
  },
};

async function check(mutate, reads, obsolete) {
  const input = structuredClone(context);
  const pull = {...structuredClone(association), state: "open"};
  const providerError = mutate(input.payload.workflow_run, pull);
  const requests = [];
  const outputs = [];
  const github = {rest: {pulls: {get: async request => {
    requests.push(request);
    if (providerError === true) throw new Error("pull unavailable");
    return {data: pull};
  }}}};
  await checkSourceHead(input, github, {notice() {}, setOutput: (...output) => outputs.push(output)});
  assert.deepEqual(requests, reads ? [{owner: "example", repo: "firemud", pull_number: 123}] : []);
  assert.deepEqual(outputs, obsolete ? [["obsolete", "true"]] : []);
}

(async () => {
  await check(() => {}, true, true);
  await check((_, pull) => {pull.head.sha = oldHead;}, true, false);
  await check((_, pull) => {pull.head.sha = oldHead.toUpperCase();}, true, false);
  await check((_, pull) => {pull.head.ref = "another";}, true, false);
  await check((_, pull) => {pull.head.repo.id = 9;}, true, false);
  await check((_, pull) => {delete pull.head.sha;}, true, false);
  await check(() => true, true, false);
  await check((source, pull) => {
    source.pull_requests = [];
    pull.head.sha = oldHead;
  }, false, false);
  for (const mutate of [
    source => {source.pull_requests.push({...association, number: 124});},
    source => {delete source.pull_requests[0].head.sha;},
    source => {source.pull_requests[0].head.sha = oldHead;},
    source => {source.pull_requests[0].head.repo.id = 9;},
    source => {source.head_repository = {id: 9};},
    source => {source.display_title = source.display_title.replace("pr-123", "pr-124");},
    source => {source.display_title = source.display_title.replace(oldHead, newHead);},
    source => {source.head_branch = "another";},
    source => {source.conclusion = "success";},
    source => {source.conclusion = "failure";},
  ]) await check(mutate, false, false);
})().catch(error => {console.error(error); process.exitCode = 1;});
NODE

mkdir "$tmp_dir/resolver-bin"
cat >"$tmp_dir/resolver-bin/gh" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
if [[ "${GITHUB_EVENT_NAME:-}" == pull_request ]]; then
  exec "${MOCK_ORIGINAL_GH:?}" "$@"
fi
python3 - "$@" <<'PY'
import json
import os
from pathlib import Path
import sys

args = sys.argv[1:]
state_path = Path(os.environ["RESOLVER_STATE"])
state = json.loads(state_path.read_text())
method = args[args.index("--method") + 1]
endpoint = next(arg for arg in args if arg.startswith("/repos/"))
scenario = state["scenario"]
head, base = "a" * 40, "b" * 40
title = f"CI — Validation pr-123 base-{base} head-{head}"
repository = "other-owner/firemud" if scenario in {"fork-empty", "bridge-fork"} else "example/firemud"
# The existing fork predecessor fixture is run 200. Keep its resolver target
# distinct so the shared selector correctly excludes only the target itself.
target_id = 300 if scenario == "fork-empty" else 200
metadata_attempt = 2 if scenario in {"bridge-cross-attempt-two", "bridge-cross-metadata-attempt-mismatch"} else 1
admission_scenario = scenario.startswith("admission-") or scenario == "partial-admission" or scenario.startswith("window-")
if scenario == "admission-distinct" and state.get("posts", 0):
    target_id = 201
current_id = int(os.environ["GITHUB_RUN_ID"])
source_id = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text())["workflow_run"]["id"]
queue_scenario = scenario.startswith(("queued-", "pending-"))
equal_time_scenario = queue_scenario and "-equal" in scenario
rejected_later = scenario in {"pending-callback-started", "pending-callback-malformed", "pending-callback-attempt", "pending-callback-concluded"}
result = None
exit_status = 0
state.setdefault("calls", []).append(f"{method} {endpoint}")

def rich_history_case(scenario, barrier, page):
    # Native GET /statuses/<head> is a newest-first array with creator; the
    # combined projection above has the same IDs but deliberately no creator.
    case = scenario.removeprefix("bridge-").removeprefix("history-")
    older = {**barrier, "id": 499, "created_at": "2026-10-14T00:00:00Z",
             "creator": {"id": 99, "login": "foreign", "type": "User"}}
    unrelated = [{**barrier, "id": 1000 + (page - 1) * 100 + index, "context": f"other-{page}-{index}",
                  "created_at": "2026-10-15T01:00:00Z"} for index in range(100)]
    if case == "latest-owned": return [barrier, older]
    if case == "latest-foreign": return [{**barrier, "creator": older["creator"]}, {**older, "creator": barrier["creator"]}]
    if case == "null-actor": return [{**barrier, "creator": None}]
    if case == "missing-actor": return [{key: value for key, value in barrier.items() if key != "creator"}]
    if case == "unknown-state": return [{**barrier, "state": "unknown"}]
    if case == "page-two-owned": return unrelated if page == 1 else [barrier, older]
    if case == "page-two-absent": return unrelated if page == 1 else []
    if case == "budget": return unrelated
    if case == "unavailable-page":
        if page == 1: return unrelated
        raise RuntimeError("status page unavailable")
    if case == "duplicate-page": return unrelated if page == 1 else [{**unrelated[0], "id": 1000}]
    if case == "wrong-head-url": return [{**barrier, "url": barrier["url"].replace("a" * 40, "b" * 40)}]
    if case == "same-second": return [barrier, {**older, "created_at": barrier["created_at"]}]
    if case == "foreign-same-second": return [{**barrier, "creator": older["creator"]}, {**older, "creator": barrier["creator"], "created_at": barrier["created_at"]}]
    if case == "first-page-stop":
        if page != 1: raise RuntimeError("older pages must not be read")
        return [barrier] + unrelated[:99]
    if case == "ignore-old-malformed": return [barrier, "bad"]
    if case == "overfull": return unrelated + [barrier]
    if case == "scalar": return "bad"
    if case == "malformed-row": return ["bad"]
    raise AssertionError(case)


def run(run_id, attempt=None):
    return {"id": run_id, "workflow_id": 42, "name": "CI — Validation", "path": ".github/workflows/ci.yml",
            "created_at": "2026-07-30T01:00:00Z" if run_id == 100 else "2026-07-30T02:00:00Z",
            "display_title": title.replace(base, "c" * 40) if scenario.startswith("bridge-cross-") and run_id == 200 else title, "head_sha": head, "head_branch": "proof-branch",
            "repository": {"full_name": "example/firemud"}, "head_repository": {"full_name": repository},
            "event": "pull_request", "status": "completed", "conclusion": "cancelled" if scenario == "publisher-cancelled" and run_id == target_id else "failure" if run_id in {target_id, 200, 201} else "success",
            "run_attempt": state.get("attempt", 1) if attempt is None else attempt,
            "pull_requests": [] if scenario == "fork-empty" else [{"number": 123}]}

def resolver_run(run_id):
    source = source_id if run_id == current_id else 100
    status = "in_progress" if run_id == current_id else "completed"
    created = "2026-07-30T03:00:00Z" if run_id == 9000 else "2026-07-30T02:59:00Z"
    if queue_scenario:
        source = 100 if run_id == 9000 else 200
        created = "2026-07-30T03:00:00Z" if run_id == 9000 else "2026-07-30T03:01:00Z"
        if equal_time_scenario:
            created = "2026-07-30T03:00:00Z"
        if run_id == 9001 and current_id == 9000:
            status = "pending" if scenario.startswith("pending-") else "queued"
    if scenario == "chronology-before-target":
        created = "2026-07-30T01:30:00Z" if run_id == 9000 else "2026-07-30T03:00:00Z"
    attempt = state.get("resolver_attempt", 1) if run_id == current_id else 1
    if scenario in {"prior-rerun-skipped", "pending-callback-attempt"} and run_id == 9001:
        attempt = 2
    if scenario in {"prior-queued-old", "prior-pending-old"} and run_id == 9001:
        status = "pending" if scenario == "prior-pending-old" else "queued"
    if scenario == "pending-callback-started" and run_id == 9001:
        status = "in_progress"
    if scenario == "pending-callback-malformed" and run_id == 9001:
        created = None
    if scenario.startswith("window-") and run_id == 9001:
        created = "2026-07-30T02:00:00Z"
    if admission_scenario and not scenario.startswith("window-"):
        created = "2026-07-30T03:00:00Z" if run_id == 9000 else "2026-07-30T03:01:00Z"
    if scenario == "cancelled-pending-rerun" and run_id == 9001:
        attempt = 2
    if scenario == "cancelled-pending-unknown" and run_id == 9001:
        status = "unknown"
    return {"id": run_id, "workflow_id": 777, "name": "Resolve Required Gates",
            "path": ".github/workflows/resolve-required-gates.yml", "event": "workflow_run",
            "repository": {"full_name": "example/firemud"},
            "head_sha": "d" * 40 if scenario in {"queued-new-revision", "pending-new-revision"} and run_id == 9001 else "c" * 40,
            "run_attempt": attempt, "status": status, "created_at": created,
            "conclusion": None if scenario == "cancelled-pending-unknown" and run_id == 9001 else "cancelled" if scenario.startswith("cancelled-pending-") and run_id == 9001 and scenario != "cancelled-pending-unknown" else "failure" if scenario == "pending-callback-concluded" and run_id == 9001 else None if status in {"queued", "pending", "in_progress"} else "success",
            "display_title": f"Resolve Required Gates workflow-42 head-{head} source-{source}"}

if scenario.startswith("bridge-") and method == "POST":
    assert endpoint == f"/repos/example/firemud/statuses/{head}", endpoint
    fields = dict(arg.split("=", 1) for arg in args if "=" in arg)
    state.setdefault("status_posts", []).append(fields)
    state["barrier_state"] = fields["state"]
    if scenario == "bridge-write-denied":
        exit_status = 1
elif scenario.startswith("bridge-") and (endpoint.endswith(f"/commits/{head}/status") or endpoint.endswith(f"/statuses/{head}")):
    state["status_reads"] = state.get("status_reads", 0) + 1
    barrier = {"id": 500, "url": f"https://api.github.com/repos/example/firemud/statuses/{head}",
               "created_at": "2026-10-15T00:00:00Z", "context": "Validation Gate", "state": state.get("barrier_state", "pending"),
               "target_url": f"https://github.com/example/firemud/actions/runs/200/attempts/{metadata_attempt}",
               "creator": {"id": 41898282, "login": "github-actions[bot]", "type": "Bot"}}
    if scenario in {"bridge-foreign", "bridge-cross-foreign"}:
        barrier["creator"]["id"] = 99
    elif scenario == "bridge-wrong-url":
        barrier["target_url"] = "https://github.com/foreign/repo/actions/runs/200/attempts/1"
    elif scenario in {"bridge-replaced", "bridge-cross-replaced"} and state["status_reads"] > 1:
        barrier["id"] = 501
    elif scenario == "bridge-terminal":
        barrier["state"] = "success"
    rich = [] if scenario == "bridge-absent" else [barrier]
    combined = {"sha": head, "total_count": len(rich), "statuses": [{key: value for key, value in row.items() if key != "creator"} for row in rich]}
    assert all("creator" not in row for row in combined["statuses"])
    if endpoint.endswith("/status"):
        result = [combined] # Actual combined projection deliberately omits creator.
    else:
        fields = dict(arg.split("=", 1) for arg in args if "=" in arg)
        assert fields["per_page"] == "100" and "--paginate" not in args
        page = int(fields["page"])
        state.setdefault("status_pages", []).append(page)
        result = rich
        if scenario.startswith("bridge-history-"):
            try:
                result = rich_history_case(scenario, barrier, page)
            except RuntimeError:
                result = None
                exit_status = 1
        if scenario == "bridge-incomplete-status":
            result = combined # Wrong endpoint shape must never qualify.
elif (scenario.startswith("bridge-") and "/attempts/" in endpoint and not endpoint.endswith("/jobs") and
      endpoint.split("/actions/runs/")[1].split("/")[0] in {"99", "100", "101"}):
    identity = int(endpoint.split("/")[-3])
    attempt = int(endpoint.rsplit("/", 1)[1])
    result = run(identity, attempt)
    result["conclusion"] = "success"
    if scenario == "bridge-cross-source-wrong-title":
        result["display_title"] = title.replace(base, "c" * 40)
elif (scenario.startswith("bridge-") and "/actions/runs/" in endpoint and
      "/attempts/" in endpoint and endpoint.endswith("/jobs") and
      endpoint.split("/actions/runs/")[1].split("/")[0] in {"99", "100", "101"}):
    identity = int(endpoint.split("/actions/runs/")[1].split("/")[0])
    attempt = int(endpoint.split("/attempts/")[1].split("/", 1)[0])
    row_attempt = 1 if scenario == "bridge-cross-source-attempt-mismatch" else attempt
    job = {"id": identity, "run_id": identity, "run_attempt": row_attempt, "head_sha": head,
           "head_branch": "proof-branch", "workflow_name": "CI — Validation", "name": "Validation Gate",
           "status": "completed", "conclusion": "success",
           "html_url": f"https://github.com/example/firemud/actions/runs/{identity}/job/{identity}",
           "check_run_url": f"https://api.github.com/repos/example/firemud/check-runs/{identity}",
           "started_at": "2026-07-30T01:00:00Z", "completed_at": "2026-07-30T01:30:00Z",
           "steps": [{"name": "Preserve successful required gate on metadata-only edit",
                      "status": "completed", "conclusion": "skipped"}]}
    if scenario == "bridge-cross-source-metadata":
        job["steps"][0]["conclusion"] = "success"
    if scenario == "bridge-cross-source-attempt-changed":
        reads = state.get("selected_attempt_jobs_reads", 0) + 1
        state["selected_attempt_jobs_reads"] = reads
        if reads > 1:
            job["steps"][0]["conclusion"] = "success"
    result = {"total_count": 1, "jobs": [job]}
elif scenario.startswith("bridge-") and any(endpoint.endswith(f"/actions/jobs/{identity}") for identity in (99, 100, 101)):
    identity = int(endpoint.rsplit("/", 1)[1])
    result = {"id": identity, "run_id": identity, "run_attempt": 2 if scenario in {"bridge-cross-attempt-two", "bridge-cross-source-attempt-mismatch"} else 1, "head_sha": head, "name": "Validation Gate",
              "status": "completed", "conclusion": "success",
              "check_run_url": f"https://api.github.com/repos/example/firemud/check-runs/{identity}",
              "steps": [{"name": "Preserve successful required gate on metadata-only edit", "status": "completed", "conclusion": "skipped"}]}
    if scenario == "bridge-cross-source-metadata":
        result["steps"][0]["conclusion"] = "success"
    if scenario in {"bridge-cross-attempt-two", "bridge-cross-source-attempt-mismatch", "bridge-cross-source-attempt-changed"}:
        result["steps"] = []
    if scenario == "bridge-cross-source-null-steps":
        result["steps"] = None
elif scenario.startswith("bridge-") and any(endpoint.endswith(f"/check-runs/{identity}") for identity in (99, 100, 101)):
    identity = int(endpoint.rsplit("/", 1)[1])
    state["selected_check_reads"] = state.get("selected_check_reads", 0) + 1
    result = {"id": identity, "head_sha": head, "name": "Validation Gate", "status": "completed", "conclusion": "success",
              "details_url": f"https://github.com/example/firemud/actions/runs/{identity}/job/{identity}",
              "started_at": "2026-07-30T01:00:00Z", "completed_at": "2026-07-30T01:30:00Z",
              "app": {"id": 99 if scenario == "bridge-cross-source-wrong-app" else 15368, "slug": "github-actions"}}
    if scenario == "bridge-cross-source-changed" and state["selected_check_reads"] > 1:
        result["conclusion"] = "failure"
elif scenario == "bridge-retry" and endpoint.endswith("/actions/runs/101"):
    result = run(101)
elif scenario.startswith("bridge-") and endpoint.endswith(f"/actions/runs/200/attempts/{metadata_attempt}/jobs"):
    job = {"id": 2000 + metadata_attempt - 1, "run_id": 200, "run_attempt": 1 if scenario == "bridge-cross-metadata-attempt-mismatch" else metadata_attempt,
           "head_sha": head, "workflow_name": "CI — Validation", "name": "Validation Gate", "status": "completed",
           "conclusion": "cancelled" if scenario == "bridge-cancelled" else "success",
           "check_run_url": f"https://api.github.com/repos/example/firemud/check-runs/{3000 + metadata_attempt - 1}",
           "steps": [{"name": name, "status": "completed", "conclusion": "success"} for name in
                     ("Preserve successful required gate on metadata-only edit", "Publish pending required gate status")]}
    if scenario in {"bridge-running", "bridge-running-wrong-app", "bridge-cross-running"} and not state.get("metadata_completed"):
        job.update(status="in_progress", conclusion=None)
        # The acknowledged POST is visible before publication completes; the
        # preservation step has not yet appeared in this native snapshot.
        job["steps"] = [{"name": "Publish pending required gate status", "status": "in_progress", "conclusion": None}]
    if scenario == "bridge-failed-producer":
        job["steps"][1]["conclusion"] = "failure"
    if scenario == "bridge-failed-preservation":
        job["steps"][0]["conclusion"] = "failure"
    if scenario == "bridge-no-producer":
        job["steps"].pop()
    result = [{"total_count": 2 if scenario == "bridge-incomplete-jobs" else 1, "jobs": [job]}]
elif scenario.startswith("bridge-") and endpoint.endswith(f"/check-runs/{3000 + metadata_attempt - 1}"):
    result = {"id": 3000 + metadata_attempt - 1, "head_sha": head, "name": "Validation Gate", "status": "completed",
              "conclusion": "cancelled" if scenario == "bridge-cancelled" else "success",
              "app": {"id": 99 if scenario in {"bridge-wrong-app", "bridge-running-wrong-app"} else 15368, "slug": "github-actions"}}
    if scenario in {"bridge-running", "bridge-running-wrong-app", "bridge-cross-running"} and not state.get("metadata_completed"):
        result.update(status="in_progress", conclusion=None)
elif scenario.startswith("bridge-") and (endpoint.endswith("/actions/runs/200") or endpoint.endswith(f"/actions/runs/200/attempts/{metadata_attempt}")):
    requested_attempt = metadata_attempt if "/attempts/" in endpoint else 1
    result = run(200, requested_attempt)
    if scenario == "bridge-cross-metadata-attempt-mismatch" and "/attempts/" in endpoint:
        result["run_attempt"] = 1
    result["conclusion"] = "cancelled" if scenario == "bridge-cancelled" else "success"
    if scenario in {"bridge-running", "bridge-running-wrong-app", "bridge-cross-running"} and not state.get("metadata_completed"):
        result.update(status="in_progress", conclusion=None)
    if scenario == "bridge-wrong-attempt" or (scenario == "bridge-cross-earlier-attempt" and endpoint.endswith("/actions/runs/200")):
        result["run_attempt"] = 2
    if scenario == "bridge-empty-association":
        result["pull_requests"] = []
    if scenario == "bridge-wrong-title":
        result["display_title"] = title.replace("pr-123", "pr-456")
elif method == "POST":
    job_id = int(endpoint.split("/")[-2])
    assert job_id in {2000, 2001} and endpoint.endswith(f"/actions/jobs/{job_id}/rerun"), endpoint
    state["posts"] = state.get("posts", 0) + 1
    state.setdefault("post_jobs", []).append(job_id)
    if scenario in {"ambiguous-post", "same-id-rerun"} or (scenario == "partial-admission" and job_id == 2001):
        state["ambiguous_admission"] = True
        exit_status = 1
        print("simulated connection lost after admission", file=sys.stderr)
    elif not admission_scenario:
        state["attempt"] = 2
elif endpoint.endswith("/actions/workflows/resolve-required-gates.yml"):
    result = {"id": 777, "name": "Resolve Required Gates", "path": ".github/workflows/resolve-required-gates.yml"}
elif endpoint.endswith("/actions/runs/9000") or endpoint.endswith("/actions/runs/9001"):
    result = resolver_run(int(endpoint.rsplit("/", 1)[1]))
elif endpoint.endswith("/actions/workflows/resolve-required-gates.yml/runs"):
    assert "--paginate" not in args and "--slurp" not in args
    assert "created=>=2026-07-30T02:00:00Z" in args and "per_page=100" in args
    state["history_floor"] = "2026-07-30T02:00:00Z"
    assert "head_sha=" + head not in args and not any(arg.startswith("status=") for arg in args)
    page = int(next(arg.split("=", 1)[1] for arg in args if arg.startswith("page=")))
    assert 1 <= page <= 10
    state.setdefault("history_pages", []).append(page)
    runs = [resolver_run(9000)]
    if scenario.startswith("history-") or scenario in {"window-final-admitted", "window-final-ambiguous"}:
        count = 1000 if scenario == "history-ceiling" else 201
        for index in range(count - 2):
            unrelated = resolver_run(10000 + index)
            unrelated["display_title"] = f"Resolve Required Gates workflow-43 head-{'e' * 40} source-{10000 + index}"
            runs.append(unrelated)
        # A matching admission on the final page must not be skipped.
        runs.append(resolver_run(9001))
        if scenario == "history-duplicate":
            runs[100] = runs[1]
        elif scenario == "history-missing-current":
            runs[0] = runs[2].copy()
            runs[0]["id"] = 20000
        elif scenario == "history-before-floor":
            runs[100]["created_at"] = "2026-07-29T01:00:00Z"
    elif scenario.startswith(("prior-", "cancelled-pending-", "window-")) or queue_scenario or (
        state.get("ambiguous_admission") and scenario != "same-id-rerun"
    ):
        runs.append(resolver_run(9001))
    if current_id == 9001 and not any(item["id"] == current_id for item in runs):
        runs.append(resolver_run(current_id))
    if scenario == "window-old-source":
        old = [dict(resolver_run(20000 + index), created_at="2026-07-30T01:30:00Z") for index in range(1001)]
        runs.extend(old)
    if scenario != "history-before-floor":
        runs = [item for item in runs if item["created_at"] is None or item["created_at"] >= "2026-07-30T02:00:00Z"]
    total = 1001 if scenario in {"prior-oversized", "history-overcap"} else len(runs) + (1 if scenario == "prior-incomplete" else 0)
    result = {"total_count": total, "workflow_runs": runs[(page - 1) * 100:page * 100]}
    if page == 2:
        if scenario == "history-incomplete":
            result["workflow_runs"].pop()
        elif scenario == "history-missing-total":
            result.pop("total_count")
        elif scenario == "history-malformed-total":
            result["total_count"] = str(total)
        elif scenario == "history-inconsistent-total":
            result["total_count"] += 1
        elif scenario == "history-malformed-page":
            result["workflow_runs"] = None
        elif scenario == "history-unavailable-page":
            exit_status = 1
elif endpoint.endswith("/actions/runs/9001/attempts/1/jobs") or endpoint.endswith("/actions/runs/9000/attempts/1/jobs"):
    prior_id = int(endpoint.split("/")[-4])
    if queue_scenario:
        assert (current_id == 9001 and prior_id == 9000) or (
            (equal_time_scenario or rejected_later) and current_id == 9000 and prior_id == 9001
        ), "strictly later waiting callback was queried as potentially admitted"
    assert "--paginate" not in args and "--slurp" not in args and "per_page=20" in args
    if scenario == "prior-unavailable":
        exit_status = 1
    else:
        conclusion = "skipped" if scenario in {"prior-noop", "prior-cancelled-between-steps", "prior-rerun-skipped"} or (scenario.startswith("history-") and scenario != "history-ambiguous-tail") else "failure"
        if queue_scenario and not rejected_later:
            conclusion = "success"
        if scenario.startswith("window-"):
            conclusion = "failure" if scenario in {"window-boundary-ambiguous", "window-final-ambiguous"} else "success"
        if scenario == "prior-cancelled-admission":
            conclusion = "cancelled"
        steps = [{"name": "Preflight deferred gate resolution", "status": "completed", "conclusion": "success"},
                 {"name": "Admit deferred gate reruns", "status": "completed", "conclusion": conclusion}]
        if scenario in {"prior-missing-step", "prior-queued-old", "prior-pending-old"}:
            steps.pop()
        result = {"total_count": 1, "jobs": [{"id": prior_id * 10, "run_id": prior_id, "name": "Resolve deferred metadata gate",
                             "head_sha": resolver_run(prior_id)["head_sha"],
                             "status": "completed", "conclusion": "cancelled" if scenario.startswith("prior-cancelled") else "failure",
                             "steps": steps}]}
        record = state.get("native_admissions", {}).get(str(prior_id))
        if record:
            steps[-1].update(status="completed", conclusion=record["admission_conclusion"])
            steps.extend(record["confirmations"])
        elif conclusion == "success":
            steps.append({"name": "Confirm admitted deferred gate jobs " + ("[2000]" if scenario in {"window-boundary-admitted", "window-final-admitted", "window-source-expiry", "window-ties"} else "[]"), "status": "completed", "conclusion": "success"})
        if scenario.startswith("cancelled-pending-"):
            result = {"total_count": 0, "jobs": []}
            if scenario == "cancelled-pending-nonempty":
                result = {"total_count": 1, "jobs": [{"id": 90010, "run_id": prior_id,
                    "head_sha": resolver_run(prior_id)["head_sha"], "name": "Resolve deferred metadata gate",
                    "status": "completed", "conclusion": "cancelled", "steps": []}]}
            elif scenario == "cancelled-pending-incomplete":
                result["total_count"] = 1
            elif scenario == "cancelled-pending-malformed":
                result["jobs"] = None
            elif scenario == "cancelled-pending-missing":
                result.pop("total_count")
            elif scenario == "cancelled-pending-started":
                result = {"total_count": 1, "jobs": [{"id": 90010, "run_id": prior_id,
                    "head_sha": resolver_run(prior_id)["head_sha"], "name": "Resolve deferred metadata gate",
                    "status": "in_progress", "conclusion": None, "steps": []}]}
        if equal_time_scenario and current_id == 9000:
            job = result["jobs"][0]
            job.update(status="queued", conclusion=None, started_at=None, completed_at=None, steps=[])
            if scenario in {"queued-equal-started", "pending-equal-started"}:
                job.update(status="in_progress", started_at="2026-07-30T03:00:00Z")
            elif scenario in {"queued-equal-missing", "pending-equal-missing"}:
                job.pop("started_at")
            elif scenario in {"queued-equal-malformed", "pending-equal-malformed"}:
                job["steps"] = None
            elif scenario in {"queued-equal-incomplete", "pending-equal-incomplete"}:
                result["total_count"] = 2
            elif scenario in {"queued-equal-wrong-job", "pending-equal-wrong-job"}:
                job["run_id"] = 9002
            elif scenario == "pending-equal-started-step":
                job["steps"] = [{"name": "Set up job", "status": "in_progress", "conclusion": None}]
elif endpoint.endswith("/actions/workflows/ci.yml"):
    result = {"id": 42, "name": "CI — Validation", "path": ".github/workflows/ci.yml"}
elif endpoint.endswith("/actions/workflows/ci.yml/runs"):
    assert "--paginate" not in args and "--slurp" not in args
    assert "head_sha=" + head in args and "event=pull_request" in args and "per_page=20" in args
    state["source_listing_reads"] = state.get("source_listing_reads", 0) + 1
    runs = [run(100), run(200 if admission_scenario else target_id)]
    if scenario in {"partial-admission", "window-ties", "window-new-target"} or (scenario == "admission-distinct" and state.get("posts", 0)):
        runs.append(run(201))
    if scenario == "window-source-expiry":
        runs = [run(200)]
    total_count = 21 if scenario == "source-oversized" else len(runs)
    if scenario == "source-transient-row-count" and state["source_listing_reads"] == 1:
        total_count += 1
    elif scenario == "source-third-read-complete" and state["source_listing_reads"] <= 2:
        total_count += 1
    elif scenario == "source-incomplete-then-malformed":
        if state["source_listing_reads"] == 1:
            total_count += 1
        else:
            runs = ["bad"]
            total_count = 1
    elif scenario == "source-transient-missing-source" and state["source_listing_reads"] == 1:
        runs = [run(200)]
        total_count = len(runs)
    elif scenario == "source-empty-then-complete" and state["source_listing_reads"] == 1:
        runs = []
        total_count = 0
    elif scenario == "source-persistent-incomplete":
        total_count += 1
    elif scenario == "source-empty-persistent":
        runs = []
        total_count = 0
    elif scenario == "source-malformed-schema":
        runs[0].pop("created_at")
    elif scenario == "source-identity-mismatch":
        runs[0]["head_sha"] = "f" * 40
    elif scenario == "source-malformed-row":
        runs = ["bad"]
        total_count = 1
    elif scenario == "source-malformed-repository":
        runs[0]["repository"] = "bad"
    result = {"total_count": total_count, "workflow_runs": runs}
    if scenario == "source-scalar-response":
        result = "bad"
    elif scenario == "source-array-response":
        result = []
elif endpoint.endswith("/pulls/123"):
    state["pr_reads"] = state.get("pr_reads", 0) + 1
    result = {"number": 123, "state": "open", "base": {"sha": base, "ref": "develop", "repo": {"full_name": "example/firemud"}},
              "head": {"sha": "c" * 40 if scenario == "stale-pr" or (scenario == "bridge-pr-changed" and state["pr_reads"] > 1) else head, "ref": "proof-branch", "repo": {"full_name": repository}}}
    if scenario == "bridge-cross-obsolete":
        result["base"]["sha"] = "c" * 40
    if state["pr_reads"] >= 2 and scenario == "fresh-base-branch":
        result["base"]["ref"] = "main"
    elif state["pr_reads"] >= 2 and scenario == "fresh-head-repository":
        result["head"]["repo"]["full_name"] = "other-owner/firemud"
elif endpoint.endswith(f"/actions/runs/{target_id}/attempts/1/jobs") or (admission_scenario and any(endpoint.endswith(f"/actions/runs/{run_id}/attempts/1/jobs") for run_id in (200, 201))):
    requested_target = int(endpoint.split("/")[-4])
    assert "--paginate" in args and "--slurp" in args
    steps = [{"name": "Preserve successful required gate on metadata-only edit", "status": "completed", "conclusion": "success"}]
    if scenario.startswith("publisher-"):
        if scenario == "publisher-unassessed":
            steps[0]["conclusion"] = "failure"
        steps.append({"name": "Publish pending required gate status", "status": "completed",
                      "conclusion": "cancelled" if scenario == "publisher-cancelled" else "skipped" if scenario == "publisher-unassessed" else "failure"})
    if scenario != "ordinary-failure":
        steps.append({"name": "Report dependency-deferred required gate", "status": "completed",
                      "conclusion": "skipped" if scenario == "publisher-cancelled" else "failure"})
    result = [{"total_count": 1, "jobs": [{"id": 2001 if requested_target == 201 else 2000, "run_id": requested_target, "head_sha": head, "status": "completed", "conclusion": "failure",
                         "name": "Validation Gate", "steps": steps}]}]
    if scenario == "publisher-cancelled":
        result[0]["jobs"][0]["conclusion"] = "cancelled"
    if scenario.startswith("target-jobs-"):
        gate = result[0]["jobs"][0]
        if scenario == "target-jobs-truncated":
            # A second gate job is omitted, so uniqueness is unproved.
            result[0]["total_count"] = 2
        elif scenario == "target-jobs-missing-total":
            result[0].pop("total_count")
        elif scenario == "target-jobs-malformed-total":
            result[0]["total_count"] = "1"
        elif scenario == "target-jobs-overcount":
            result[0]["total_count"] = 0
        elif scenario == "target-jobs-invalid-id":
            gate["id"] = "2000"
        elif scenario == "target-jobs-empty-pages":
            result = []
        elif scenario == "target-jobs-zero":
            result = [{"total_count": 0, "jobs": []}]
        elif scenario == "target-jobs-duplicate":
            result = [{"total_count": 2, "jobs": [gate]}, {"total_count": 2, "jobs": [gate]}]
        elif scenario in {"target-jobs-multi", "target-jobs-inconsistent-total"}:
            other = dict(gate, id=2002, name="Other job")
            result = [{"total_count": 2, "jobs": [other]},
                      {"total_count": 3 if scenario.endswith("inconsistent-total") else 2, "jobs": [gate]}]
        else:
            raise AssertionError(scenario)
elif endpoint.endswith(f"/actions/runs/{target_id}") or (admission_scenario and any(endpoint.endswith(f"/actions/runs/{run_id}") for run_id in (200, 201))):
    requested_target = int(endpoint.rsplit("/", 1)[1])
    state["target_reads"] = state.get("target_reads", 0) + 1
    state.setdefault("target_reads_by_id", {})[str(requested_target)] = state.get("target_reads_by_id", {}).get(str(requested_target), 0) + 1
    result = run(requested_target)
    if scenario == "window-new-target" and requested_target == 201 and not state.get("history_pages"):
        result["status"] = "queued"
    if scenario == "chronology-missing-created":
        result.pop("created_at")
    elif scenario == "chronology-invalid-created":
        result["created_at"] = "not-a-timestamp"
    elif scenario == "chronology-fresh-created" and state["target_reads"] >= 2:
        result["created_at"] = "2026-07-30T03:01:00Z"
    elif scenario == "consumed":
        result["run_attempt"] = 2
    elif scenario == "fresh-changed" and state["target_reads"] >= 2:
        result["status"] = "queued"
    elif scenario == "wrong-tuple":
        result["display_title"] = title.replace(base, "c" * 40)
    elif scenario == "wrong-association":
        result["pull_requests"] = [{"number": 456}]
    elif scenario == "malformed-path":
        result["path"] += "@"
elif endpoint.endswith("/actions/runs/100"):
    result = run(100)
else:
    raise AssertionError(endpoint)
state_path.write_text(json.dumps(state))
if result is not None:
    print(json.dumps(result))
sys.exit(exit_status)
PY
EOF
chmod +x "$tmp_dir/resolver-bin/gh"
cat >"$tmp_dir/resolver-bin/sleep" <<'EOF'
#!/usr/bin/env python3
import json
import os
from pathlib import Path
import sys
state_path = Path(os.environ["RESOLVER_STATE"])
state = json.loads(state_path.read_text())
state.setdefault("source_listing_waits", []).append(int(sys.argv[1]))
state_path.write_text(json.dumps(state))
EOF
chmod +x "$tmp_dir/resolver-bin/sleep"

run_resolver() {
  local scenario="$1" source_id="${2:-100}" original_scenario="${3:-no-local-workflow-file}"
  local phase="${4:-admit}"
  local resolver_id="${5:-9000}"
  local event_file="$tmp_dir/resolver-event-$scenario"
  local result_status=0
  : >"$tmp_dir/resolver-output-$scenario"
  printf '{"action":"completed","workflow_run":{"id":%s,"workflow_id":42,"head_sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","event":"pull_request"}}\n' \
    "$source_id" >"$event_file"
  PATH="$tmp_dir/resolver-bin:$PATH" MOCK_ORIGINAL_GH="$tmp_dir/gh" \
    RESOLVER_STATE="$tmp_dir/resolver-state-$scenario" \
    GITHUB_EVENT_NAME=workflow_run GITHUB_EVENT_PATH="$event_file" GITHUB_RUN_ID="$resolver_id" \
    GITHUB_OUTPUT="$tmp_dir/resolver-output-$scenario" \
    GITHUB_REPOSITORY=example/firemud GH_TOKEN=test-token \
    GH_RETRY_COUNT_FILE="$tmp_dir/resolver-proof-count-$scenario" \
    GH_CALL_COUNT_DIR="$tmp_dir/resolver-proof-calls-$scenario" GH_SCENARIO="$original_scenario" \
    GH_FAILURE_MODE=none bash "$RESOLVER" "$phase" >"$tmp_dir/resolver-log-$scenario" 2>&1 || result_status=$?
  if [[ "$phase" == admit ]]; then
    python3 - "$tmp_dir/resolver-state-$scenario" "$tmp_dir/resolver-output-$scenario" "$resolver_id" "$result_status" <<'PY'
import json
from pathlib import Path
import sys
state_path, output_path = map(Path, sys.argv[1:3])
run_id, result = sys.argv[3], int(sys.argv[4])
state = json.loads(state_path.read_text())
outputs = dict(line.split("=", 1) for line in output_path.read_text().splitlines())
encoded_ids = outputs.get("accepted_job_ids", "")
confirmations = []
if result == 0:
    # Emulate the following native confirmation step from the actual output.
    json.loads(encoded_ids)
    confirmation = {"name": "Confirm admitted deferred gate jobs " + encoded_ids,
                    "status": "completed", "conclusion": "success"}
    scenario = state["scenario"]
    if scenario == "admission-marker-failed":
        confirmation["conclusion"] = "failure"
    elif scenario == "admission-marker-cancelled":
        confirmation["conclusion"] = "cancelled"
    elif scenario == "admission-marker-incomplete":
        confirmation.update(status="in_progress", conclusion=None)
    elif scenario == "admission-marker-malformed":
        confirmation["name"] = "Confirm admitted deferred gate jobs not-json"
    elif scenario == "admission-marker-duplicate-ids":
        confirmation["name"] = "Confirm admitted deferred gate jobs [2000,2000]"
    elif scenario == "admission-marker-string-id":
        confirmation["name"] = 'Confirm admitted deferred gate jobs ["2000"]'
    elif scenario == "admission-marker-oversized":
        confirmation["name"] = "Confirm admitted deferred gate jobs " + json.dumps(list(range(1, 22)), separators=(",", ":"))
    confirmations.append(confirmation)
    if scenario == "admission-marker-missing":
        confirmations = []
    elif scenario == "admission-marker-duplicate-step":
        confirmations.append(confirmation.copy())
else:
    assert "accepted_job_ids" not in outputs, "uncertain admission published acknowledged IDs"
state.setdefault("native_admissions", {})[run_id] = {
    "admission_conclusion": "success" if result == 0 else "failure", "confirmations": confirmations,
}
state_path.write_text(json.dumps(state))
PY
  fi
  return "$result_status"
}
# Source completion can arrive after publication but before metadata completes.
printf '{"scenario":"bridge-running"}\n' >"$tmp_dir/resolver-state-bridge-running"
run_resolver bridge-running 100 pending-predecessor reconcile
python3 - "$tmp_dir/resolver-state-bridge-running" <<'PY_BRIDGE'
import json
from pathlib import Path
import sys
path = Path(sys.argv[1])
state = json.loads(path.read_text())
assert not state.get("status_posts"), state
state["metadata_completed"] = True
path.write_text(json.dumps(state))
PY_BRIDGE
run_resolver bridge-running 200 no-local-workflow-file reconcile
python3 - "$tmp_dir/resolver-state-bridge-running" <<'PY_BRIDGE'
import json
from pathlib import Path
import sys
state = json.loads(Path(sys.argv[1]).read_text())
assert len(state.get("status_posts", [])) == 1 and state["status_posts"][0]["state"] == "success", state
PY_BRIDGE

# A cancellation-only original leaves the owned barrier pending; the existing
# independently verified successful replacement callback can later settle it.
printf '{"scenario":"bridge-retry"}\n' >"$tmp_dir/resolver-state-bridge-retry"
run_resolver bridge-retry 100 cancellation-pending reconcile
[[ "$(jq '.status_posts // [] | length' "$tmp_dir/resolver-state-bridge-retry")" == 0 ]] || exit 1
run_resolver bridge-retry 101 retry-success reconcile
[[ "$(jq -c '[.status_posts[].state]' "$tmp_dir/resolver-state-bridge-retry")" == '["success"]' ]] || {
  echo "cancelled original did not recover through existing callback" >&2; exit 1;
}

# Support is dormant until a producer publishes the exact recognizable barrier.
for scenario in bridge-success bridge-failed-producer bridge-failed-preservation bridge-empty-association bridge-fork bridge-pending bridge-failed bridge-cancelled bridge-replaced bridge-pr-changed bridge-foreign bridge-wrong-url bridge-terminal bridge-absent; do
  printf '{"scenario":"%s"}\n' "$scenario" >"$tmp_dir/resolver-state-$scenario"
  original=no-local-workflow-file
  [[ "$scenario" != bridge-pending ]] || original=pending-predecessor
  [[ "$scenario" != bridge-failed ]] || original=failed-predecessor
  # Both substantive-first and metadata-first callbacks use the same target.
  source_id=100
  [[ "$scenario" != bridge-empty-association ]] || source_id=200
  run_resolver "$scenario" "$source_id" "$original" reconcile
  python3 - "$tmp_dir/resolver-state-$scenario" "$scenario" <<'PY_BRIDGE'
import json
from pathlib import Path
import sys
state = json.loads(Path(sys.argv[1]).read_text())
scenario = sys.argv[2]
posts = state.get("status_posts", [])
expected = "success" if scenario in {"bridge-success", "bridge-failed-producer", "bridge-failed-preservation", "bridge-empty-association", "bridge-fork", "bridge-cancelled"} else "failure" if scenario in {"bridge-failed"} else None
assert len(posts) == (1 if expected else 0), state
if expected:
    assert posts[0]["state"] == expected, state
assert not state.get("posts"), "bridge entered legacy rerun admission"
PY_BRIDGE
done
for scenario in bridge-running-wrong-app bridge-no-producer bridge-incomplete-status bridge-incomplete-jobs bridge-wrong-app bridge-wrong-attempt bridge-wrong-title bridge-cross-metadata-attempt-mismatch bridge-write-denied; do
  printf '{"scenario":"%s"}\n' "$scenario" >"$tmp_dir/resolver-state-$scenario"
  if run_resolver "$scenario" 100 no-local-workflow-file reconcile; then
    echo "unproved bridge settlement succeeded: $scenario" >&2; exit 1
  fi
  python3 - "$tmp_dir/resolver-state-$scenario" "$scenario" <<'PY_BRIDGE'
import json
from pathlib import Path
import sys
state = json.loads(Path(sys.argv[1]).read_text())
assert len(state.get("status_posts", [])) == (1 if sys.argv[2] == "bridge-write-denied" else 0), state
PY_BRIDGE
done

# Mirrors the observed Security ordering: metadata38678293269/1 published
# pending56392930570 before original38678278927 completed successfully; callback
#38678584212 executed reconciliation. Normalized identities below must now recover
# using rich creator evidence, while combined records omit that evidence.
for history_case in latest-owned latest-foreign null-actor missing-actor unknown-state page-two-owned page-two-absent budget unavailable-page duplicate-page wrong-head-url same-second foreign-same-second first-page-stop ignore-old-malformed overfull scalar malformed-row; do
  scenario="bridge-history-$history_case"
  printf '{"scenario":"%s"}\n' "$scenario" >"$tmp_dir/resolver-state-$scenario"
  case "$history_case" in
    budget|unavailable-page|duplicate-page|wrong-head-url|overfull|scalar|malformed-row)
      if run_resolver "$scenario" 100 no-local-workflow-file reconcile; then
        echo "invalid rich resolver history qualified: $history_case" >&2; exit 1
      fi ;;
    *) run_resolver "$scenario" 100 no-local-workflow-file reconcile ;;
  esac
  python3 - "$tmp_dir/resolver-state-$scenario" "$history_case" <<'PY_HISTORY'
import json
from pathlib import Path
import sys
state = json.loads(Path(sys.argv[1]).read_text())
case = sys.argv[2]
assert len(state.get("status_posts", [])) == (1 if case in {"latest-owned", "page-two-owned", "same-second", "first-page-stop", "ignore-old-malformed"} else 0), state
assert not any("/commits/" in call and call.endswith("/status") for call in state["calls"]), state
if case.startswith("page-two-"): assert 2 in state["status_pages"], state
if case == "first-page-stop": assert all(page == 1 for page in state["status_pages"]), state
if case == "budget": assert state["status_pages"] == list(range(1, 11)), state
PY_HISTORY
done

# Same-head base advancement uses historical ownership and CURRENT proof.
for scenario in bridge-cross-success bridge-cross-attempt-two bridge-cross-source-null-steps bridge-cross-running bridge-cross-earlier-attempt bridge-cross-no-proof bridge-cross-failure bridge-cross-foreign bridge-cross-replaced bridge-cross-obsolete bridge-cross-cancelled-selection; do
  printf '{"scenario":"%s"}\n' "$scenario" >"$tmp_dir/resolver-state-$scenario"
  original=no-local-workflow-file
  [[ "$scenario" != bridge-cross-no-proof ]] || original=no-prior
  [[ "$scenario" != bridge-cross-failure ]] || original=failed-predecessor
  [[ "$scenario" != bridge-cross-cancelled-selection ]] || original=completed-cancelled-missing-step
  [[ "$scenario" != bridge-cross-attempt-two ]] || original=attempt-fallback-attempt-two
  if ! run_resolver "$scenario" 100 "$original" reconcile; then
    cat "$tmp_dir/resolver-log-$scenario" >&2; exit 1
  fi
  # A later old-base metadata completion cannot reclaim current-base authority.
  if [[ "$scenario" != bridge-cross-obsolete ]]; then
    jq '.metadata_completed = true' "$tmp_dir/resolver-state-$scenario" >"$tmp_dir/recovery-state-update"
    mv "$tmp_dir/recovery-state-update" "$tmp_dir/resolver-state-$scenario"
    run_resolver "$scenario" 200 no-local-workflow-file reconcile
  fi
  python3 - "$tmp_dir/resolver-state-$scenario" "$scenario" <<'PY_RECOVERY'
import json
from pathlib import Path
import sys
state = json.loads(Path(sys.argv[1]).read_text())
expected = "success" if sys.argv[2] in {"bridge-cross-success", "bridge-cross-attempt-two", "bridge-cross-source-null-steps", "bridge-cross-running", "bridge-cross-earlier-attempt", "bridge-cross-cancelled-selection"} else "failure" if sys.argv[2] == "bridge-cross-failure" else None
posts = state.get("status_posts", [])
assert len(posts) == (1 if expected else 0), state
if expected:
    assert posts[0]["state"] == expected, state
    if sys.argv[2] == "bridge-cross-attempt-two":
        assert posts[0]["target_url"].endswith("/200/attempts/2"), state
        calls = state["calls"]
        for path in ("/actions/runs/100/attempts/2/jobs", "/actions/runs/200/attempts/2",
                     "/actions/runs/200/attempts/2/jobs"):
            assert any(path in call for call in calls), (path, calls)
        assert sum("/actions/runs/100/attempts/2/jobs" in call for call in calls) == 2, state
        assert sum("/actions/runs/200/attempts/2/jobs" in call for call in calls) == 2, state
    elif sys.argv[2] == "bridge-cross-success":
        assert posts[0]["target_url"].endswith("/200/attempts/1"), state
        assert not any("/actions/runs/100/attempts/1/jobs" in call for call in state["calls"]), state
    elif sys.argv[2] == "bridge-cross-source-null-steps":
        assert posts[0]["target_url"].endswith("/200/attempts/1"), state
        assert sum("/actions/runs/100/attempts/1/jobs" in call for call in state["calls"]) == 2, state
        assert sum("/actions/runs/200/attempts/1/jobs" in call for call in state["calls"]) == 2, state
    else:
        assert posts[0]["target_url"].endswith("/200/attempts/1"), state
PY_RECOVERY
done
for scenario in bridge-cross-source-wrong-app bridge-cross-source-wrong-title bridge-cross-source-metadata bridge-cross-source-changed bridge-cross-source-attempt-mismatch bridge-cross-source-attempt-changed; do
  printf '{"scenario":"%s"}\n' "$scenario" >"$tmp_dir/resolver-state-$scenario"
  original=no-local-workflow-file
  [[ "$scenario" != bridge-cross-source-attempt-mismatch ]] || original=attempt-fallback-attempt-two
  if run_resolver "$scenario" 100 "$original" reconcile; then
    echo "invalid independent current-base source accepted: $scenario" >&2; exit 1
  fi
  [[ "$(jq '.status_posts // [] | length' "$tmp_dir/resolver-state-$scenario")" == 0 ]] || exit 1
  if [[ "$scenario" == bridge-cross-source-attempt-changed ]]; then
    [[ "$(jq '.selected_attempt_jobs_reads // 0' "$tmp_dir/resolver-state-$scenario")" == 2 ]] || {
      echo "selected sparse source was not independently revalidated before publication" >&2; exit 1;
    }
  fi
done
printf '{"scenario":"bridge-retry"}\n' >"$tmp_dir/resolver-state-bridge-retry"
run_resolver bridge-retry 100 failed-predecessor reconcile
run_resolver bridge-retry 101 retry-success reconcile
python3 - "$tmp_dir/resolver-state-bridge-retry" <<'PY_RECOVERY'
import json
from pathlib import Path
import sys
state = json.loads(Path(sys.argv[1]).read_text())
assert [post["state"] for post in state["status_posts"]] == ["failure", "success"], state
PY_RECOVERY
printf '{"scenario":"bridge-retry","barrier_state":"error"}\n' >"$tmp_dir/resolver-state-bridge-retry"
run_resolver bridge-retry 101 retry-success reconcile
python3 - "$tmp_dir/resolver-state-bridge-retry" <<'PY_RECOVERY'
import json
from pathlib import Path
import sys
state = json.loads(Path(sys.argv[1]).read_text())
assert [post["state"] for post in state["status_posts"]] == ["success"], state
PY_RECOVERY

resolver_posts() {
  jq -r '.posts // 0' "$tmp_dir/resolver-state-$1"
}
resolver_source_listing_reads() {
  jq -r '.source_listing_reads // 0' "$tmp_dir/resolver-state-$1"
}
resolver_source_listing_waits() {
  jq -c '.source_listing_waits // []' "$tmp_dir/resolver-state-$1"
}
for scenario in success metadata-last metadata-first consumed fresh-changed fresh-base-branch fresh-head-repository ordinary-failure stale-pr wrong-tuple wrong-association malformed-path fork-empty ambiguous-post original-failure preflight prior-noop prior-cancelled-between-steps prior-cancelled-admission prior-ambiguous prior-unavailable prior-incomplete prior-missing-step prior-oversized source-oversized source-transient-row-count source-transient-missing-source source-empty-then-complete source-third-read-complete source-incomplete-then-malformed source-persistent-incomplete source-empty-persistent source-malformed-schema source-identity-mismatch source-malformed-row source-malformed-repository source-scalar-response source-array-response same-id-rerun prior-rerun-skipped queued-callback queued-new-revision queued-equal queued-equal-started queued-equal-missing queued-equal-malformed queued-equal-incomplete queued-equal-wrong-job prior-queued-old pending-callback pending-new-revision pending-equal pending-equal-started pending-equal-missing pending-equal-malformed pending-equal-incomplete pending-equal-wrong-job pending-equal-started-step pending-callback-started pending-callback-malformed pending-callback-attempt pending-callback-concluded prior-pending-old history-multi history-ceiling history-ambiguous-tail history-duplicate history-missing-current history-before-floor history-overcap history-incomplete history-missing-total history-malformed-total history-inconsistent-total history-malformed-page history-unavailable-page admission-delayed admission-zero admission-distinct admission-marker-failed admission-marker-cancelled admission-marker-incomplete admission-marker-missing admission-marker-malformed admission-marker-duplicate-ids admission-marker-string-id admission-marker-oversized admission-marker-duplicate-step partial-admission cancelled-pending-zero cancelled-pending-nonempty cancelled-pending-incomplete cancelled-pending-malformed cancelled-pending-missing cancelled-pending-unknown cancelled-pending-rerun cancelled-pending-started; do
  printf '{"scenario":"%s"}\n' "$scenario" >"$tmp_dir/resolver-state-$scenario"
done
for target_coverage_case in truncated missing-total malformed-total overcount invalid-id empty-pages duplicate inconsistent-total zero multi; do
  target_coverage_scenario="target-jobs-$target_coverage_case"
  printf '{"scenario":"%s"}\n' "$target_coverage_scenario" >"$tmp_dir/resolver-state-$target_coverage_scenario"
  case "$target_coverage_case" in
    zero|multi)
      run_resolver "$target_coverage_scenario"
      expected_posts=0
      [[ "$target_coverage_case" != multi ]] || expected_posts=1
      [[ "$(resolver_posts "$target_coverage_scenario")" == "$expected_posts" ]] || {
        echo "complete target job coverage selected the wrong gate: $target_coverage_case" >&2
        exit 1
      }
      ;;
    *)
      if run_resolver "$target_coverage_scenario"; then
        echo "resolver accepted invalid target job coverage: $target_coverage_case" >&2
        exit 1
      fi
      [[ "$(resolver_posts "$target_coverage_scenario")" == 0 ]] || {
        echo "invalid target job coverage admitted a POST: $target_coverage_case" >&2
        exit 1
      }
      grep -Fq 'malformed or incomplete target jobs' "$tmp_dir/resolver-log-$target_coverage_scenario" || {
        echo "invalid target job coverage did not fail at coverage validation: $target_coverage_case" >&2
        exit 1
      }
      ;;
  esac
done

# A queued resolver cannot admit a target created after its own callback.
# The target's later callback remains eligible; no external receipt is needed.
for chronology_case in before-target missing-created invalid-created fresh-created; do
  chronology_scenario="chronology-$chronology_case"
  printf '{"scenario":"%s"}\n' "$chronology_scenario" >"$tmp_dir/resolver-state-$chronology_scenario"
  run_resolver "$chronology_scenario"
  [[ "$(resolver_posts "$chronology_scenario")" == 0 && "$(<"$tmp_dir/resolver-output-$chronology_scenario")" == 'accepted_job_ids=[]' ]] || {
    echo "unproved target creation chronology admitted a POST: $chronology_case" >&2; exit 1;
  }
done
[[ "$(jq '.target_reads' "$tmp_dir/resolver-state-chronology-fresh-created")" == 2 ]] || {
  echo "target chronology was not rechecked immediately before admission" >&2; exit 1;
}
run_resolver chronology-before-target 200 no-local-workflow-file admit 9001
[[ "$(resolver_posts chronology-before-target)" == 1 ]] || {
  echo "target's later callback did not resolve a target refused by the earlier queued resolver" >&2; exit 1;
}

# A denied or ambiguous publisher stays failed, but the non-cancelled guard
# exposes existing legacy recovery after independent original success.
for scenario in publisher-denied publisher-ambiguous publisher-cancelled publisher-unassessed; do
  printf '{"scenario":"%s"}\n' "$scenario" >"$tmp_dir/resolver-state-$scenario"
  run_resolver "$scenario" 200 pending-predecessor
  [[ "$(resolver_posts "$scenario")" == 0 ]] || { echo "publisher failure bypassed pending original proof: $scenario" >&2; exit 1; }
  run_resolver "$scenario"
  expected_posts=1
  [[ "$scenario" != publisher-cancelled && "$scenario" != publisher-unassessed ]] || expected_posts=0
  [[ "$(resolver_posts "$scenario")" == "$expected_posts" ]] || { echo "publisher legacy recovery violated native outcome: $scenario" >&2; exit 1; }
done

run_resolver success
run_resolver success
[[ "$(resolver_posts success)" == 1 ]] || { echo "duplicate completion replayed a targeted rerun" >&2; exit 1; }
run_resolver metadata-last 200
[[ "$(resolver_posts metadata-last)" == 1 ]] || { echo "metadata completion after original success was not resolved" >&2; exit 1; }
run_resolver metadata-first 200 pending-predecessor
[[ "$(resolver_posts metadata-first)" == 0 ]] || { echo "pending original admitted a rerun" >&2; exit 1; }
run_resolver metadata-first 100 pending-predecessor
[[ "$(resolver_posts metadata-first)" == 1 ]] || { echo "later original completion did not resolve metadata deferral" >&2; exit 1; }
for scenario in consumed fresh-changed fresh-base-branch fresh-head-repository ordinary-failure stale-pr wrong-tuple wrong-association malformed-path; do
  run_resolver "$scenario"
  [[ "$(resolver_posts "$scenario")" == 0 ]] || { echo "resolver reran rejected target: $scenario" >&2; exit 1; }
done
# Each resolver phase stops at the same live stale tuple, before its own
# workflow/run lookups, predecessor history, barrier reads or any writes.
for resolver_phase in preflight admit reconcile; do
  printf '{"scenario":"stale-pr"}\n' >"$tmp_dir/resolver-state-stale-pr"
  run_resolver stale-pr 100 no-local-workflow-file "$resolver_phase"
  jq -e '.calls == [
    "GET /repos/example/firemud/actions/runs/100",
    "GET /repos/example/firemud/actions/workflows/ci.yml",
    "GET /repos/example/firemud/pulls/123"
  ] and (.posts // 0) == 0 and (.status_posts // [] | length) == 0' \
    "$tmp_dir/resolver-state-stale-pr" >/dev/null || {
    echo "stale resolver phase $resolver_phase read beyond attribution and the current pull" >&2; exit 1
  }
  case "$resolver_phase" in
    preflight) [[ "$(<"$tmp_dir/resolver-output-stale-pr")" == 'eligible=false' ]] ;;
    admit|reconcile) [[ "$(<"$tmp_dir/resolver-output-stale-pr")" == 'accepted_job_ids=[]' ]] ;;
  esac
done
for scenario in source-transient-row-count source-transient-missing-source source-empty-then-complete; do
  run_resolver "$scenario"
  [[ "$(resolver_posts "$scenario")" == 1 && "$(resolver_source_listing_reads "$scenario")" == 2 &&
    "$(resolver_source_listing_waits "$scenario")" == '[1]' ]] || {
    echo "valid incomplete source listing was not reread before admission: $scenario" >&2; exit 1;
  }
  grep -F "Exact-head source listing is incomplete (read 1/3):" "$tmp_dir/resolver-log-$scenario" >/dev/null || {
    echo "source-list retry diagnostic was missing: $scenario" >&2; exit 1;
  }
done
run_resolver source-third-read-complete
[[ "$(resolver_posts source-third-read-complete)" == 1 &&
  "$(resolver_source_listing_reads source-third-read-complete)" == 3 &&
  "$(resolver_source_listing_waits source-third-read-complete)" == '[1,2]' ]] || {
  echo "third-read source recovery exceeded or bypassed the read/wait budget" >&2; exit 1;
}
if run_resolver source-incomplete-then-malformed; then
  echo "source listing that became malformed did not fail closed" >&2; exit 1
fi
[[ "$(resolver_posts source-incomplete-then-malformed)" == 0 &&
  "$(resolver_source_listing_reads source-incomplete-then-malformed)" == 2 &&
  "$(resolver_source_listing_waits source-incomplete-then-malformed)" == '[1]' ]] || {
  echo "source listing retried after becoming malformed" >&2; exit 1;
}
grep -F 'Exact-head source coverage rejected: classification=malformed-row, total_count=1, returned_rows=1, source_present=false, limit=20.' \
  "$tmp_dir/resolver-log-source-incomplete-then-malformed" >/dev/null || {
  echo "source listing that became malformed lost its classification" >&2; exit 1;
}
for scenario in source-persistent-incomplete source-empty-persistent; do
  if run_resolver "$scenario"; then
    echo "persistent exact-head source undercoverage did not fail closed: $scenario" >&2; exit 1
  fi
  [[ "$(resolver_posts "$scenario")" == 0 && "$(resolver_source_listing_reads "$scenario")" == 3 &&
    "$(resolver_source_listing_waits "$scenario")" == '[1,2]' ]] || {
    echo "persistent source undercoverage exceeded or bypassed the read budget: $scenario" >&2; exit 1;
  }
done
grep -F 'Exact-head source coverage remains incomplete after 3 reads: classification=incomplete-row-count, total_count=3, returned_rows=2, source_present=true, limit=20.' \
  "$tmp_dir/resolver-log-source-persistent-incomplete" >/dev/null || {
  echo "persistent source undercoverage diagnostic did not report exact counts" >&2; exit 1;
}
grep -F 'Exact-head source coverage remains incomplete after 3 reads: classification=incomplete-missing-source, total_count=0, returned_rows=0, source_present=false, limit=20.' \
  "$tmp_dir/resolver-log-source-empty-persistent" >/dev/null || {
  echo "persistent empty source listing was not reported as missing its event source" >&2; exit 1;
}
for scenario in source-malformed-schema source-identity-mismatch source-oversized source-malformed-row source-malformed-repository source-scalar-response source-array-response; do
  if run_resolver "$scenario"; then
    echo "malformed, misattributed, or over-limit source listing was accepted: $scenario" >&2; exit 1
  fi
  [[ "$(resolver_posts "$scenario")" == 0 && "$(resolver_source_listing_reads "$scenario")" == 1 &&
    "$(resolver_source_listing_waits "$scenario")" == '[]' ]] || {
    echo "malformed, misattributed, or over-limit source listing was retried or admitted: $scenario" >&2; exit 1;
  }
  case "$scenario" in
    source-malformed-schema) expected_diagnostic='classification=malformed-created-at, total_count=2, returned_rows=2, source_present=true, limit=20.' ;;
    source-identity-mismatch) expected_diagnostic='classification=identity-mismatch, total_count=2, returned_rows=2, source_present=true, limit=20.' ;;
    source-oversized) expected_diagnostic='classification=overflow-total-count, total_count=21, returned_rows=2, source_present=true, limit=20.' ;;
    source-malformed-row) expected_diagnostic='classification=malformed-row, total_count=1, returned_rows=1, source_present=false, limit=20.' ;;
    source-malformed-repository) expected_diagnostic='classification=malformed-row-repository, total_count=2, returned_rows=2, source_present=true, limit=20.' ;;
    source-scalar-response|source-array-response) expected_diagnostic='classification=malformed-response, total_count=unknown, returned_rows=unknown, source_present=false, limit=20.' ;;
  esac
  grep -F "Exact-head source coverage rejected: $expected_diagnostic" "$tmp_dir/resolver-log-$scenario" >/dev/null || {
    echo "source-list rejection omitted its cause or bounded numeric evidence: $scenario" >&2; exit 1;
  }
done
run_resolver fork-empty 100 fork-empty-association
[[ "$(resolver_posts fork-empty)" == 1 ]] || { echo "resolver lost fork/empty-association attribution" >&2; exit 1; }
if run_resolver ambiguous-post; then
  echo "ambiguous rerun POST did not fail closed" >&2
  exit 1
fi
[[ "$(resolver_posts ambiguous-post)" == 1 ]] || { echo "ambiguous POST was replayed" >&2; exit 1; }
if run_resolver ambiguous-post; then
  echo "a prior ambiguous admission with a still-visible attempt 1 did not require recovery" >&2
  exit 1
fi
[[ "$(resolver_posts ambiguous-post)" == 1 ]] || { echo "later completion replayed an ambiguous POST" >&2; exit 1; }
if run_resolver same-id-rerun; then
  echo "initial ambiguous same-ID admission did not fail closed" >&2; exit 1
fi
jq '.resolver_attempt = 2' "$tmp_dir/resolver-state-same-id-rerun" >"$tmp_dir/resolver-state-update"
mv "$tmp_dir/resolver-state-update" "$tmp_dir/resolver-state-same-id-rerun"
if run_resolver same-id-rerun; then
  echo "current resolver rerun hid its ambiguous first attempt" >&2; exit 1
fi
[[ "$(resolver_posts same-id-rerun)" == 1 ]] || { echo "same-ID resolver rerun replayed admission" >&2; exit 1; }
for scenario in queued-callback queued-new-revision queued-equal pending-callback pending-new-revision pending-equal; do
  run_resolver "$scenario"
  [[ "$(resolver_posts "$scenario")" == 1 ]] || { echo "later waiting callback poisoned current resolution: $scenario" >&2; exit 1; }
  run_resolver "$scenario" 200 no-local-workflow-file admit 9001
  [[ "$(resolver_posts "$scenario")" == 1 ]] || { echo "successor callback repeated consumed admission: $scenario" >&2; exit 1; }
done
run_resolver preflight 100 no-local-workflow-file preflight
[[ "$(resolver_posts preflight)" == 0 && "$(<"$tmp_dir/resolver-output-preflight")" == 'eligible=true' ]] || {
  echo "preflight performed admission or lost native eligibility output" >&2; exit 1;
}
for scenario in prior-noop prior-cancelled-between-steps; do
  run_resolver "$scenario"
  [[ "$(resolver_posts "$scenario")" == 1 ]] || { echo "clean skipped admission blocked resolution" >&2; exit 1; }
done
for scenario in prior-ambiguous prior-cancelled-admission prior-unavailable prior-incomplete prior-missing-step prior-oversized source-oversized prior-rerun-skipped prior-queued-old queued-equal-started queued-equal-missing queued-equal-malformed queued-equal-incomplete queued-equal-wrong-job pending-equal-started pending-equal-missing pending-equal-malformed pending-equal-incomplete pending-equal-wrong-job pending-equal-started-step pending-callback-started pending-callback-malformed pending-callback-attempt pending-callback-concluded prior-pending-old history-ambiguous-tail history-duplicate history-missing-current history-before-floor history-overcap history-incomplete history-missing-total history-malformed-total history-inconsistent-total history-malformed-page history-unavailable-page; do
  if run_resolver "$scenario"; then
    echo "unproved prior admission did not require recovery: $scenario" >&2; exit 1
  fi
  [[ "$(resolver_posts "$scenario")" == 0 ]] || { echo "unproved prior admission was replayed" >&2; exit 1; }
done
for scenario in history-multi history-ceiling; do
  run_resolver "$scenario"
  [[ "$(resolver_posts "$scenario")" == 1 ]] || { echo "complete resolver history did not admit once: $scenario" >&2; exit 1; }
  expected_pages=3
  [[ "$scenario" != history-ceiling ]] || expected_pages=10
  jq -e --argjson pages "$expected_pages" '.history_pages == [range(1; $pages + 1)]' \
    "$tmp_dir/resolver-state-$scenario" >/dev/null || { echo "resolver history pagination was incomplete: $scenario" >&2; exit 1; }
done
for scenario in prior-oversized history-overcap; do
  [[ "$(jq '.history_pages | length' "$tmp_dir/resolver-state-$scenario")" == 1 ]] || {
    echo "resolver fetched more history after observing the API ceiling: $scenario" >&2; exit 1;
  }
done
[[ "$(jq '[.calls[] | select(endswith("/actions/runs/9001/attempts/1/jobs"))] | length' "$tmp_dir/resolver-state-prior-rerun-skipped")" == 0 ]] || {
  echo "historical rerun relied on a latest skipped snapshot over its ambiguous first attempt" >&2; exit 1;
}
run_resolver admission-delayed
[[ "$(<"$tmp_dir/resolver-output-admission-delayed")" == 'accepted_job_ids=[2000]' ]] || {
  echo "acknowledged POST did not publish its exact job ID" >&2; exit 1;
}
run_resolver admission-delayed 200 no-local-workflow-file admit 9001
[[ "$(resolver_posts admission-delayed)" == 1 && "$(<"$tmp_dir/resolver-output-admission-delayed")" == 'accepted_job_ids=[]' ]] || {
  echo "confirmed admission replayed while target attempt remained one" >&2; exit 1;
}
run_resolver admission-zero 200 pending-predecessor
[[ "$(resolver_posts admission-zero)" == 0 && "$(<"$tmp_dir/resolver-output-admission-zero")" == 'accepted_job_ids=[]' ]] || {
  echo "successful zero-POST admission did not publish an empty set" >&2; exit 1;
}
run_resolver admission-zero 100 no-local-workflow-file admit 9001
[[ "$(resolver_posts admission-zero)" == 1 ]] || { echo "confirmed zero-POST no-op poisoned later admission" >&2; exit 1; }
run_resolver admission-distinct
run_resolver admission-distinct 201 no-local-workflow-file admit 9001
jq -e '.post_jobs == [2000,2001]' "$tmp_dir/resolver-state-admission-distinct" >/dev/null || {
  echo "one acknowledged job blocked a distinct eligible gate or replayed itself" >&2; exit 1;
}
[[ "$(<"$tmp_dir/resolver-output-admission-distinct")" == 'accepted_job_ids=[2001]' ]] || {
  echo "admission output included a previously acknowledged job" >&2; exit 1;
}
for scenario in admission-marker-failed admission-marker-cancelled admission-marker-incomplete admission-marker-missing admission-marker-malformed admission-marker-duplicate-ids admission-marker-string-id admission-marker-oversized admission-marker-duplicate-step; do
  run_resolver "$scenario"
  if run_resolver "$scenario" 200 no-local-workflow-file admit 9001; then
    echo "uncertain native confirmation allowed a later admission: $scenario" >&2; exit 1;
  fi
  [[ "$(resolver_posts "$scenario")" == 1 ]] || { echo "uncertain confirmation replayed a POST: $scenario" >&2; exit 1; }
done
if run_resolver partial-admission; then
  echo "partial admission did not fail closed" >&2; exit 1;
fi
if run_resolver partial-admission 200 no-local-workflow-file admit 9001; then
  echo "partial admission did not require explicit recovery" >&2; exit 1;
fi
[[ "$(resolver_posts partial-admission)" == 2 ]] || { echo "partial admission replayed a POST" >&2; exit 1; }
run_resolver cancelled-pending-zero
[[ "$(resolver_posts cancelled-pending-zero)" == 1 ]] || { echo "cancelled-before-start zero-job callback blocked admission" >&2; exit 1; }
for scenario in cancelled-pending-nonempty cancelled-pending-incomplete cancelled-pending-malformed cancelled-pending-missing cancelled-pending-unknown cancelled-pending-rerun cancelled-pending-started; do
  if run_resolver "$scenario"; then
    echo "uncertain cancelled callback was treated as never admitted: $scenario" >&2; exit 1;
  fi
  [[ "$(resolver_posts "$scenario")" == 0 ]] || { echo "uncertain cancelled callback admitted a POST: $scenario" >&2; exit 1; }
done
if run_resolver original-failure 100 failed-predecessor; then
  echo "resolver accepted failed original proof" >&2
  exit 1
fi
[[ "$(resolver_posts original-failure)" == 0 ]] || { echo "failed original admitted a rerun" >&2; exit 1; }

# History starts at the earliest frozen eligible target, including ties. Old
# substantive evidence and unrelated earlier traffic do not widen that window.
for scenario in window-old-source window-boundary-admitted window-boundary-ambiguous window-final-admitted window-final-ambiguous window-source-expiry window-ties window-new-target; do
  printf '{"scenario":"%s"}\n' "$scenario" >"$tmp_dir/resolver-state-$scenario"
  source_id=100
  [[ "$scenario" != window-source-expiry ]] || source_id=200
  if [[ "$scenario" == *ambiguous ]]; then
    if run_resolver "$scenario" "$source_id"; then
      echo "target-boundary ambiguous admission was ignored: $scenario" >&2; exit 1
    fi
  else
    run_resolver "$scenario" "$source_id"
  fi
  python3 - "$tmp_dir/resolver-state-$scenario" "$scenario" <<'PY_WINDOW'
import json
from pathlib import Path
import sys
state = json.loads(Path(sys.argv[1]).read_text())
scenario = sys.argv[2]
assert state["history_floor"] == "2026-07-30T02:00:00Z"
expected = [2000] if scenario in {"window-old-source", "window-new-target"} else [2001] if scenario == "window-ties" else []
assert state.get("post_jobs", []) == expected, (scenario, state)
if "final" in scenario:
    assert state["history_pages"] == [1, 2, 3], state
if scenario == "window-new-target":
    assert state["target_reads_by_id"]["201"] == 1, state
PY_WINDOW
done
# Ineligible or consumed targets need neither history nor recovery inference.
for scenario in ordinary-failure consumed chronology-missing-created chronology-invalid-created; do
  printf '{"scenario":"%s"}\n' "$scenario" >"$tmp_dir/resolver-state-$scenario"
  run_resolver "$scenario"
  python3 - "$tmp_dir/resolver-state-$scenario" <<'PY_WINDOW'
import json
from pathlib import Path
import sys
state = json.loads(Path(sys.argv[1]).read_text())
assert not state.get("history_pages") and not state.get("posts"), state
PY_WINDOW
done

echo "PR required-gate context contract checks passed"

# Activated callers preserve native proof and require acknowledged pending barriers.
PUBLISH_SCRIPT="$ROOT_DIR/.github/actions/publish-required-gate-status/publish-required-gate-status.sh"
python3 - "$ROOT_DIR" <<'PY_PUBLISH'
from pathlib import Path
import os
import subprocess
import sys
import yaml
root = Path(sys.argv[1])
action = yaml.load((root / ".github/actions/publish-required-gate-status/action.yml").read_text(), Loader=yaml.BaseLoader)
assert set(action["inputs"]) == {"assessment", "gate-name", "workflow-name", "workflow-file", "workflow-path"}
assert all(value["required"] == "true" for value in action["inputs"].values())
assert action["outputs"]["publication"]["value"] == "${{ steps.publish.outputs.publication }}"
callers = (
    ("ci.yml", "validation-gate", "Validation Gate", "CI — Validation"),
    ("security.yml", "security-gate", "Security Gate", "Security Gate"),
    ("codeql.yml", "codeql-gate", "CodeQL Gate", "CodeQL Analysis"),
    ("license-scan.yml", "license-gate", "License Gate", "License Gate"),
    ("smoke.yml", "smoke-gate", "Smoke Gate", "PR Smoke Gate"),
)
for filename, job_id, gate, workflow_name in callers:
    data = yaml.load((root / ".github/workflows" / filename).read_text(), Loader=yaml.BaseLoader)
    job = data["jobs"][job_id]
    assert job["permissions"] == {"contents": "read", "checks": "read", "actions": "read", "pull-requests": "read", "statuses": "write"}
    # The new write permission is confined to the required gate job.
    assert "statuses" not in data.get("permissions", {})
    assert all("statuses" not in value.get("permissions", {}) for key, value in data["jobs"].items() if key != job_id)
    steps = job["steps"]
    preserve = next(step for step in steps if step.get("id") == "preserved_gate")
    publishers = [step for step in steps if step.get("uses") == "./.github/actions/publish-required-gate-status"]
    assert len(publishers) == 1
    publisher = publishers[0]
    assert publisher["name"] == "Publish pending required gate status"
    assert publisher["id"] == "publish-pending-status"
    assert publisher["if"] == preserve["if"]
    assert publisher["with"] == {
        "assessment": "${{ steps.preserved_gate.outputs.assessment }}", "gate-name": gate,
        "workflow-name": workflow_name, "workflow-file": filename, "workflow-path": f".github/workflows/{filename}",
    }
    guard = next(step for step in steps if step.get("name") == "Report dependency-deferred required gate")
    assert guard["if"] == preserve["if"].replace("${{ ", "${{ !cancelled() && ", 1)
    assert guard["env"] == {"PUBLISHER_OUTCOME": "${{ steps.publish-pending-status.outcome }}", "ASSESSMENT": "${{ steps.preserved_gate.outputs.assessment }}", "PUBLICATION": "${{ steps.publish-pending-status.outputs.publication }}"}
    assert steps.index(publisher) == steps.index(preserve) + 1
    assert steps.index(guard) == steps.index(publisher) + 1
    assert not any("continue-on-error" in step for step in (preserve, publisher, guard))
    # Execute each actual caller guard: only these complete outcome pairs pass.
    allowed = {("dependency-deferred", "pending-acknowledged"), ("success", "unchanged"),
               ("success", "success-acknowledged"), ("success", "pending-acknowledged")}
    for outcome in ("success", "failure", "skipped", "cancelled", ""):
        for assessment in ("dependency-deferred", "success", "failure", "", "unknown"):
            for publication in ("pending-acknowledged", "success-acknowledged", "unchanged", "", "unknown"):
                result = subprocess.run(["bash", "-e", "-c", guard["run"]],
                                        env={**os.environ, "PUBLISHER_OUTCOME": outcome, "ASSESSMENT": assessment, "PUBLICATION": publication},
                                        capture_output=True, text=True, check=False)
                expected = 0 if outcome == "success" and (assessment, publication) in allowed else 1
                assert result.returncode == expected, (filename, outcome, assessment, publication, result)

PY_PUBLISH
mkdir "$tmp_dir/producer-bin"
cat >"$tmp_dir/producer-bin/gh" <<'EOF_PRODUCER_GH'
#!/usr/bin/env bash
set -euo pipefail
if [[ "${GITHUB_OUTPUT}" != "${PRODUCER_OUTPUT_PATH}" ]]; then
  exec "${MOCK_ORIGINAL_GH}" "$@"
fi
python3 - "$@" <<'PY_PRODUCER_GH'
import json
import os
from pathlib import Path
import sys
args = sys.argv[1:]
state_path = Path(os.environ["PRODUCER_STATE"])
state = json.loads(state_path.read_text())
scenario = state["scenario"]
method = args[args.index("--method") + 1]
endpoint = next(arg for arg in args if arg.startswith("/repos/"))
head, base, old_base = "a" * 40, "b" * 40, "c" * 40
repo = "example/firemud"
head_repo = "fork-owner/firemud" if scenario == "deferred-fork" else repo
current_attempt = 2 if scenario == "deferred-owned-earlier-attempt" else 1
api_url = f"https://api.github.com/repos/{repo}/statuses/{head}"
run_url = f"https://github.com/{repo}/actions/runs/"
creator = {"id": 41898282, "login": "github-actions[bot]", "type": "Bot"}
state.setdefault("calls", []).append(f"{method} {endpoint}")

def rich_history_case(scenario, barrier, page):
    # Native GET /statuses/<head> is a newest-first array with creator; the
    # combined projection above has the same IDs but deliberately no creator.
    case = scenario.removeprefix("bridge-").removeprefix("history-")
    older = {**barrier, "id": 499, "created_at": "2026-10-14T00:00:00Z",
             "creator": {"id": 99, "login": "foreign", "type": "User"}}
    unrelated = [{**barrier, "id": 1000 + (page - 1) * 100 + index, "context": f"other-{page}-{index}",
                  "created_at": "2026-10-15T01:00:00Z"} for index in range(100)]
    if case == "latest-owned": return [barrier, older]
    if case == "latest-foreign": return [{**barrier, "creator": older["creator"]}, {**older, "creator": barrier["creator"]}]
    if case == "null-actor": return [{**barrier, "creator": None}]
    if case == "missing-actor": return [{key: value for key, value in barrier.items() if key != "creator"}]
    if case == "unknown-state": return [{**barrier, "state": "unknown"}]
    if case == "page-two-owned": return unrelated if page == 1 else [barrier, older]
    if case == "page-two-absent": return unrelated if page == 1 else []
    if case == "budget": return unrelated
    if case == "unavailable-page":
        if page == 1: return unrelated
        raise RuntimeError("status page unavailable")
    if case == "duplicate-page": return unrelated if page == 1 else [{**unrelated[0], "id": 1000}]
    if case == "wrong-head-url": return [{**barrier, "url": barrier["url"].replace("a" * 40, "b" * 40)}]
    if case == "same-second": return [barrier, {**older, "created_at": barrier["created_at"]}]
    if case == "foreign-same-second": return [{**barrier, "creator": older["creator"]}, {**older, "creator": barrier["creator"], "created_at": barrier["created_at"]}]
    if case == "first-page-stop":
        if page != 1: raise RuntimeError("older pages must not be read")
        return [barrier] + unrelated[:99]
    if case == "ignore-old-malformed": return [barrier, "bad"]
    if case == "overfull": return unrelated + [barrier]
    if case == "scalar": return "bad"
    if case == "malformed-row": return ["bad"]
    raise AssertionError(case)

result = None
exit_status = 0
if method == "POST":
    assert endpoint == f"/repos/{repo}/statuses/{head}", endpoint
    fields = dict(arg.split("=", 1) for arg in args if "=" in arg)
    state.setdefault("posts", []).append(fields)
    result = {"id": 501, "url": api_url, "creator": creator,
              "state": fields["state"], "context": fields["context"], "target_url": fields["target_url"],
              "created_at": "2026-10-15T00:00:00Z", "updated_at": "2026-10-15T00:00:00Z"}
    # Deliberately no sha/app_id: those fields do not exist in native statuses.
    if scenario in {"ack-denied", "ack-ambiguous"}:
        exit_status = 1
    elif scenario == "ack-wrong-url":
        result["url"] = api_url.replace(head, base)
    elif scenario == "ack-missing-creator":
        result.pop("creator")
    elif scenario == "ack-missing-id":
        result.pop("id")
    elif scenario == "ack-bad-timestamp":
        result["created_at"] = "unknown"
    elif scenario == "ack-wrong-state":
        result["state"] = "success"
elif endpoint.endswith("/actions/workflows/ci.yml"):
    result = {"id": 42, "name": "CI — Validation", "path": ".github/workflows/ci.yml"}
elif endpoint.endswith("/pulls/123"):
    state["pr_reads"] = state.get("pr_reads", 0) + 1
    result = {"number": 123, "state": "open", "base": {"sha": base, "ref": "develop", "repo": {"full_name": repo}},
              "head": {"sha": head, "ref": "proof-branch", "repo": {"full_name": head_repo}}}
    if scenario in {"tuple-replaced", "durable-tuple-replaced"} and state["pr_reads"] > 1:
        result["base"]["sha"] = old_base
elif endpoint.endswith(f"/commits/{head}/status") or endpoint.endswith(f"/statuses/{head}"):
    state["status_reads"] = state.get("status_reads", 0) + 1
    barrier_state = "pending"
    if scenario in {"deferred-owned-failure", "success-owned-failure"}:
        barrier_state = "failure"
    elif scenario in {"deferred-owned-error", "success-owned-error"}:
        barrier_state = "error"
    elif scenario in {"deferred-owned-success", "success-owned-success"}:
        barrier_state = "success"
    barrier = {"id": 500, "url": api_url, "created_at": "2026-10-15T00:00:00Z", "context": "Validation Gate", "state": barrier_state,
               "target_url": f"{run_url}{300 if current_attempt == 2 else 200}/attempts/1", "creator": creator}
    if scenario.endswith("foreign"):
        barrier["creator"] = {"id": 99, "login": "foreign", "type": "User"}
    if scenario == "status-replaced" and state["status_reads"] > 1:
        barrier["id"] = 999
    if scenario == "durable-status-replaced" and state["status_reads"] > 1:
        barrier["id"] = 999
    if scenario in {"deferred-owned-current-pending", "status-arrived-current-pending", "status-arrived-current-foreign", "durable-current-wrong-app", "durable-current-missing-publisher", "durable-tuple-replaced", "durable-status-replaced"}:
        barrier["target_url"] = f"{run_url}200/attempts/1"
    if scenario == "status-arrived-current-foreign":
        barrier["creator"] = {"id": 99, "login": "foreign", "type": "User"}
    absent = scenario in {"deferred-absent", "deferred-fork", "success-absent"} or scenario.startswith("ack-") or scenario.startswith("current-")
    rich = [] if absent else [barrier]
    if scenario in {"status-arrived-current-pending", "status-arrived-stale-pending", "status-arrived-current-foreign"} and state["status_reads"] == 1:
        rich = []
    combined = {"sha": head, "total_count": len(rich), "statuses": [{key: value for key, value in row.items() if key != "creator"} for row in rich]}
    assert all("creator" not in row for row in combined["statuses"])
    if endpoint.endswith("/status"):
        result = combined # Actual combined projection deliberately omits creator.
    else:
        fields = dict(arg.split("=", 1) for arg in args if "=" in arg)
        assert fields["per_page"] == "100" and "--paginate" not in args
        page = int(fields["page"])
        state.setdefault("status_pages", []).append(page)
        result = rich
        if scenario.startswith("history-"):
            try:
                result = rich_history_case(scenario, barrier, page)
            except RuntimeError:
                result = None
                exit_status = 1
        if scenario == "incomplete-status":
            result = combined # Wrong endpoint shape must never qualify.
elif "/actions/runs/" in endpoint and not endpoint.endswith("/jobs"):
    historical = "/attempts/" in endpoint
    run_id = int(endpoint.split("/")[-3] if historical else endpoint.rsplit("/", 1)[1])
    assert run_id in {200, 300}, endpoint
    old = historical
    attempt = int(endpoint.rsplit("/", 1)[1]) if historical else current_attempt
    running = not old or scenario == "deferred-owned-running"
    run_base = base if scenario in {"deferred-owned-current-pending", "status-arrived-current-pending", "status-arrived-current-foreign", "durable-current-wrong-app", "durable-current-missing-publisher", "durable-tuple-replaced", "durable-status-replaced"} else old_base if run_id == 200 else base
    result = {"id": run_id, "run_attempt": attempt, "run_number": 2 if run_id == 200 else 3, "workflow_id": 42, "event": "pull_request",
              "repository": {"full_name": repo}, "head_repository": {"full_name": head_repo},
              "head_sha": head, "head_branch": "proof-branch", "name": "CI — Validation",
              "path": ".github/workflows/ci.yml", "pull_requests": [],
              "display_title": f"CI — Validation pr-123 base-{run_base} head-{head}",
              "status": "in_progress" if running else "completed",
              "conclusion": None if running else "cancelled" if scenario == "deferred-owned-cancelled" else "failure" if scenario == "deferred-owned-step-failed" else "success"}
    if old and scenario == "deferred-owned-newer":
        result["run_number"] = 4
    if old and scenario == "deferred-old-equal-number":
        result["run_number"] = 3
    if old and scenario == "deferred-old-missing-number":
        result.pop("run_number")
    if old and scenario == "deferred-old-wrong-title":
        result["display_title"] = result["display_title"].replace("pr-123", "pr-456")
    if not old and scenario == "current-wrong-tuple":
        result["head_sha"] = old_base
elif endpoint.endswith("/jobs"):
    run_id = int(endpoint.split("/")[-4])
    attempt = int(endpoint.split("/")[-2])
    old = run_id == 200 or (current_attempt == 2 and attempt == 1)
    running = not old or scenario == "deferred-owned-running"
    native_id = run_id * 10 + attempt if current_attempt == 2 else run_id * 10
    publisher = {"name": "Publish pending required gate status", "status": "in_progress" if running else "completed",
                 "conclusion": None if running else "cancelled" if scenario == "deferred-owned-cancelled" else "failure" if scenario == "deferred-owned-step-failed" else "skipped" if scenario == "deferred-old-skipped" else "success"}
    steps = [{"name": "Preserve successful required gate on metadata-only edit", "status": "completed", "conclusion": "success"}, publisher]
    if old and running:
        steps = [publisher]
    if not old and scenario == "durable-current-missing-publisher":
        steps = steps[:1]
    job = {"id": native_id, "run_id": run_id, "name": "Validation Gate", "head_sha": head,
           "status": "in_progress" if running else "completed",
           "conclusion": None if running else "cancelled" if scenario == "deferred-owned-cancelled" else "failure" if scenario == "deferred-owned-step-failed" else "success",
           "check_run_url": f"https://api.github.com/repos/{repo}/check-runs/{native_id}", "steps": steps}
    result = {"total_count": 1, "jobs": [job]}
    if scenario == "current-incomplete-jobs" and not old:
        result["total_count"] = 2
elif "/check-runs/" in endpoint:
    check_id = int(endpoint.rsplit("/", 1)[1])
    old = check_id == 2000 or (current_attempt == 2 and check_id == 3001)
    running = not old or scenario == "deferred-owned-running"
    result = {"id": check_id, "name": "Validation Gate", "head_sha": head,
              "status": "in_progress" if running else "completed",
              "conclusion": None if running else "cancelled" if scenario == "deferred-owned-cancelled" else "failure" if scenario == "deferred-owned-step-failed" else "success",
              "app": {"id": 99 if scenario == "deferred-old-wrong-app" or (not old and scenario in {"current-wrong-app", "durable-current-wrong-app"}) else 15368, "slug": "github-actions"}}
else:
    raise AssertionError(endpoint)
state_path.write_text(json.dumps(state))
if result is not None:
    print(json.dumps(result))
    if scenario == "ack-multiple" and method == "POST":
        print(json.dumps(result))
sys.exit(exit_status)
PY_PRODUCER_GH
EOF_PRODUCER_GH
chmod +x "$tmp_dir/producer-bin/gh"
run_producer() {
  local scenario="$1" assessment="$2" original="${3:-no-local-workflow-file}"
  local event_file="$tmp_dir/producer-event-$scenario" head_repository=example/firemud current_attempt=1
  [[ "$scenario" != deferred-owned-earlier-attempt ]] || current_attempt=2
  [[ "$scenario" != deferred-fork ]] || head_repository=fork-owner/firemud
  jq -n --arg head_repo "$head_repository" '{action: "edited", number: 123, repository: {full_name: "example/firemud"}, changes: {title: {from: "old"}},
    pull_request: {number: 123, base: {sha: ("b" * 40), ref: "develop", repo: {full_name: "example/firemud"}},
      head: {sha: ("a" * 40), ref: "proof-branch", repo: {full_name: $head_repo}}}}' >"$event_file"
  printf '{"scenario":"%s"}\n' "$scenario" >"$tmp_dir/producer-state-$scenario"
  : >"$tmp_dir/producer-output-$scenario"
  PATH="$tmp_dir/producer-bin:$PATH" GH_TOKEN=test-token GITHUB_REPOSITORY=example/firemud \
    GITHUB_EVENT_NAME=pull_request GITHUB_EVENT_PATH="$event_file" GITHUB_RUN_ID=300 GITHUB_RUN_ATTEMPT="$current_attempt" \
    GITHUB_OUTPUT="$tmp_dir/producer-output-$scenario" PRODUCER_OUTPUT_PATH="$tmp_dir/producer-output-$scenario" \
    PRODUCER_STATE="$tmp_dir/producer-state-$scenario" MOCK_ORIGINAL_GH="$tmp_dir/gh" \
    GH_SCENARIO="$original" GH_FAILURE_MODE=none GH_RETRY_COUNT_FILE="$tmp_dir/producer-proof-count-$scenario" \
    BASE_SHA=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb HEAD_SHA=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa \
    PR_NUMBER=123 ASSESSMENT="$assessment" REQUIRED_GATE_NAME='Validation Gate' EXPECTED_WORKFLOW_NAME='CI — Validation' \
    EXPECTED_WORKFLOW_FILE=ci.yml EXPECTED_WORKFLOW_PATH=.github/workflows/ci.yml \
    bash "$PUBLISH_SCRIPT" >"$tmp_dir/producer-log-$scenario" 2>&1
}
for scenario in deferred-absent deferred-fork deferred-owned-pending deferred-owned-current-pending deferred-owned-earlier-attempt deferred-owned-newer deferred-old-equal-number deferred-old-missing-number deferred-owned-failure deferred-owned-error deferred-owned-success deferred-owned-running deferred-owned-cancelled deferred-owned-step-failed success-owned-pending success-owned-failure success-owned-error success-assessment-pending status-replaced status-arrived-current-pending status-arrived-stale-pending status-arrived-current-foreign tuple-replaced durable-tuple-replaced durable-status-replaced deferred-foreign deferred-old-wrong-app deferred-old-wrong-title deferred-old-skipped success-absent success-owned-success success-foreign; do
  assessment=dependency-deferred
  [[ "$scenario" != success-* ]] || assessment=success
  original=no-local-workflow-file
  [[ "$scenario" != success-assessment-pending ]] || original=pending-predecessor
  if ! run_producer "$scenario" "$assessment" "$original"; then
    cat "$tmp_dir/producer-log-$scenario" >&2; exit 1
  fi
  python3 - "$tmp_dir/producer-state-$scenario" "$tmp_dir/producer-output-$scenario" "$scenario" <<'PY_PUBLISH'
import json
from pathlib import Path
import sys
state = json.loads(Path(sys.argv[1]).read_text())
scenario = sys.argv[3]
unchanged = scenario in {"status-replaced", "status-arrived-stale-pending", "status-arrived-current-foreign", "tuple-replaced", "durable-tuple-replaced", "durable-status-replaced", "deferred-owned-newer", "deferred-old-equal-number", "deferred-old-missing-number", "deferred-foreign", "deferred-old-wrong-app", "deferred-old-wrong-title", "deferred-old-skipped", "success-absent", "success-owned-success", "success-foreign"}
expected = "unchanged" if unchanged else "success-acknowledged" if scenario in {"success-owned-pending", "success-owned-failure", "success-owned-error"} else "pending-acknowledged"
assert Path(sys.argv[2]).read_text().strip() == f"publication={expected}", (scenario, state)
already_durable = scenario in {"deferred-owned-current-pending", "deferred-owned-earlier-attempt", "status-arrived-current-pending"}
assert len(state.get("posts", [])) == (0 if unchanged or already_durable else 1), state
if not unchanged and not already_durable:
    assert state["posts"][0]["target_url"] == f"https://github.com/example/firemud/actions/runs/300/attempts/{2 if scenario == 'deferred-owned-earlier-attempt' else 1}", state
    assert state["posts"][0]["state"] == expected.split("-")[0], state
PY_PUBLISH
done
# Refreshed cancellation-only proof must acknowledge a pending status, even
# when the caller originally assessed success. It never acknowledges success.
run_producer success-assessment-pending success cancellation-pending
[[ "$(<"$tmp_dir/producer-output-success-assessment-pending")" == publication=pending-acknowledged ]] || exit 1
[[ "$(jq -r '.posts[0].state' "$tmp_dir/producer-state-success-assessment-pending")" == pending ]] || exit 1

for history_case in latest-owned latest-foreign null-actor missing-actor unknown-state page-two-owned page-two-absent budget unavailable-page duplicate-page wrong-head-url same-second foreign-same-second first-page-stop ignore-old-malformed overfull scalar malformed-row; do
  scenario="history-$history_case"
  case "$history_case" in
    budget|unavailable-page|duplicate-page|wrong-head-url|overfull|scalar|malformed-row)
      if run_producer "$scenario" success; then
        echo "invalid rich producer history qualified: $history_case" >&2; exit 1
      fi ;;
    *) run_producer "$scenario" success ;;
  esac
  python3 - "$tmp_dir/producer-state-$scenario" "$tmp_dir/producer-output-$scenario" "$history_case" <<'PY_HISTORY'
import json
from pathlib import Path
import sys
state = json.loads(Path(sys.argv[1]).read_text())
case = sys.argv[3]
expected = "success-acknowledged" if case in {"latest-owned", "page-two-owned", "same-second", "first-page-stop", "ignore-old-malformed"} else "unchanged" if case in {"latest-foreign", "foreign-same-second", "null-actor", "missing-actor", "unknown-state", "page-two-absent"} else None
assert Path(sys.argv[2]).read_text().strip() == (f"publication={expected}" if expected else ""), state
assert len(state.get("posts", [])) == (1 if expected == "success-acknowledged" else 0), state
assert not any("/commits/" in call and call.endswith("/status") for call in state["calls"]), state
if case.startswith("page-two-"): assert 2 in state["status_pages"], state
if case == "first-page-stop": assert all(page == 1 for page in state["status_pages"]), state
if case == "budget": assert state["status_pages"] == list(range(1, 11)), state
PY_HISTORY
done

for scenario in success-assessment-failed incomplete-status current-wrong-app current-wrong-tuple current-incomplete-jobs durable-current-wrong-app durable-current-missing-publisher ack-denied ack-ambiguous ack-wrong-url ack-missing-creator ack-missing-id ack-bad-timestamp ack-wrong-state ack-multiple; do
  assessment=dependency-deferred
  original=no-local-workflow-file
  if [[ "$scenario" == success-assessment-failed ]]; then assessment=success; original=failed-predecessor; fi
  if run_producer "$scenario" "$assessment" "$original"; then
    echo "invalid publication succeeded: $scenario" >&2; exit 1
  fi
  [[ ! -s "$tmp_dir/producer-output-$scenario" ]] || { echo "failed publication emitted native-success allowance" >&2; exit 1; }
  python3 - "$tmp_dir/producer-state-$scenario" "$scenario" <<'PY_PUBLISH'
import json
from pathlib import Path
import sys
state = json.loads(Path(sys.argv[1]).read_text())
assert len(state.get("posts", [])) == (1 if sys.argv[2].startswith("ack-") else 0), state
PY_PUBLISH
done

echo "Required-gate status producer contract checks passed"

# Exercise the temporary failed-producer verifier separately: passing producer
# proof above is unchanged and remains the only runtime qualification path.
node - "$smoke_clock_fixture" "$ROOT_DIR/.github/workflows/smoke.yml" <<'NODE'
const assert = require("node:assert/strict");
const fs = require("node:fs");
const script = fs.readFileSync(process.argv[2], "utf8");
const icons = [...fs.readFileSync(process.argv[3], "utf8").matchAll(/const statusIcon = \(value\) => \{[\s\S]*?\n\s*\};/g)];
assert.equal(icons.length, 2);
for (const [declaration] of icons) {
  const statusIcon = new Function(`${declaration}; return statusIcon;`)();
  assert.equal(statusIcon("failure (known temporary PLAY exception)"), "❌");
  assert.equal(statusIcon("failure"), "❌");
  assert.equal(statusIcon("success"), "✅");
  assert.equal(statusIcon("cancelled"), "⚪");
  assert.equal(statusIcon("skipped"), "⏭️");
}
const bytes = fs.readFileSync(process.argv[2] + ".producer");
const start = script.indexOf("function isRuntimeSourceWorkflowPath(");
const end = script.indexOf("// Commit objects", start);
const fn = script.slice(start, end);
const workflowPath = ".github/workflows/runtime-images.yml";
const isRuntimeSourceWorkflowPath = new Function("workflowPath", `${script.slice(start,
  script.indexOf("function isSuccessfulRuntimeWorkflowDefinition(", start))}; return isRuntimeSourceWorkflowPath;`)(workflowPath);
const evidencePendingStart = script.indexOf("function hasPendingCanonicalSmokeTerminalEvidence(");
const evidencePendingEnd = script.indexOf("// Canonical-transition diagnostic acceptance", evidencePendingStart);
const hasPendingCanonicalSmokeTerminalEvidence = new Function(
  `${script.slice(evidencePendingStart, evidencePendingEnd)}; return hasPendingCanonicalSmokeTerminalEvidence;`)();
const repositoryName = "benhook1013/FireMUD";
const canonicalSmokeJobName = "PR Full-Stack Smoke (runtime-required=true)";
const canonicalRuntimeWorkflowSha256 = require("node:crypto").createHash("sha256").update(bytes).digest("hex");
const legacyRefreshBytes = fs.readFileSync(process.argv[2] + ".legacy-producer");
const digest = source => require("node:crypto").createHash("sha256").update(source).digest("hex");
assert(bytes.includes("Runtime refresh claim generation"), "the canonical typed producer must supply its base-ref claim marker");
const legacyDigest = script.match(/const canonicalLegacyRuntimeWorkflowSha256 = "([0-9a-f]{64})";/)[1];
assert.equal(legacyDigest, digest(legacyRefreshBytes), "the fail-red digest must match the executed historical workflow");
const canonicalLegacyRuntimeWorkflowSha256 = legacyDigest;
const canonicalPlayClassifierSha256 = JSON.parse(script.match(/const canonicalPlayClassifierSha256 = (\{[\s\S]*?\});/)[1]);
const classifierDefinitions = JSON.parse(fs.readFileSync(process.argv[2] + ".classifiers.json", "utf8"));
const headSha = "a".repeat(40), baseSha = "b".repeat(40), mergeSha = "c".repeat(40);
const workflowSha = "d".repeat(40);
const identity = {headSha, baseSha, mergeSha, baseRef: "develop"};
const run = {id: 99, run_attempt: 2, event: "pull_request", conclusion: "success"};
const failures = ["Run credential-free full-stack smoke", "Require successful runtime smoke and authenticated cleanup"];
const step = (name, conclusion) => ({name, conclusion, status: "completed"});
const source = {...run, status: "completed", conclusion: "success", path: workflowPath,
  repository: {full_name: repositoryName}, workflow_id: 7, head_repository: {full_name: repositoryName}, head_sha: headSha,
  display_title: `Build Runtime Images secure-pr-artifact pr-3390 base-${baseSha} head-${headSha} merge-${mergeSha} mode-required`};
const candidate = {id: 123, run_id: 99, run_attempt: 2, head_sha: headSha, name: canonicalSmokeJobName,
  status: "completed", conclusion: "success", check_run_url: `https://api.github.com/repos/${repositoryName}/check-runs/123`,
  steps: [...failures.map(name => step(name, "success")), step("Stop smoke stack", "success"),
    step("Known canonical transition PLAY failure with successful authenticated cleanup", "success"),
    step("Export fixed-tag preview image artifact", "skipped"), step("Upload preview image artifact", "skipped")]};
async function verify(mutate = () => {}, event = "pull_request", knownPlay = true, allowIncompleteSteps = false, allowOrdinary = false) {
  const data = structuredClone({pr: "3390", consumerRepository: repositoryName, run, identity, source, candidate, jobs: [candidate], latest: {...source},
    eventHeadRepository: repositoryName,
    currentPullRequest: {state: "open", head: {sha: headSha, repo: {full_name: repositoryName}},
      base: {ref: "develop", repo: {full_name: repositoryName}}, merge_commit_sha: mergeSha,
      labels: [{name: "canonical-play-transition"}]},
    currentBase: {ref: "refs/heads/develop", object: {sha: baseSha}},
    definitions: {...classifierDefinitions,
      [workflowPath]: {type: "file", path: workflowPath, encoding: "base64", content: bytes.toString("base64"), size: bytes.length}}});
  if (event === "repository_dispatch") {
    data.claimTag = "f".repeat(40);
    data.claimBaseRef = "develop";
    data.run.event = data.source.event = data.latest.event = event;
    data.source.head_branch = data.latest.head_branch = "develop";
    data.source.head_sha = data.latest.head_sha = workflowSha;
    data.candidate.head_sha = data.jobs[0].head_sha = workflowSha;
    data.jobs.push({id: 124, name: "Derive Runtime Image Metadata", run_id: data.source.id,
      run_attempt: data.source.run_attempt, head_sha: workflowSha, status: "completed", conclusion: "success",
      steps: [step(`Runtime refresh claim generation 1 attempt ${data.source.run_attempt} tag ${data.claimTag}`, "success")]});
  }
  if (!knownPlay) {
    data.candidate.steps.find(step => step.name ===
      "Known canonical transition PLAY failure with successful authenticated cleanup").conclusion = "skipped";
  }
  mutate(data);
  if (data.legacyDefinition) {
    data.definitions[workflowPath].content = legacyRefreshBytes.toString("base64");
    data.definitions[workflowPath].size = legacyRefreshBytes.length;
  }
  const contentRequests = [];
  const github = {request: async () => ({data: data.source}), paginate: async () => data.jobs,
    rest: {actions: {getWorkflow: async () => ({data: {id: 7, path: workflowPath, name: "Build Runtime Images"}}),
      getWorkflowRun: async () => ({data: data.latest})}, pulls: {get: async () => ({data: data.currentPullRequest})},
      git: {getRef: async ({ref}) => {
        if (ref.startsWith("tags/")) {
          const hash = require("node:crypto").createHash("sha256").update(data.claimBaseRef).digest("hex");
          const expected = `tags/firemud-runtime-refresh-intent/v1/pr-${data.pr}/${data.identity.mergeSha}/${hash}/g1`;
          if (ref !== expected) throw Object.assign(new Error("claim ref not found"), {status: 404});
          return {data: {ref: `refs/${expected}`, object: {type: "tag", sha: data.claimTag}}};
        }
        assert.equal(ref, `heads/${data.identity.baseRef}`);
        return {data: data.currentBase};
      }},
      repos: {getContent: async ({owner, repo, path, ref}) => {
        assert.equal(`${owner}/${repo}`, repositoryName);
        assert.equal(ref, path === workflowPath && event === "repository_dispatch" ? workflowSha : data.identity.mergeSha,
          "workflow attestation must use its executed revision; classifier attestation must use the verified merge");
        contentRequests.push(path);
        if (!data.definitions[path]) throw Object.assign(new Error("definition unavailable"), {status: 404});
        return {data: data.definitions[path]};
      }}}};
  const verifier = knownPlay ? "verifyKnownPlayFailure" : "verifyCanonicalSmokeProducer";
  const accepted = await new Function("github", "prNumber", "repositoryName", "canonicalSmokeJobName", "workflowPath",
    "canonicalRuntimeWorkflowSha256", "canonicalLegacyRuntimeWorkflowSha256", "canonicalPlayClassifierSha256", "positiveInteger", "withTransientGitHubRetry", "context", "owner", "repo", "require", "data",
    `${fn}; return ${verifier}(data.run, data.candidate, data.identity, ${allowIncompleteSteps}, ${allowOrdinary});`)(
      github, data.pr, data.consumerRepository, canonicalSmokeJobName, workflowPath, canonicalRuntimeWorkflowSha256,
      canonicalLegacyRuntimeWorkflowSha256, canonicalPlayClassifierSha256,
      value => Number.isSafeInteger(value) && value > 0, (_label, call) => call(),
      {payload: {repository: {default_branch: "develop"}, pull_request: {head: {repo: {full_name: data.eventHeadRepository}}}}},
      "benhook1013", "FireMUD", require, data);
  const proofPaths = knownPlay && accepted !== "ordinary"
    ? [workflowPath, ...Object.keys(classifierDefinitions)] : [workflowPath];
  if (accepted === "snapshot-pending") {
    assert.deepEqual(contentRequests, proofPaths.slice(0, contentRequests.length));
  } else if (accepted) {
    assert.deepEqual(contentRequests, proofPaths);
  }
  return accepted;
}
// Final attempt authority remains separate from PR identity and label authority.
class TerminalGitHubRequestError extends Error {}
const retryHelpersStart = script.indexOf("function isRetryableGitHubStatus(");
const retryHelpersEnd = script.indexOf("async function withTransientGitHubRetry(", retryHelpersStart);
const transientCodeList = script.match(/const transientTransportCodes = new Set\(\[([\s\S]*?)\]\);/);
assert.ok(retryHelpersStart >= 0 && retryHelpersEnd > retryHelpersStart && transientCodeList);
const transientTransportCodes = [...transientCodeList[1].matchAll(/"([^"]+)"/g)].map(match => match[1]);
const isTransientGitHubFailure = new Function("TerminalGitHubRequestError", "retryableStatuses", "transientTransportCodes",
  `${script.slice(retryHelpersStart, retryHelpersEnd)}; return isTransientGitHubFailure;`)(
    TerminalGitHubRequestError, new Set([408, 425, 429]), new Set(transientTransportCodes));
async function retryWithProviderDelay(status, headers, deadline) {
  const end = script.indexOf("// Current producer definition", retryHelpersEnd);
  const sleeps = [];
  let now = 0, calls = 0;
  const execute = new Function("TerminalGitHubRequestError", "retryableStatuses", "Date", "setTimeout",
    "core", "started", "timeoutMs", `${script.slice(retryHelpersStart, end)}; return withTransientGitHubRetry;`);
  const retry = execute(TerminalGitHubRequestError, new Set([408, 425, 429]), {now: () => now},
    (resolve, milliseconds) => {sleeps.push(milliseconds); now += milliseconds; resolve();},
    {warning() {}}, 0, 90000);
  const error = Object.assign(new Error("provider refused the request"), {status, response: {headers}});
  try {
    await retry("fixture", async () => {if (++calls === 1) throw error;}, deadline);
    return {calls, sleeps, rejected: false};
  } catch (rejected) {
    assert.ok(rejected === error || rejected.cause === error);
    return {calls, sleeps, rejected: true};
  }
}
async function finalAttemptCheck(latest, error = null, onLookup = () => {},
  selected = {id: 99, run_attempt: 2, conclusion: "success"}) {
  const start = script.indexOf("async function readLatestCanonicalAttempt(");
  const end = script.indexOf("async function verifyFailedPullCanonicalRefresh(", start);
  const check = new Function("github", "withTransientGitHubRetry", "owner", "repo",
    "TerminalGitHubRequestError", "retryableStatuses", "isTransientGitHubFailure", "core", "positiveInteger",
    `${script.slice(start, end)}; return isCurrentCanonicalAttempt;`)(
      {rest: {actions: {getWorkflowRun: async ({run_id}) => {
        assert.equal(run_id, selected.id);
        await onLookup();
        if (error) throw error;
        return {data: latest};
      }}}}, (_label, call) => call(), "benhook1013", "FireMUD", TerminalGitHubRequestError,
      new Set([408, 425, 429]), isTransientGitHubFailure, {warning: () => {}},
      value => Number.isSafeInteger(value) && value > 0);
  return check(selected);
}
assert.ok(script.includes("const refreshDiscoveryTimeoutMs = prerequisiteAndQueueAllowanceMinutes * 60 * 1000;"));
assert.ok(script.includes("const completedSnapshotTimeoutMs = 8 * snapshotSleepMs;"));
// A failed original event may recover only through a newer exact verified exception.
const refreshStart = script.indexOf("async function verifyFailedPullCanonicalRefresh(");
const refreshEnd = script.indexOf("// Commit objects", refreshStart);
const runtimeTitle = script.slice(script.indexOf("function runtimeDisplayTitle("),
  script.indexOf("// Preserve the difference between", script.indexOf("function runtimeDisplayTitle(")));
const exactRuntimeJobs = script.slice(script.indexOf("function listExactRuntimeJobs("),
  script.indexOf("async function verifyCanonicalSmokeProducer("));
const refreshFunction = runtimeTitle + exactRuntimeJobs + script.slice(refreshStart, refreshEnd);
const cancelledTypedFunction = script.slice(script.indexOf("function isReplaceableTypedProducer("), refreshStart);
const isReplaceableTypedProducer = new Function("prNumber", "positiveInteger", "repositoryName", "isRuntimeSourceWorkflowPath", "context",
  `${runtimeTitle}${cancelledTypedFunction}; return isReplaceableTypedProducer;`)("3390", value => Number.isSafeInteger(value) && value > 0,
    repositoryName, isRuntimeSourceWorkflowPath, {payload: {repository: {default_branch: "develop"}}});
async function recoveredFailure(options = {}, selectedRun = null, selectedIdentity = identity, raw = false) {
  const original = selectedRun ?? {id: 98, event: "pull_request", status: "completed", conclusion: "failure", ...options.original};
  const replacement = options.absent ? null : {...source, head_sha: workflowSha, head_branch: "develop",
    id: original.id + 1, run_attempt: 2, event: "repository_dispatch",
    status: "completed", conclusion: "success", ...options.replacement};
  const selectedTitle = `Build Runtime Images secure-pr-artifact pr-3390 base-${selectedIdentity.baseSha} ` +
    `head-${selectedIdentity.headSha} merge-${selectedIdentity.mergeSha} mode-required`;
  const selectedCandidate = {...candidate, run_id: replacement?.id, run_attempt: replacement?.run_attempt,
    head_sha: workflowSha, conclusion: replacement?.conclusion, ...options.candidate};
  let verified = 0, queries = 0;
  async function verifyReplacement(selected, job, proofIdentity, knownPlay, allowIncompleteSteps, allowOrdinary) {
    if (knownPlay) verified++;
    assert.deepEqual(proofIdentity, selectedIdentity);
    assert.equal(selected, replacement);
    assert.deepEqual(job, options.noProducer ? undefined : selectedCandidate);
    return verify(data => {
      data.identity = structuredClone(selectedIdentity);
      Object.assign(data.run, structuredClone(replacement));
      for (const native of [data.source, data.latest]) Object.assign(native, structuredClone(replacement), {
        display_title: selectedTitle, head_sha: workflowSha,
      });
      Object.assign(data.candidate, structuredClone(selectedCandidate));
      Object.assign(data.jobs[0], structuredClone(selectedCandidate));
      const metadata = data.jobs[1];
      metadata.run_id = data.source.id;
      metadata.run_attempt = data.source.run_attempt;
      metadata.steps[0].name =
        `Runtime refresh claim generation 1 attempt ${data.source.run_attempt} tag ${data.claimTag}`;
      data.claimBaseRef = selectedIdentity.baseRef;
      if (options.noProducer) data.jobs = [];
      data.currentPullRequest.head.sha = selectedIdentity.headSha;
      data.currentPullRequest.base.ref = selectedIdentity.baseRef;
      data.currentPullRequest.merge_commit_sha = selectedIdentity.mergeSha;
      data.currentBase = {ref: `refs/heads/${selectedIdentity.baseRef}`, object: {sha: selectedIdentity.baseSha}};
      if (options.legacyProof) {
        data.legacyDefinition = true;
        for (const job of [data.candidate, data.jobs[0]]) {
          for (const step of job.steps) if (failures.includes(step.name)) step.conclusion = "failure";
        }
      }
      if (options.mutateProof) options.mutateProof(data);
    }, "repository_dispatch", knownPlay, allowIncompleteSteps, allowOrdinary);
  }
  const execute = new Function("repositoryName", "prNumber", "positiveInteger", "findMatchingRuntimeImagesRun",
    "withTransientGitHubRetry", "github", "owner", "repo", "canonicalSmokeJobName", "verifyKnownPlayFailure",
    "verifyCanonicalSmokeProducer", "context", "isReplaceableTypedProducer", "provesOrdinaryTypedFailure",
    `${refreshFunction}; return verifyFailedPullCanonicalRefresh;`);
  const recover = execute(options.repository || repositoryName, "3390", value => Number.isSafeInteger(value) && value > 0,
    async (event, title, selected) => {
      queries++;
      assert.equal(event, "repository_dispatch");
      assert.deepEqual(selected, selectedIdentity);
      assert.equal(title, selectedTitle);
      if (options.lookupError) throw options.lookupError;
      return replacement;
    }, (_label, call) => call(), {paginate: async (route, input) => {
      assert.ok(Number.isSafeInteger(replacement.run_attempt) && replacement.run_attempt > 0,
        "sparse or invalid list attempts cannot read attempt-bound jobs");
      assert.ok(["success", "failure"].includes(replacement.conclusion),
        "sparse or invalid list conclusions cannot read terminal attempt jobs");
      assert.equal(route, "GET /repos/{owner}/{repo}/actions/runs/{run_id}/attempts/{attempt_number}/jobs");
      assert.equal(input.run_id, replacement.id); assert.equal(input.attempt_number, replacement.run_attempt);
      return options.noProducer ? [] : [selectedCandidate];
    }, rest: {actions: {getWorkflowRun: async ({run_id}) => {
      assert.equal(run_id, replacement.id);
      return {data: {...replacement, ...options.latest}};
    }}}}, "benhook1013", "FireMUD", canonicalSmokeJobName,
    (selected, job, proofIdentity, allowIncompleteSteps, allowOrdinary) =>
      verifyReplacement(selected, job, proofIdentity, true, allowIncompleteSteps, allowOrdinary),
    (selected, job, proofIdentity, requireTerminalSmokeProof) =>
      verifyReplacement(selected, job, proofIdentity, false, requireTerminalSmokeProof),
    {payload: {pull_request: {head: {repo: {full_name: options.headRepository || repositoryName}}}}}, isReplaceableTypedProducer,
    async () => false);
  const proof = await recover(original, selectedIdentity);
  return {accepted: raw ? proof : proof?.status === "verified" ? true
    : proof?.status === "snapshot-pending" ? "snapshot-pending" : proof, verified, queries};
}
// Proof errors in a successful exception attempt must fail closed.
const failedStart = script.indexOf('// A continued probe');
const failedEnd = script.indexOf('if (fullSmokeJob?.conclusion !== "success")', failedStart);
const failedBranch = script.slice(failedStart, failedEnd);
async function failedProof(error, event = "pull_request") {
  const warnings = [], failures = [], outputs = [];
  const core = {warning: value => warnings.push(value), setFailed: value => failures.push(value),
    setOutput: (...value) => outputs.push(value)};
  const execute = new Function("fullSmokeJob", "matching", "canonicalSmokeJobName", "currentIdentity",
    "verifyKnownPlayFailure", "TerminalGitHubRequestError", "core",
    `return (async () => { smokeGatePolling: while (true) { ${failedBranch} break; } })();`);
  await execute(candidate, {...source, event}, canonicalSmokeJobName, identity,
    async () => {throw error;}, TerminalGitHubRequestError, core);
  assert.deepEqual(failures, ["Canonical PLAY transition exception could not be verified; runtime qualification remains blocked."]);
  assert.equal(warnings.length, 1);
  assert.match(warnings[0], /^Canonical PLAY transition exception proof is unavailable:/);
  assert.deepEqual(outputs, []);
}
// Exercise the actual marker-consumption branch with real exact-attempt proof,
// including a completed row whose conclusion arrives after its status.
async function pendingMarkerSnapshot(conclusions, duplicate = false) {
  let now = 0, snapshots = 0, proofReads = 0, finalReads = 0, writes = 0, latestJob;
  const outputs = [], failures = [];
  const matching = {...source, event: "repository_dispatch", head_sha: workflowSha, head_branch: "develop"};
  const selectedIdentity = {...identity, sourceEvent: "repository_dispatch", canonicalPlayEligible: true};
  const core = {warning() {}, setFailed: value => failures.push(value), setOutput: (...value) => outputs.push(value)};
  core.summary = {addHeading() {return this;}, addRaw() {return this;}, async write() {writes++;}};
  const execute = new Function("matching", "canonicalSmokeJobName", "currentIdentity", "verifyKnownPlayFailure",
    "verifyCanonicalSmokeProducer", "TerminalGitHubRequestError", "isTransientGitHubFailure", "core",
    "resolveCurrentIdentity", "identityKey", "isCurrentCanonicalAttempt", "Date", "setTimeout", "sleepMs",
    "completedSnapshotTimeoutMs", "readJob",
    `return (async () => { let requireCurrentIdentity = false, incompleteRefreshKey = null, incompleteRefreshObservedAt = null;
      const started = 0, timeoutMs = 100;
      smokeGatePolling: while (Date.now() - started < timeoutMs) {
        const fullSmokeJob = readJob(); const typedRuntimeProof = true;
        let canonicalProducerVerified = (await verifyCanonicalSmokeProducer(matching, fullSmokeJob, currentIdentity, true)) === true;
        ${failedBranch} break;
      } })();`);
  await execute(matching, canonicalSmokeJobName, selectedIdentity, async (run, job, selected, incomplete, ordinary) => {
    proofReads++;
    assert.equal(run, matching); assert.equal(job, latestJob); assert.equal(selected, selectedIdentity);
    assert.equal(incomplete, true);
    const incompleteMarker = latestJob.steps.find(step => step.name.startsWith("Known canonical transition")).conclusion == null;
    assert.equal(ordinary, incompleteMarker ? true : undefined);
    return verify(data => {data.candidate.steps = structuredClone(latestJob.steps);}, "repository_dispatch", true, true, ordinary === true);
  }, async () => verify(data => {
    Object.assign(data.run, data.source);
    data.candidate.steps = structuredClone(latestJob.steps);
  }, "repository_dispatch", false, true), TerminalGitHubRequestError, isTransientGitHubFailure, core,
    async () => selectedIdentity, selected => JSON.stringify(selected), async run => {
      finalReads++;
      return finalAttemptCheck(matching, null, () => {}, run);
    }, {now: () => now}, resolve => {now += 10; resolve();}, 10, 30, () => {
      latestJob = structuredClone({...candidate, head_sha: workflowSha});
      const marker = latestJob.steps.find(step => step.name.startsWith("Known canonical transition"));
      const conclusion = conclusions[Math.min(snapshots++, conclusions.length - 1)];
      if (conclusion === undefined) delete marker.conclusion;
      else marker.conclusion = conclusion;
      if (duplicate) latestJob.steps.push({...marker});
      return latestJob;
    });
  return {failures, outputs, now, snapshots, proofReads, finalReads, writes};
}
async function selectedProducerFinalFence(event, moved = false, superseded = false, rerunDuringIdentity = false, duringFinal = null) {
  const outputs = [], failures = [], required = [];
  let proofs = 0, sleeps = 0, attemptChanged = false, attemptReads = 0, labelRemoved = false, now = 0;
  const typed = event === "repository_dispatch";
  const priorAttemptReads = typed ? 1 : 2;
  const core = {warning: () => {}, setFailed: x => failures.push(x), setOutput: (...x) => outputs.push(x)};
  core.summary = {addHeading() {return this;}, addRaw() {return this;}, async write() {}};
  const execute = new Function("fullSmokeJob", "matching", "canonicalSmokeJobName", "currentIdentity",
    "verifyKnownPlayFailure", "TerminalGitHubRequestError", "core", "resolveCurrentIdentity",
    "identityKey", "isCurrentCanonicalAttempt", "setTimeout", "sleepMs", "Date",
    `return (async () => { let requireCurrentIdentity = false, iterations = 0;
      const started = 0, timeoutMs = 100;
      smokeGatePolling: while (iterations++ < ${superseded ? 2 : 1}) { ${failedBranch} break; } })();`);
  await execute(candidate, {...source, event}, canonicalSmokeJobName, identity, async () =>
    ++proofs === 1 && superseded ? "attempt-superseded" : true,
    TerminalGitHubRequestError, core, async (_label, current) => {
      required.push(current);
      attemptChanged = rerunDuringIdentity;
      if (attemptReads === priorAttemptReads) {
        if (["closed", "head", "retarget"].includes(duringFinal)) return {obsolete: true};
        if (duringFinal === "deadline") now = 100;
        if (typed && duringFinal === "rerun") attemptChanged = true;
      }
      return {...identity, canonicalPlayEligible: !labelRemoved,
        ...(current ? {sourceEvent: "repository_dispatch"} : {}),
        ...(current && (moved || attemptReads === priorAttemptReads && duringFinal === "base")
          ? {baseSha: "e".repeat(40), mergeSha: "f".repeat(40)} : {})};
    }, selected => { const {canonicalPlayEligible, ...tuple} = selected; return JSON.stringify(tuple); },
    async selected => {
      attemptReads++;
      if (typed && attemptReads === 2) {
        assert.equal(required.length, 2, "typed PLAY rechecks the comparison before the final attempt");
        if (duringFinal === "attempt-deadline") now = 100;
      }
      if (attemptReads === 2 && duringFinal === "label") return finalAttemptCheck({...selected, status: "completed"}, null, () => {
        labelRemoved = true;
      }, selected);
      return !attemptChanged;
    }, resolve => {sleeps++; resolve();}, 0, {now: () => now});
  assert.equal(proofs, superseded ? 2 : 1);
  assert.equal(sleeps, superseded || rerunDuringIdentity || duringFinal === "rerun" ? 1 : 0);
  const fenceCount = typed && (duringFinal === null || duringFinal === "label") && !moved && !rerunDuringIdentity
    ? (duringFinal === null ? 4 : 3) : !(typed && moved) && !rerunDuringIdentity ? 2 : 1;
  assert.deepEqual(required, Array((proofs - (superseded ? 1 : 0)) * fenceCount).fill(event === "repository_dispatch"));
  assert.deepEqual(failures, duringFinal === "label"
    ? ["Canonical PLAY transition exception label is absent or no longer eligible."] : []);
  assert.equal(outputs.length, ["label", "deadline"].includes(duringFinal) || (typed && (moved || duringFinal)) || rerunDuringIdentity ? 0 : 1,
    "an exception must retain its exact attempt through the final live identity read");
}
// Execute the failed-run branch so proof errors retain the deterministic failure diagnostic.
const legacyFailedStart = script.indexOf('if (matching.conclusion !== "success")');
const legacyFailedEnd = script.indexOf("async function fenceCompletedRuntimeIdentity", legacyFailedStart);
const legacyFailedBranch = exactRuntimeJobs + script.slice(legacyFailedStart, legacyFailedEnd);
// Ordinary recovery brackets the final comparison with source reads.
// The diagnostic exception keeps its separate final live label check.
async function recoveredFinalFence(disposition, change = null) {
  let finalAttempts = 0, postAttemptFences = 0, resumedPolling = false, now = 0;
  const outputs = [], failures = [];
  const selected = {...source, id: 98, event: "pull_request", conclusion: "failure"};
  const selectedIdentity = {...identity, sourceEvent: "pull_request", canonicalPlayEligible: true};
  const proofRun = {id: 99, run_attempt: 2, conclusion: "success"};
  const core = {info() {}, warning() {}, setFailed: value => failures.push(value), setOutput: (...value) => outputs.push(value)};
  core.summary = {addHeading() {return this;}, addRaw() {return this;}, async write() {}};
  const execute = new Function("matching", "repositoryName", "github", "owner", "repo", "canonicalSmokeJobName",
    "currentIdentity", "withTransientGitHubRetry", "verifyKnownPlayFailure", "isCurrentPullRequestObsolete",
    "TerminalGitHubRequestError", "core", "verifyFailedPullCanonicalRefresh", "context", "resolveCurrentIdentity",
    "identityKey", "positiveInteger", "isCurrentCanonicalAttempt", "setTimeout", "sleepMs", "onResume", "Date", "started", "timeoutMs",
    `return (async () => { let requireCurrentIdentity = false, iterations = 0;
      let absentRefreshKey = null, discoveredRefreshKey = null, absentRefreshObservedAt = null;
      let incompleteRefreshKey = null, incompleteRefreshObservedAt = null, sameTupleCancellationDeadline = null;
      smokeGatePolling: while (iterations++ < 1) { ${legacyFailedBranch} break; }
      onResume(); })();`);
  await execute(selected, repositoryName, {paginate: async () => [candidate]}, "benhook1013", "FireMUD",
    canonicalSmokeJobName, selectedIdentity, (_label, call) => call(), async () => false, async () => false,
    TerminalGitHubRequestError, core, async () => ({status: disposition, run: proofRun}),
    {payload: {pull_request: {head: {repo: {full_name: repositoryName}}}}}, async (_label, live) => {
      assert.equal(live, true);
      if (finalAttempts > 0) {
        postAttemptFences++;
        if (["closed", "head", "retarget"].includes(change)) return {obsolete: true};
        if (change === "unavailable") return null;
        if (change === "deadline") now = 1000;
      }
      return {...selectedIdentity, sourceEvent: "repository_dispatch",
        canonicalPlayEligible: change !== "label" || finalAttempts === 0,
        ...(finalAttempts > 0 && change === "base" ? {baseSha: "e".repeat(40), mergeSha: "f".repeat(40)} : {})};
    }, selected => JSON.stringify([selected.baseRef, selected.baseSha, selected.headSha, selected.mergeSha, selected.sourceEvent]),
    value => Number.isSafeInteger(value) && value > 0, async selected => {
      assert.deepEqual(selected, proofRun);
      finalAttempts++;
      if (finalAttempts === 2) assert.equal(postAttemptFences, 1);
      return change !== "rerun-at-final-attempt" || finalAttempts < 2;
    }, resolve => resolve(), 0, () => {resumedPolling = true;}, {now: () => now}, 0, 1000);
  const reachedSecondAttempt = [null, "rerun-at-final-attempt"].includes(change);
  assert.equal(finalAttempts, 1 + Number(reachedSecondAttempt) + Number(change === null));
  assert.equal(postAttemptFences, change === null ? 3 : 1);
  assert.deepEqual(failures, disposition === "verified" && change === "label"
    ? ["Canonical PLAY transition exception label is absent or no longer eligible."] : []);
  assert.deepEqual(outputs, disposition === "verified" && change === null ? [["known_play_exception", "true"]] : []);
  assert.equal(resumedPolling, ["base", "unavailable", "rerun-at-final-attempt", "deadline"].includes(change),
    "changed or unavailable final identity resumes polling; obsolete identity exits");
}
async function failedLegacyProof(stage, error, event = "pull_request") {
  const warnings = [], failures = [], outputs = [];
  const github = {paginate: async () => {
    if (stage === "jobs") throw error;
    return stage === "malformed-jobs" ? {} : [candidate];
  }};
  const core = {warning: value => warnings.push(value), setFailed: value => failures.push(value),
    setOutput: (...value) => outputs.push(value)};
  const execute = new Function("matching", "repositoryName", "github", "owner", "repo",
    "canonicalSmokeJobName", "currentIdentity", "withTransientGitHubRetry", "verifyKnownPlayFailure",
    "isCurrentPullRequestObsolete", "TerminalGitHubRequestError", "core", "verifyFailedPullCanonicalRefresh", "context", "resolveCurrentIdentity", "identityKey",
    `return (async () => { let absentRefreshKey = null, discoveredRefreshKey = null, absentRefreshObservedAt = null;
      let incompleteRefreshKey = null, incompleteRefreshObservedAt = null, sameTupleCancellationDeadline = null;
      smokeGatePolling: while (true) { ${legacyFailedBranch} break; } })();`);
  await execute({...source, conclusion: "failure", event}, repositoryName, github, "benhook1013", "FireMUD", canonicalSmokeJobName,
    identity, (_label, call) => call(), async () => {throw error;}, async () => false,
    TerminalGitHubRequestError, core, async () => false,
    {payload: {pull_request: {head: {repo: {full_name: repositoryName}}}}},
    async () => ({...identity, canonicalPlayEligible: true}), selected => { const {canonicalPlayEligible, ...tuple} = selected; return JSON.stringify(tuple); });
  assert.deepEqual(failures, ["Runtime images run 99 did not complete successfully: run=failure"]);
  assert.equal(warnings.length, 1);
  assert.match(warnings[0], /^Canonical PLAY transition exception proof is unavailable:/);
  assert.deepEqual(outputs, []);
}
// Run the production polling loop and timeout handler with a fake clock.
const loopStart = script.indexOf("let currentIdentity = null;");
const replacementVerifier = script.indexOf("async function verifySameTupleReplacementProof(", loopStart);
const pollStart = script.indexOf("smokeGatePolling: while", replacementVerifier);
assert.ok(loopStart >= 0 && replacementVerifier > loopStart && pollStart > replacementVerifier);
const actualPollingLoop = runtimeTitle + exactRuntimeJobs + cancelledTypedFunction + script.slice(loopStart, replacementVerifier) + script.slice(pollStart);
async function sameTupleProof(marker, ordinaryProof, exceptionProof, omitJobAttempt = false) {
  const replacement = {...source, event: "repository_dispatch", head_sha: workflowSha};
  const job = {...candidate, head_sha: workflowSha, steps: candidate.steps.map(value =>
    value.name.startsWith("Known canonical transition") ? {...value, conclusion: marker} : value)};
  if (omitJobAttempt) delete job.run_attempt;
  const verifiers = [];
  const proof = new Function("positiveInteger", "withTransientGitHubRetry", "github", "owner", "repo",
    "repositoryName", "canonicalSmokeJobName", "verifyCanonicalSmokeProducer", "verifyKnownPlayFailure",
    `${exactRuntimeJobs}${script.slice(replacementVerifier, pollStart)}; return verifySameTupleReplacementProof;`)(
      Number.isSafeInteger, (_label, call) => call(), {paginate: async (_route, input) => {
        assert.equal(input.run_id, replacement.id);
        assert.equal(input.attempt_number, replacement.run_attempt);
        return [job];
      }}, "benhook1013", "FireMUD", repositoryName, canonicalSmokeJobName,
      async () => {verifiers.push("ordinary"); return ordinaryProof;},
      async () => {verifiers.push("exception"); return exceptionProof;});
  return {result: await proof(replacement, identity), verifiers};
}
async function pendingRefreshCaller(statuses, expires = false, options = {}) {
  const failures = [], outputs = [];
  let sleeps = 0, polls = 0, writes = 0, now = 0, currentChecks = 0, finalChecks = 0, nullReads = 0, directReads = 0;
  let originalJobReads = 0;
  let labelRemovedDuringFinal = false;
  const proofLive = {baseSha: identity.baseSha, mergeSha: identity.mergeSha};
  const core = {info: () => {}, warning: () => {},
    setFailed: value => failures.push(value), setOutput: (...value) => outputs.push(value)};
  core.summary = {addHeading() {return this;}, addRaw() {return this;},
    async write() {writes++;}};
  const original = {...source, id: 98, event: "pull_request", status: "completed", conclusion: options.originalConclusion || "failure"};
  const execute = new Function("repositoryName", "workflowPath", "isRuntimeSourceWorkflowPath", "github", "owner", "repo",
    "canonicalSmokeJobName", "withTransientGitHubRetry", "verifyKnownPlayFailure",
    "verifyCanonicalSmokeProducer", "isTransientGitHubFailure", "hasPendingCanonicalSmokeTerminalEvidence",
    "verifyFailedPullCanonicalRefresh", "isCurrentPullRequestObsolete", "TerminalGitHubRequestError",
    "core", "resolveCurrentIdentity", "identityKey", "setTimeout", "sleepMs",
    "Date", "started", "timeoutMs", "pullRequestCheckInterval", "findMatchingRuntimeImagesRun",
    "prNumber", "identityDiagnostic", "cancelledReplacementTimeoutMs", "context",
    "refreshDiscoveryTimeoutMs", "completedSnapshotTimeoutMs", "snapshotSleepMs", "positiveInteger", "isCurrentCanonicalAttempt",
    "verifySameTupleReplacementProof",
    `return (async () => { let pollIteration = 0; ${actualPollingLoop} })();`);
  await execute(repositoryName, workflowPath, isRuntimeSourceWorkflowPath, {rest: {actions: {listJobsForWorkflowRun: "jobs"}}, paginate: async () => {
    originalJobReads++;
    if (options.originalError) throw options.originalError;
    const job = structuredClone(candidate);
    if (options.ordinaryAfterDrift) job.steps.find(s => s.name.startsWith("Known canonical")).conclusion = "skipped";
    if (options.omitGeneralMarker) job.steps = job.steps.filter(s => !s.name.startsWith("Known canonical"));
    return [job];
  }}, "benhook1013", "FireMUD", canonicalSmokeJobName, (_label, call) => call(), async run => {
    if (options.directSnapshots && run.event === "repository_dispatch") {
      const status = options.directSnapshots[Math.min(directReads++, options.directSnapshots.length - 1)];
      return status === "complete" ? true : status === "invalid" ? false : "snapshot-pending";
    }
    if (options.proofDrift && run.event === "repository_dispatch") {
      return verify(data => {
        Object.assign(data.identity, proofLive);
        data.currentBase.object.sha = proofLive.baseSha;
        data.currentPullRequest.merge_commit_sha = proofLive.mergeSha;
        data.source.display_title = data.latest.display_title =
          `Build Runtime Images secure-pr-artifact pr-3390 base-${proofLive.baseSha} head-${headSha} merge-${proofLive.mergeSha} mode-required`;
      }, "repository_dispatch");
    }
    return Boolean(options.directProof || (options.recoverDrift && run.event === "repository_dispatch"));
  }, async (selected, _job, proofIdentity, required) => {
    assert.equal(selected.event, "repository_dispatch");
    assert.equal(required, true);
    return Boolean(options.ordinaryAfterDrift && proofIdentity.baseSha === options.finalIdentity.baseSha &&
      proofIdentity.mergeSha === options.finalIdentity.mergeSha);
  }, isTransientGitHubFailure, hasPendingCanonicalSmokeTerminalEvidence,
    async (selectedRun, selectedIdentity) => {
      if (options.directSnapshots && selectedRun.event === "repository_dispatch") return false;
      assert.equal(selectedRun.id, original.id);
      assert.equal(selectedIdentity.headSha, identity.headSha);
      assert.equal(selectedIdentity.baseSha, identity.baseSha);
      assert.equal(selectedIdentity.mergeSha, identity.mergeSha);
      const status = statuses[Math.min(polls++, statuses.length - 1)];
      if (options.transientNested && polls === 1) throw Object.assign(new Error("temporary nested proof lookup"), {status: 502});
      if (options.rejectedObject) return {status: "rejected", run: {id: 99, run_attempt: 2}};
      if (options.proofDrift) {
        const result = await recoveredFailure({mutateProof(data) {
          Object.assign(proofLive, options.finalIdentity);
          data.currentBase.object.sha = proofLive.baseSha;
          data.currentPullRequest.merge_commit_sha = proofLive.mergeSha;
        }}, selectedRun, selectedIdentity);
        assert.equal(result.accepted, false, "the old refresh must fail its live tuple proof");
        return false;
      }
      const recoveryOptions = options.headRepository ? {headRepository: options.headRepository}
        : status === "absent" ? {absent: true}
        : status === "older" ? {replacement: {id: 97}}
        : status === "superseded" ? {latest: {run_attempt: 3}, mutateProof: data => {data.latest.run_attempt = 3;}}
        : status === "missing-step" ? {candidate: {steps: candidate.steps.filter(step => step.name !== "Stop smoke stack")}}
        : status === "nonterminal-step" ? {candidate: {steps: candidate.steps.map(step => step.name === "Stop smoke stack" ? {...step, status: "in_progress", conclusion: null} : step)}}
        : status === "missing-job" ? {noProducer: true}
        : status === "pending-job" ? {candidate: {status: "in_progress", conclusion: null}}
        : ["cancelled", "timed_out"].includes(status) ? {replacement: {status: "completed", conclusion: status}}
        : status === "missing-attempt" ? {replacement: {run_attempt: undefined}}
        : status === "null-attempt" ? {replacement: {run_attempt: null}}
        : status === "missing-conclusion" ? {replacement: {conclusion: undefined}}
        : status === "null-conclusion" ? {replacement: {conclusion: null}}
        : {replacement: {status, conclusion: status === "completed" ? "success" : null,
          run_attempt: statuses[0] === "superseded" && polls > 1 ? 3 : 2}};
      if (options.ordinaryRecovery) recoveryOptions.candidate = {steps: candidate.steps.map(step =>
        step.name.startsWith("Known canonical") ? {...step, conclusion: "skipped"} : step)};
      return (await recoveredFailure(recoveryOptions, selectedRun, selectedIdentity, true)).accepted;
    }, async () => false, TerminalGitHubRequestError, core, async (_label, requireCurrent) => {
      if (options.finalNull && _label === "Stopping stale canonical transition PLAY exception" && nullReads++ === 0) return null;
      const eligible = !options.labelRemoved && !labelRemovedDuringFinal && !(options.withdrawDuringProof && polls > 0);
      if (requireCurrent) {
        currentChecks++;
        if (options.finalIdentity && polls > 0 && !options.recoverDrift) now += 30;
        return {...identity, canonicalPlayEligible: eligible,
          sourceEvent: "repository_dispatch", ...(options.proofDrift ? proofLive : polls > 0 || options.ordinaryAfterDrift ? options.finalIdentity : {})};
      }
      return {...identity, canonicalPlayEligible: eligible};
    }, selected => { const {canonicalPlayEligible, ...tuple} = selected; return JSON.stringify(tuple); }, resolve => {sleeps++; now += 30; resolve();}, 30,
    {now: () => now}, 0, statuses.length * 30, 1, async (event, _title, selected) => {
      if (options.finalNull) assert.notEqual(event, "repository_dispatch", "unknown final identity must retain failed PR custody");
      if (options.recoverDrift && (polls > 0 || options.ordinaryAfterDrift) && event === "repository_dispatch") {
        assert.equal(event, "repository_dispatch");
        assert.equal(selected.baseSha, options.finalIdentity.baseSha);
        assert.equal(selected.mergeSha, options.finalIdentity.mergeSha);
        return {...source, event: "repository_dispatch", status: "completed", conclusion: options.successfulSnapshots ? "success" : options.directSnapshots ? "failure" : "success"};
      }
      return original;
    }, "3390", "test identity", 60,
    {payload: {pull_request: {head: {repo: {full_name: options.headRepository || repositoryName}}}}},
    120, 60, 30, value => Number.isSafeInteger(value) && value > 0, async selected => {
      finalChecks++;
      if (!options.directProof && !options.recoverDrift) {
        assert.equal(selected.id, 99);
        assert.equal(selected.run_attempt, statuses[0] === "superseded" && polls > 1 ? 3 : 2);
      }
      if (options.transientFinal && finalChecks === 1) {
        return finalAttemptCheck(null, Object.assign(new Error("temporary"), {status: 502}));
      }
      if (options.withdrawDuringFinal && finalChecks === 2) return finalAttemptCheck({...selected, status: "completed"}, null, () => {
        labelRemovedDuringFinal = true;
      }, selected);
      return !options.rerunFinal || finalChecks > 1;
    }, async () => "ordinary");
  if (options.ordinaryAfterDrift || options.ordinaryRecovery) {
    assert.deepEqual(failures, []); assert.deepEqual(outputs, []); assert.equal(writes, 0);
  } else if (options.directInvalid) {
    assert.deepEqual(failures, [options.omitGeneralMarker
      ? "Runtime smoke proof is missing its unambiguous transition-exception disposition."
      : options.successfulSnapshots
      ? "Canonical PLAY transition exception could not be verified; runtime qualification remains blocked."
      : "Runtime images run 99 did not complete successfully: run=failure"]);
    assert.deepEqual(outputs, []); assert.equal(writes, 0);
  } else if (options.rejectedObject) {
    assert.deepEqual(failures, ["Runtime images run 98 did not complete successfully: run=failure"]);
    assert.deepEqual(outputs, []); assert.equal(writes, 0);
  } else if (options.snapshotExpires) {
    assert.deepEqual(failures, ["Terminal canonical refresh did not expose complete smoke-job proof within the snapshot convergence allowance."]);
    assert.deepEqual(outputs, []); assert.equal(writes, 0);
  } else if (options.headRepository) {
    assert.deepEqual(failures, ["Runtime images run 98 did not complete successfully: run=failure"]);
    assert.deepEqual(outputs, []);
    assert.equal(writes, 0);
  } else if (options.labelRemoved || options.withdrawDuringProof || options.withdrawDuringFinal) {
    if (options.labelRemoved && statuses[0] === "absent") {
      assert.equal(failures.length, 1);
      assert.match(failures[0], /^Timed out waiting for the exact runtime-images/);
    } else {
      assert.deepEqual(failures, ["Canonical PLAY transition exception label is absent or no longer eligible."]);
    }
    assert.deepEqual(outputs, []);
    assert.equal(writes, 0);
  } else if (options.absentExpires) {
    assert.deepEqual(failures, ["Failed runtime-images run 98 has no exact canonical refresh after 0.002 minutes"]);
    assert.deepEqual(outputs, []);
    assert.equal(writes, 0);
  } else if (expires) {
    assert.equal(failures.length, 1);
    assert.match(failures[0], /^Timed out waiting for the exact runtime-images\/full-smoke run/);
    assert.deepEqual(outputs, []);
    assert.equal(writes, 0);
  } else {
    assert.deepEqual(failures, []);
    assert.deepEqual(outputs, [["known_play_exception", "true"]]);
    assert.equal(writes, 1);
    assert.ok(options.directProof || currentChecks >= 1);
  }
  assert.equal(polls, options.directSnapshots ? 1 : options.ordinaryAfterDrift || options.directProof ? 0
    : options.withdrawDuringProof || options.rejectedObject ? 1 : options.absentExpires ? 5
    : options.snapshotExpires ? 3 : options.recoverDrift ? 1 : statuses.length);
  assert.equal(sleeps, options.directSnapshots ? (options.snapshotExpires ? 2 : options.directSnapshots.length - 1) : options.ordinaryAfterDrift || options.labelRemoved && statuses[0] !== "absent" || options.withdrawDuringProof || options.rejectedObject ? 0
    : options.labelRemoved && statuses[0] === "absent" ? 1 : options.absentExpires ? 4 : options.snapshotExpires ? 2 : options.finalIdentity ? (statuses[0] === "absent" ? 1 : 0)
    : expires ? statuses.length : statuses.length - 1);
  if (options.originalError) assert.equal(originalJobReads, polls,
    "each unavailable original job read must still reach the independent refresh lookup");
  return {failures, outputs, polls, originalJobReads, sleeps, now};
}
// Exercise the exact production loop through cancellation of an old tuple and
// a successful refresh of the new tuple. Only independently verified ordinary
// proof is accepted; a title match and green job are insufficient.
async function movedCancellation(ordinaryProof, listedOldReplacement = false, options = {}) {
  let now = 0, typedReads = 0, proofReads = 0, finalReads = 0;
  let movedLists = 0, exceptionReads = 0, playLabelReads = 0;
  const proofAttempts = [];
  const eventIdentity = {...identity, sourceEvent: "pull_request"};
  const moved = {...identity, baseSha: "d".repeat(40), mergeSha: "e".repeat(40), sourceEvent: "repository_dispatch"};
  const old = {...source, id: 98, event: "pull_request", status: "completed", conclusion: "cancelled",
    head_sha: identity.headSha, head_branch: "feature",
    display_title: `Build Runtime Images secure-pr-artifact pr-3390 base-${identity.baseSha} head-${identity.headSha} merge-${identity.mergeSha} mode-required`};
  const refresh = {...source, event: "repository_dispatch", status: "completed", conclusion: "success",
    head_sha: workflowSha, head_branch: "develop",
    display_title: `Build Runtime Images secure-pr-artifact pr-3390 base-${moved.baseSha} head-${moved.headSha} merge-${moved.mergeSha} mode-required`};
  const verifyMovedOrdinary = knownPlay => verify(data => {
    data.identity = {...moved};
    for (const native of [data.run, data.source, data.latest]) Object.assign(native, refresh);
    data.candidate.run_attempt = refresh.run_attempt;
    data.currentBase.object.sha = moved.baseSha;
    data.currentPullRequest.merge_commit_sha = moved.mergeSha;
    const marker = data.candidate.steps.find(step => step.name.startsWith("Known canonical"));
    marker.conclusion = "skipped";
    const incomplete = options.incompleteOrdinary === "persistent" || proofReads === 1;
    if (options.incompleteOrdinary === "contradictory") {
      data.candidate.steps.find(step => step.name === "Run credential-free full-stack smoke").conclusion = "failure";
    } else if (incomplete) {
      data.candidate.steps = data.candidate.steps.filter(step => step.name !== "Stop smoke stack");
    }
    if (incomplete) {
      data.jobs.push({id: 999, run_id: refresh.id, run_attempt: refresh.run_attempt, head_sha: workflowSha,
        name: "Dispatch Trusted PR Runtime Publication", conclusion: null});
    }
  }, "repository_dispatch", knownPlay, true, knownPlay);
  const failures = [], outputs = [];
  const core = {info() {}, warning() {}, setFailed: x => failures.push(x), setOutput: (...x) => outputs.push(x)};
  const execute = new Function("repositoryName", "workflowPath", "isRuntimeSourceWorkflowPath", "canonicalSmokeJobName", "withTransientGitHubRetry",
    "verifyKnownPlayFailure", "verifyCanonicalSmokeProducer", "isTransientGitHubFailure",
    "isCurrentPullRequestObsolete", "core", "resolveCurrentIdentity", "identityKey",
    "setTimeout", "sleepMs", "Date", "started", "timeoutMs", "pullRequestCheckInterval", "findMatchingRuntimeImagesRun",
    "prNumber", "identityDiagnostic", "cancelledReplacementTimeoutMs", "context",
    "refreshDiscoveryTimeoutMs", "completedSnapshotTimeoutMs", "snapshotSleepMs", "positiveInteger", "isCurrentCanonicalAttempt",
    "verifySameTupleReplacementProof",
    `return (async () => { let pollIteration = 0; ${actualPollingLoop} })();`);
  await execute(repositoryName, workflowPath, isRuntimeSourceWorkflowPath, canonicalSmokeJobName, (_label, call) => call(),
    async (run, candidate, selected, incomplete, ordinary) => {
      exceptionReads++;
      assert.equal(run, refresh); assert.equal(candidate, null);
      assert.ok(Number.isSafeInteger(run.run_attempt) && run.run_attempt > 0,
        "sparse moved inventory cannot enter the exact exception verifier");
      assert.deepEqual(selected, moved); assert.equal(incomplete, true); assert.equal(ordinary, true);
      if (options.incompleteOrdinary) return verifyMovedOrdinary(true);
      return Boolean(options.play);
    }, async (run, candidate, selected, required) => {
      proofReads++; assert.equal(run, refresh); assert.equal(candidate, null);
      assert.deepEqual(selected, moved); assert.equal(required, true);
      assert.ok(Number.isSafeInteger(run.run_attempt) && run.run_attempt > 0,
        "sparse moved inventory must be re-listed before exact ordinary proof");
      proofAttempts.push(run.run_attempt);
      if (options.incompleteOrdinary) return verifyMovedOrdinary(false);
      if (options.listAttempts) return verify(data => {
        data.identity = {...moved};
        Object.assign(data.run, refresh);
        Object.assign(data.source, refresh);
        Object.assign(data.latest, refresh);
        data.candidate.run_attempt = run.run_attempt;
        data.currentBase.object.sha = moved.baseSha;
        data.currentPullRequest.merge_commit_sha = moved.mergeSha;
      }, "repository_dispatch", false, true);
      return ordinaryProof;
    }, isTransientGitHubFailure, async () => false, core, async (label, live) => {
      if (label === "Fencing moved cancelled-run PLAY exception") {
        playLabelReads++;
        if (options.latePlayLabel) now = 100;
        return {...moved, canonicalPlayEligible: true};
      }
      if (label === "Fencing moved cancelled-run recovery acceptance" && options.play) {
        return {...moved, canonicalPlayEligible: true};
      }
      return live ? moved : eventIdentity;
    },
    selected => JSON.stringify([selected.baseSha, selected.headSha, selected.mergeSha, selected.sourceEvent]),
    resolve => {now += 10; resolve();}, 10,
    {now: () => now}, 0, 100, 1, async (event, _title, selected) => {
      if (event === "pull_request") return old;
      typedReads++;
      if (selected.mergeSha !== moved.mergeSha) return listedOldReplacement ? {...refresh, id: refresh.id - 1} : null;
      if (options.listAttempts) {
        const attempt = options.listAttempts[Math.min(movedLists++, options.listAttempts.length - 1)];
        if (attempt === undefined) delete refresh.run_attempt;
        else refresh.run_attempt = attempt;
      }
      return refresh;
    }, "3390", "test identity", 20,
    {payload: {pull_request: {head: {ref: "feature", repo: {full_name: repositoryName}}}}},
    60, 30, 10, value => Number.isSafeInteger(value) && value > 0, async run => {
      finalReads++; assert.equal(run, refresh);
      if (finalReads === 2 && options.play) {
        assert.equal(playLabelReads, 1, "the moved PLAY attempt is revalidated after the final label read");
        if (options.rerunDuringPlayLabel) {
          now = 100;
          return false;
        }
      }
      return options.listAttempts ? finalAttemptCheck(refresh, null, () => {}, run) : true;
    }, async () => "ordinary");
  if (options.play) {
    assert.equal(playLabelReads, 1);
    if (options.latePlayLabel || options.rerunDuringPlayLabel) {
      assert.deepEqual(outputs, []);
      assert.match(failures[0], /^Timed out waiting for the exact runtime-images/);
    } else {
      assert.deepEqual(outputs, [["known_play_exception", "true"]]);
      assert.deepEqual(failures, []);
      assert.equal(finalReads, 3);
    }
  } else {
    if (!options.listAttempts && !options.incompleteOrdinary) {
      assert.equal(typedReads, 2); assert.equal(proofReads, 1); assert.equal(finalReads, ordinaryProof ? 3 : 0);
      assert.deepEqual(failures, ordinaryProof ? [] : ["Moved cancelled-run recovery did not supply authenticated smoke proof."]);
    }
    assert.deepEqual(outputs, [], "ordinary proof never publishes an exception output");
  }
  return {failures, outputs, now, typedReads, movedLists, proofReads, exceptionReads, finalReads, proofAttempts};
}
async function sameTupleCancellation(replacementStatus, proofSequence = [], sparseAttempt = false, options = {}) {
  let now = 0, proofReads = 0, runtimeJobReads = 0, sleeps = 0, listedReplacements = 0;
  let finalIdentityReads = 0, finalAttemptReads = 0, finalPlayLabelReads = 0;
  const sameIdentity = {...identity, sourceEvent: "pull_request",
    ...(options.siblingConclusions ? {canonicalPlayEligible: true} : {})};
  const old = {...source, id: 98, event: "pull_request", status: "completed", conclusion: "cancelled",
    head_sha: identity.headSha, head_branch: "feature",
    repository: {full_name: options.recoverableOriginal ? repositoryName : "other/repo"},
    display_title: `Build Runtime Images secure-pr-artifact pr-3390 base-${identity.baseSha} head-${identity.headSha} merge-${identity.mergeSha} mode-required`};
  const replacement = {...source, id: 99, event: "repository_dispatch", status: replacementStatus,
    conclusion: replacementStatus === "completed" ? "success" : null, head_sha: workflowSha, head_branch: "develop",
    ...(sparseAttempt ? {run_attempt: undefined} : {})};
  const smokeJob = {...candidate, id: 123, run_id: replacement.id, run_attempt: replacement.run_attempt,
    head_sha: replacement.head_sha, name: canonicalSmokeJobName, conclusion: "success",
    status: "completed", check_run_url: `https://api.github.com/repos/${repositoryName}/check-runs/123`,
    steps: [
      step("Known canonical transition PLAY failure with successful authenticated cleanup", "skipped"),
      step("Run credential-free full-stack smoke", "success"),
      step("Stop smoke stack", "success"),
      step("Require successful runtime smoke and authenticated cleanup", "success"),
    ]};
  const failures = [], outputs = [];
  const core = {info() {}, warning() {}, setFailed: value => failures.push(value), setOutput: (...value) => outputs.push(value)};
  const execute = new Function("repositoryName", "workflowPath", "isRuntimeSourceWorkflowPath", "github", "owner", "repo",
    "canonicalSmokeJobName", "withTransientGitHubRetry", "verifyKnownPlayFailure", "verifyCanonicalSmokeProducer",
    "isTransientGitHubFailure", "hasPendingCanonicalSmokeTerminalEvidence", "verifyFailedPullCanonicalRefresh",
    "isCurrentPullRequestObsolete", "TerminalGitHubRequestError", "core", "resolveCurrentIdentity", "identityKey",
    "setTimeout", "sleepMs", "Date", "started", "timeoutMs", "pullRequestCheckInterval", "findMatchingRuntimeImagesRun",
    "prNumber", "identityDiagnostic", "cancelledReplacementTimeoutMs", "context", "refreshDiscoveryTimeoutMs",
    "completedSnapshotTimeoutMs", "snapshotSleepMs", "positiveInteger", "isCurrentCanonicalAttempt",
    "verifySameTupleReplacementProof",
    `return (async () => { let pollIteration = 0; ${actualPollingLoop} })();`);
  await execute(repositoryName, workflowPath, isRuntimeSourceWorkflowPath, {rest: {actions: {listJobsForWorkflowRun: "jobs"}},
    paginate: async (route, input) => {
      assert.equal(route, "GET /repos/{owner}/{repo}/actions/runs/{run_id}/attempts/{attempt_number}/jobs");
      assert.equal(input.run_id, replacement.id); assert.equal(input.attempt_number, replacement.run_attempt);
      runtimeJobReads++;
      return [smokeJob];
    }}, "benhook1013", "FireMUD", canonicalSmokeJobName, (_label, call) => call(), async () => false,
    async () => true, isTransientGitHubFailure, hasPendingCanonicalSmokeTerminalEvidence, async () => false,
    async () => false, TerminalGitHubRequestError, core, async label => {
      if (label === "Fencing proven cancelled-run replacement") {
        finalIdentityReads++;
        now += options.finalIdentityReadMs ?? 0;
      } else if (label === "Fencing cancelled-run PLAY exception") {
        finalPlayLabelReads++;
        now += options.finalPlayLabelMs ?? 0;
      }
      return sameIdentity;
    },
    selected => JSON.stringify(selected), resolve => {sleeps++; now += 10; resolve();}, 10,
    {now: () => now}, 0, options.overallMs ?? 1000, 1, async event => {
      if (event === "pull_request") {
        if (options.originalAttemptAt !== undefined) old.run_attempt = now < options.originalAttemptAt ? 1 : 2;
        return old;
      }
      if (now < (options.transientReplacementUntil ?? 0)) {
        throw Object.assign(new Error("temporary replacement discovery failure"), {status: 503});
      }
      const listed = structuredClone(replacement);
      if (options.olderReplacementUntil !== undefined) {
        listed.id = now < options.olderReplacementUntil ? 97 : 99;
      }
      if (now < (options.visibleAt ?? 0)) return null;
      if (options.hiddenAfter !== undefined && now >= options.hiddenAfter) return null;
      if (options.completeAt !== undefined) {
        listed.status = now < options.completeAt ? "in_progress" : "completed";
        listed.conclusion = listed.status === "completed" ? "success" : null;
      }
      if (options.listedAttempts) {
        listed.run_attempt = options.listedAttempts[Math.min(listedReplacements++, options.listedAttempts.length - 1)];
      }
      if (options.listedConclusions) {
        listed.conclusion = options.listedConclusions[Math.min(listedReplacements++, options.listedConclusions.length - 1)];
      }
      if (options.cancelledUntil !== undefined) {
        listed.conclusion = now < options.cancelledUntil ? options.unusableConclusion ?? "cancelled" : "success";
        listed.id = now < options.cancelledUntil ? 99 : 100;
        if (options.invalidCancelledSource) listed.head_repository = {full_name: "other/repo"};
      }
      return listed;
    },
    "3390", "test identity", 50,
    {payload: {repository: {default_branch: "develop"}, pull_request: {head: {ref: "feature", repo: {full_name: repositoryName}}}}},
    200, 100, 10, value => Number.isSafeInteger(value) && value > 0, async () => {
      finalAttemptReads++;
      now += options.finalAttemptReadMs ?? 0;
      return !(options.rerunDuringPlayLabel && finalPlayLabelReads > 0);
    },
    async (run, selected) => {
      proofReads++;
      assert.equal(run.event, replacement.event);
      assert.ok(Number.isSafeInteger(run.run_attempt) && run.run_attempt > 0);
      assert.ok(["success", "failure"].includes(run.conclusion));
      assert.deepEqual(selected, sameIdentity);
      if (options.finalIdentityReadMs || options.finalAttemptReadMs) {
        assert.equal(now, 0, "proof is complete before only the final reads advance the fake clock");
      }
      if (options.siblingConclusions) {
        const conclusion = options.siblingConclusions[Math.min(proofReads - 1, options.siblingConclusions.length - 1)];
        return verify(data => {
          data.jobs.push({id: 999, run_id: run.id, run_attempt: run.run_attempt, head_sha: workflowSha,
            name: "Dispatch Trusted PR Runtime Publication", status: "completed", conclusion});
        }, "repository_dispatch", true, true);
      }
      return proofSequence[Math.min(proofReads - 1, proofSequence.length - 1)] ?? false;
    });
  return {failures, outputs, now, proofReads, runtimeJobReads, sleeps, finalIdentityReads, finalAttemptReads, finalPlayLabelReads};
}
// Exercise the real resolver, not merely a stub that honors requireCurrent.
async function refreshFinalIdentity(eventUnavailable = false) {
  const start = script.indexOf("async function resolveCurrentIdentity(");
  const end = script.indexOf("async function isCurrentPullRequestObsolete", start);
  const resolver = script.slice(start, end);
  const movedBase = "d".repeat(40), movedMerge = "e".repeat(40);
  const execute = new Function("withTransientGitHubRetry", "github", "owner", "repo", "prNumber",
    "isObsoletePullRequest", "logObsoletePullRequest", "TerminalGitHubRequestError", "core",
    "eventBaseSha", "eventMergeSha", "headSha", "baseRef", "immutableCommit", "repositoryName",
    `let identityDiagnostic = ""; ${resolver}; return resolveCurrentIdentity;`);
  const livePull = {merge_commit_sha: movedMerge, head: {repo: {full_name: repositoryName}},
    base: {repo: {full_name: repositoryName}}, labels: [{name: "canonical-play-transition"}]};
  const resolve = execute((_label, call) => call(), {rest: {
    pulls: {get: async () => ({data: livePull})},
    git: {getRef: async ({ref}) => ({data: {ref: `refs/${ref}`, object: {sha: movedBase}}})},
  }}, "benhook1013", "FireMUD", "3390", () => false, () => {}, TerminalGitHubRequestError,
    {info: () => {}, warning: () => {}}, identity.baseSha, identity.mergeSha, identity.headSha,
    identity.baseRef, async sha => {
      if (eventUnavailable && sha === identity.mergeSha) throw new Error("old event commit unavailable");
      return {sha, parents: [{sha: sha === movedMerge ? movedBase : identity.baseSha}, {sha: identity.headSha}]};
    }, repositoryName);
  if (!eventUnavailable) assert.equal((await resolve("original")).mergeSha, identity.mergeSha);
  const fresh = await resolve("refresh", true);
  assert.equal(fresh.baseSha, movedBase);
  assert.equal(fresh.mergeSha, movedMerge);
  assert.equal(fresh.canonicalPlayEligible, true);
  livePull.labels = [];
  assert.equal((await resolve("withdrawn refresh", true)).canonicalPlayEligible, false);
  if (!eventUnavailable) assert.equal((await resolve("withdrawn direct event")).canonicalPlayEligible, false);
}
const markerExpression = fs.readFileSync(process.argv[2] + ".marker", "utf8").trim().slice(3, -2);
const markerValues = {
  "github.event_name": "pull_request", "github.repository": repositoryName,
  "github.event.action": "pr-runtime-base-refresh",
  "github.event.pull_request.labels.*.name": ["canonical-play-transition"],
  "needs.image-meta.outputs.canonical_play_transition": "false",
  "needs.image-meta.outputs.runtime_smoke_required": "true",
  "steps.runtime-smoke.outcome": "failure", "steps.runtime-smoke.outputs.known_play_failure": "direct-backend-play-entitlement-unavailable-after-login",
  "steps.runtime-cleanup.outcome": "success",
};
function markerAccepted(overrides = {}) {
  let expression = markerExpression.replace("always()", "true")
    .replace("contains(", "includes(");
  for (const [key, value] of Object.entries({...markerValues, ...overrides})) {
    expression = expression.replaceAll(key, JSON.stringify(value));
  }
  return new Function("includes", `return (${expression});`)((values, value) => values.includes(value));
}
(async () => {
  for (const event of ["pull_request", "repository_dispatch"]) {
    for (const stage of ["jobs", "proof", "malformed-jobs"]) {
      await failedLegacyProof(stage, Object.assign(new Error("unavailable"), {status: 404}), event);
    }
  }
  await failedLegacyProof("proof", null);
  for (const event of ["pull_request", "repository_dispatch"]) {
    await failedProof(Object.assign(new Error("unavailable"), {status: 404}), event);
    await failedProof(null, event);
  }
  for (const missing of [null, undefined]) {
    for (const conclusion of ["success", "skipped"]) {
      const marker = await pendingMarkerSnapshot([missing, conclusion]);
      assert.deepEqual(marker.failures, []);
      assert.equal(marker.now, 10, "a completed marker needs a valid conclusion before supplying proof");
      assert.equal(marker.snapshots, 2);
      assert.equal(marker.proofReads, conclusion === "success" ? 2 : 1);
      assert.deepEqual(marker.outputs, conclusion === "success" ? [["known_play_exception", "true"]] : []);
      assert.equal(marker.writes, conclusion === "success" ? 1 : 0);
      assert.equal(marker.finalReads, conclusion === "success" ? 3 : 0);
    }
  }
  const missingMarker = await pendingMarkerSnapshot([null, undefined, null, undefined, "success"]);
  assert.deepEqual(missingMarker.failures, ["Runtime smoke proof is missing its unambiguous transition-exception disposition."]);
  assert.deepEqual(missingMarker.outputs, []);
  assert.equal(missingMarker.now, 30, "alternating missing marker conclusions retain one current-attempt snapshot allowance");
  assert.equal(missingMarker.snapshots, 4);
  assert.equal(missingMarker.finalReads, 0);
  assert.equal(missingMarker.writes, 0);
  for (const conclusion of ["failure", "cancelled", "timed_out", "unknown", ""]) {
    const invalidMarker = await pendingMarkerSnapshot([conclusion, "success"]);
    assert.deepEqual(invalidMarker.failures, ["Runtime smoke proof is missing its unambiguous transition-exception disposition."]);
    assert.deepEqual(invalidMarker.outputs, []);
    assert.equal(invalidMarker.now, 0);
    assert.equal(invalidMarker.proofReads, 0);
    assert.equal(invalidMarker.writes, 0);
  }
  for (const conclusion of [null, "success", "skipped"]) {
    const duplicateMarker = await pendingMarkerSnapshot([conclusion], true);
    assert.equal(duplicateMarker.failures.length, 1);
    assert.deepEqual(duplicateMarker.outputs, []);
    assert.equal(duplicateMarker.now, 0, "duplicate markers are terminal even with a missing conclusion");
    assert.equal(duplicateMarker.proofReads, 0);
  }
  for (const stage of ["jobs", "proof"]) {
    const terminal = new TerminalGitHubRequestError("permission denied");
    await assert.rejects(failedLegacyProof(stage, terminal), error => error === terminal);
    await assert.rejects(failedProof(terminal), error => error === terminal);
  }
  const currentAttempt = {id: 99, run_attempt: 2, status: "completed", conclusion: "success"};
  assert.equal(await finalAttemptCheck(currentAttempt), true);
  for (const status of [403, 429]) {
    const rateHeaders = {"retry-after": "60", "x-ratelimit-remaining": "49"};
    assert.deepEqual(await retryWithProviderDelay(status, rateHeaders, 61000),
      {calls: 2, sleeps: [60000], rejected: false});
    assert.deepEqual(await retryWithProviderDelay(status, rateHeaders, 60000),
      {calls: 1, sleeps: [], rejected: true});
    assert.deepEqual(await retryWithProviderDelay(status, {"retry-after": "91"}, Infinity),
      {calls: 1, sleeps: [], rejected: true});
  }
  assert.deepEqual(await retryWithProviderDelay(403, {"retry-after": "0"}, 61000),
    {calls: 1, sleeps: [], rejected: true});
  assert.equal(await finalAttemptCheck(null, Object.assign(new Error("temporary"), {status: 502})), false);
  assert.equal(await finalAttemptCheck(null, Object.assign(new Error("network"), {code: "ECONNRESET"})), false);
  const denied = new TerminalGitHubRequestError("denied");
  await assert.rejects(finalAttemptCheck(null, denied), error => error === denied);
  const missing = Object.assign(new Error("missing"), {status: 404});
  await assert.rejects(finalAttemptCheck(null, missing), error => error === missing);
  await pendingRefreshCaller(["completed", "completed"], false, {transientFinal: true});
  await pendingRefreshCaller(["completed", "completed"], false, {transientNested: true});
  await movedCancellation(true);
  await movedCancellation(false);
  await movedCancellation(true, true);
  await movedCancellation(false, true);
  const movedOrdinaryLag = await movedCancellation(true, false, {incompleteOrdinary: "converge"});
  assert.deepEqual(movedOrdinaryLag.failures, []);
  assert.equal(movedOrdinaryLag.now, 10, "missing cleanup and sibling status keep moved ordinary proof pending");
  assert.equal(movedOrdinaryLag.proofReads, 2);
  assert.equal(movedOrdinaryLag.exceptionReads, 1, "a negative diagnostic verifier cannot discard ordinary snapshot-pending");
  const movedOrdinaryMissing = await movedCancellation(true, false, {incompleteOrdinary: "persistent"});
  assert.deepEqual(movedOrdinaryMissing.failures, ["Moved cancelled-run recovery timed out waiting for authenticated smoke proof."]);
  assert.equal(movedOrdinaryMissing.now, 30, "persistent incomplete moved proof retains its snapshot bound");
  const movedOrdinaryInvalid = await movedCancellation(true, false, {incompleteOrdinary: "contradictory"});
  assert.deepEqual(movedOrdinaryInvalid.failures, ["Moved cancelled-run recovery did not supply authenticated smoke proof."]);
  assert.equal(movedOrdinaryInvalid.now, 0, "an explicit failed ordinary smoke step is not snapshot lag");
  for (const attempt of [null, undefined]) {
    const converged = await movedCancellation(true, false, {listAttempts: [attempt, 2]});
    assert.deepEqual(converged.failures, []);
    assert.equal(converged.now, 10, "a sparse moved terminal row waits before exact proof");
    assert.equal(converged.movedLists, 2);
    assert.deepEqual(converged.proofAttempts, [2], "only the newly complete exact native attempt is verified");
    assert.equal(converged.exceptionReads, 0);
    assert.equal(converged.finalReads, 3);
  }
  await movedCancellation(false, false, {play: true});
  await movedCancellation(false, false, {play: true, latePlayLabel: true});
  await movedCancellation(false, false, {play: true, rerunDuringPlayLabel: true});
  const sparseMoved = await movedCancellation(true, false, {listAttempts: [null, undefined, null, undefined, 2]});
  assert.deepEqual(sparseMoved.failures,
    ["Moved cancelled-run recovery lacks an exact attempt within the snapshot convergence allowance."]);
  assert.equal(sparseMoved.now, 30, "alternating absent/null attempts cannot reset the sparse snapshot budget");
  assert.equal(sparseMoved.movedLists, 4);
  assert.equal(sparseMoved.proofReads, 0);
  assert.equal(sparseMoved.exceptionReads, 0);
  assert.equal(sparseMoved.finalReads, 0);
  for (const attempt of [0, -1, 1.5, "2", false, "", {}]) {
    const invalidMoved = await movedCancellation(true, false, {listAttempts: [attempt, 2]});
    assert.deepEqual(invalidMoved.failures, ["Typed runtime smoke producer lacks an exact attempt."]);
    assert.equal(invalidMoved.now, 0, "invalid supplied attempts are terminal, not sparse metadata");
    assert.equal(invalidMoved.proofReads, 0);
    assert.equal(invalidMoved.exceptionReads, 0);
    assert.equal(invalidMoved.finalReads, 0);
  }
  assert.deepEqual(await sameTupleProof("success", false, true), {result: true, verifiers: ["exception"]});
  assert.deepEqual(await sameTupleProof("success", false, true, true), {result: true, verifiers: ["exception"]},
    "the attempt-scoped PLAY verifier receives the job even when its redundant attempt field is absent");
  assert.deepEqual(await sameTupleProof("success", true, false), {result: false, verifiers: ["exception"]});
  assert.deepEqual(await sameTupleProof("skipped", true, false), {result: "ordinary", verifiers: ["ordinary"]});
  assert.deepEqual(await sameTupleProof("skipped", false, true), {result: false, verifiers: ["ordinary"]});
  const unprovenInProgressReplacement = await sameTupleCancellation("in_progress");
  assert.equal(unprovenInProgressReplacement.failures.length, 1);
  assert.match(unprovenInProgressReplacement.failures[0], /^Timed out waiting for the exact/);
  assert.equal(unprovenInProgressReplacement.now, 1000,
    "an identified in-progress replacement uses only the existing overall Smoke allowance");
  assert.equal(unprovenInProgressReplacement.proofReads, 0);
  assert.equal(unprovenInProgressReplacement.runtimeJobReads, 0,
    "an unproven replacement does not take over the cancelled original");
  const sparseReplacement = await sameTupleCancellation("completed", ["snapshot-pending"]);
  assert.equal(sparseReplacement.failures.length, 1);
  assert.match(sparseReplacement.failures[0], /within the snapshot convergence allowance/);
  assert.equal(sparseReplacement.now, 100,
    "sparse exact replacement proof retains its own terminal metadata bound, not the discovery-only deadline");
  assert.equal(sparseReplacement.runtimeJobReads, 0);
  const sparseReplacementAttempt = await sameTupleCancellation("completed", [], true);
  assert.equal(sparseReplacementAttempt.failures.length, 1);
  assert.equal(sparseReplacementAttempt.now, 50,
    "missing replacement attempt identity remains pending only until the original cancellation deadline");
  assert.equal(sparseReplacementAttempt.proofReads, 0);
  assert.equal(sparseReplacementAttempt.runtimeJobReads, 0);
  const nullReplacementConclusion = await sameTupleCancellation("completed", ["ordinary"], false,
    {listedConclusions: [null, "success"]});
  assert.deepEqual(nullReplacementConclusion.failures, []);
  assert.equal(nullReplacementConclusion.now, 10);
  assert.equal(nullReplacementConclusion.proofReads, 1, "a null typed conclusion cannot enter exact terminal proof");
  const persistentReplacementConclusion = await sameTupleCancellation("completed", ["ordinary"], false,
    {listedConclusions: [null]});
  assert.equal(persistentReplacementConclusion.now, 100);
  assert.match(persistentReplacementConclusion.failures[0], /within the snapshot convergence allowance/);
  assert.equal(persistentReplacementConclusion.proofReads, 0);
  const sequencedReplacement = await sameTupleCancellation("completed", ["snapshot-pending", "ordinary"]);
  assert.deepEqual(sequencedReplacement.failures, []);
  assert.equal(sequencedReplacement.proofReads, 2,
    "a same-tuple replacement becomes authoritative only after a fresh complete exact proof");
  assert.equal(sequencedReplacement.runtimeJobReads, 0,
    "a freshly proved replacement needs only the final currentness fences, without rereading its job inventory");
  assert.equal(sequencedReplacement.now, 10);
  for (const exception of [false, true]) {
    const finalReadOverrun = await sameTupleCancellation("completed", exception ? [] : ["ordinary"], false,
      {overallMs: 25, finalIdentityReadMs: 10, finalAttemptReadMs: 10,
        ...(exception ? {siblingConclusions: ["skipped"]} : {})});
    assert.equal(finalReadOverrun.failures.length, 1);
    assert.match(finalReadOverrun.failures[0], /has no freshly proven exact replacement/);
    assert.deepEqual(finalReadOverrun.outputs, [], "neither ordinary nor exception proof can clear after the absolute cancellation deadline");
    assert.equal(finalReadOverrun.now, 30);
    assert.equal(finalReadOverrun.proofReads, 1);
    assert.equal(finalReadOverrun.sleeps, 0);
    assert.equal(finalReadOverrun.finalIdentityReads, 2);
    assert.equal(finalReadOverrun.finalAttemptReads, 1);
  }
  const finalComparisonOverrun = await sameTupleCancellation("completed", ["ordinary"], false,
    {overallMs: 41, finalIdentityReadMs: 10, finalAttemptReadMs: 10});
  assert.equal(finalComparisonOverrun.finalAttemptReads, 2);
  assert.equal(finalComparisonOverrun.finalIdentityReads, 3);
  assert.equal(finalComparisonOverrun.now, 50);
  assert.match(finalComparisonOverrun.failures[0], /has no freshly proven exact replacement/,
    "the final comparison also counts against the existing cancellation allowance");
  const finalReadsWithinBudget = await sameTupleCancellation("completed", ["ordinary"], false,
    {overallMs: 61, finalIdentityReadMs: 10, finalAttemptReadMs: 10});
  assert.deepEqual(finalReadsWithinBudget.failures, [], "the final deadline fence still accepts within the same allowance");
  assert.equal(finalReadsWithinBudget.finalAttemptReads, 3);
  assert.equal(finalReadsWithinBudget.now, 60);
  const playAfterLabel = await sameTupleCancellation("completed", [true], false,
    {overallMs: 10, siblingConclusions: ["skipped"], rerunDuringPlayLabel: true});
  assert.equal(playAfterLabel.finalPlayLabelReads, 1);
  assert.deepEqual(playAfterLabel.outputs, [], "a rerun during PLAY label qualification blocks the selected replacement");
  assert.equal(playAfterLabel.sleeps, 1);
  const latePlayLabel = await sameTupleCancellation("completed", [true], false,
    {overallMs: 10, siblingConclusions: ["skipped"], finalPlayLabelMs: 10});
  assert.deepEqual(latePlayLabel.outputs, []);
  assert.match(latePlayLabel.failures[0], /has no freshly proven exact replacement/);
  const delayedSibling = await sameTupleCancellation("completed", [], false, {siblingConclusions: [null, "skipped"]});
  assert.deepEqual(delayedSibling.failures, []);
  assert.deepEqual(delayedSibling.outputs, [["known_play_exception", "true"]]);
  assert.equal(delayedSibling.proofReads, 2, "a completed sibling with no conclusion cannot supply proof before fresh valid evidence");
  assert.equal(delayedSibling.now, 10, "delayed sibling conclusion converges only after a bounded pause");
  const missingSiblingConclusion = await sameTupleCancellation("completed", [], false, {siblingConclusions: [null]});
  assert.match(missingSiblingConclusion.failures[0], /within the snapshot convergence allowance/);
  assert.deepEqual(missingSiblingConclusion.outputs, []);
  assert.equal(missingSiblingConclusion.now, 100, "a persistently missing sibling conclusion cannot extend the existing snapshot budget");
  const failedSibling = await sameTupleCancellation("completed", [], false, {siblingConclusions: ["failure", "skipped"]});
  assert.match(failedSibling.failures[0], /contradictory identity or invalid terminal smoke proof/);
  assert.deepEqual(failedSibling.outputs, []);
  assert.equal(failedSibling.proofReads, 1, "an explicit terminal sibling failure is rejected without waiting for generic green history");
  assert.equal(failedSibling.now, 0);
  const invalidReplacement = await sameTupleCancellation("completed", [false]);
  assert.equal(invalidReplacement.failures.length, 1);
  assert.match(invalidReplacement.failures[0], /contradictory identity or invalid terminal smoke proof/);
  assert.equal(invalidReplacement.runtimeJobReads, 0,
    "invalid terminal replacement proof remains fail-closed rather than falling back to unverified jobs");
  const noReplacement = await sameTupleCancellation("completed", ["ordinary"], false, {visibleAt: Infinity});
  assert.equal(noReplacement.now, 50);
  assert.match(noReplacement.failures[0], /has no exact repository_dispatch replacement/);
  assert.equal(noReplacement.proofReads, 0, "a no-show still exhausts the discovery-only allowance");
  const transientDiscovery = await sameTupleCancellation("completed", ["ordinary"], false,
    {transientReplacementUntil: 20});
  assert.deepEqual(transientDiscovery.failures, []);
  assert.equal(transientDiscovery.now, 20);
  assert.equal(transientDiscovery.proofReads, 1);
  const persistentDiscovery = await sameTupleCancellation("completed", ["ordinary"], false,
    {transientReplacementUntil: Infinity});
  assert.match(persistentDiscovery.failures[0], /has no exact repository_dispatch replacement/);
  assert.equal(persistentDiscovery.now, 50, "transient inventory failures cannot extend the original deadline");
  const olderReplacement = await sameTupleCancellation("completed", ["ordinary"], false,
    {olderReplacementUntil: 20});
  assert.deepEqual(olderReplacement.failures, []);
  assert.equal(olderReplacement.now, 20);
  assert.equal(olderReplacement.proofReads, 1, "proof lookup waits for a producer newer than the cancellation");
  const newlyCancelledAttempt = await sameTupleCancellation("completed", ["ordinary"], false,
    {originalAttemptAt: 40, visibleAt: 80});
  assert.deepEqual(newlyCancelledAttempt.failures, []);
  assert.equal(newlyCancelledAttempt.now, 80, "a new cancelled attempt of the same run gets its own discovery window");
  assert.equal(newlyCancelledAttempt.proofReads, 1);
  const repeatedNewAttempt = await sameTupleCancellation("completed", ["ordinary"], false,
    {originalAttemptAt: 40, visibleAt: Infinity});
  assert.equal(repeatedNewAttempt.now, 90, "repeated observations of attempt 2 cannot renew its deadline");
  assert.match(repeatedNewAttempt.failures[0], /has no exact repository_dispatch replacement/);
  const discardedSpeculation = await sameTupleCancellation("completed", ["snapshot-pending"], false,
    {originalAttemptAt: 40, hiddenAfter: 40});
  assert.equal(discardedSpeculation.now, 90, "a new original attempt discards the prior attempt's speculative terminal window");
  assert.match(discardedSpeculation.failures[0], /has no exact repository_dispatch replacement/);
  const cancelledReplacement = await sameTupleCancellation("completed", ["ordinary"], false,
    {cancelledUntil: 150, recoverableOriginal: true});
  assert.deepEqual(cancelledReplacement.failures, []);
  assert.equal(cancelledReplacement.now, 150, "a cancelled typed replacement waits for a newer producer beyond snapshot convergence");
  assert.equal(cancelledReplacement.proofReads, 1, "the cancelled typed attempt is never proof");
  const cancelledNoShow = await sameTupleCancellation("completed", ["ordinary"], false,
    {cancelledUntil: Infinity, recoverableOriginal: true});
  assert.equal(cancelledNoShow.now, 200, "typed cancellation cannot extend the original recovery deadline");
  assert.match(cancelledNoShow.failures[0], /no newer exact producer within the recovery allowance/);
  assert.equal(cancelledNoShow.proofReads, 0);
  const invalidCancelledReplacement = await sameTupleCancellation("completed", ["ordinary"], false,
    {cancelledUntil: 150, recoverableOriginal: true, invalidCancelledSource: true});
  assert.deepEqual(invalidCancelledReplacement.failures, ["Cancelled or timed-out typed runtime producer has an invalid source identity."]);
  assert.equal(invalidCancelledReplacement.now, 0);
  const timedOutReplacement = await sameTupleCancellation("completed", ["ordinary"], false,
    {cancelledUntil: 150, recoverableOriginal: true, unusableConclusion: "timed_out"});
  assert.deepEqual(timedOutReplacement.failures, []);
  assert.equal(timedOutReplacement.now, 150, "a timed-out refresh can be replaced beyond the terminal snapshot window");
  assert.equal(timedOutReplacement.proofReads, 1, "a timed-out attempt is not proof");
  const timedOutNoShow = await sameTupleCancellation("completed", ["ordinary"], false,
    {cancelledUntil: Infinity, recoverableOriginal: true, unusableConclusion: "timed_out"});
  assert.equal(timedOutNoShow.now, 200);
  assert.match(timedOutNoShow.failures[0], /no newer exact producer within the recovery allowance/);
  assert.equal(timedOutNoShow.proofReads, 0);
  const recoverableNoShow = await sameTupleCancellation("completed", ["ordinary"], false,
    {visibleAt: Infinity, recoverableOriginal: true});
  assert.equal(recoverableNoShow.now, 200, "eligible originals retain the longer existing discovery allowance");
  assert.match(recoverableNoShow.failures[0], /has no exact repository_dispatch replacement/);
  const disappearedTerminal = await sameTupleCancellation("completed", ["snapshot-pending"], false, {hiddenAfter: 10});
  assert.equal(disappearedTerminal.now, 100);
  assert.match(disappearedTerminal.failures[0], /within the snapshot convergence allowance/);
  assert.equal(disappearedTerminal.proofReads, 1,
    "a temporarily absent list row cannot reset an observed terminal metadata window");
  const lostAttemptIdentity = await sameTupleCancellation("completed", ["snapshot-pending"], false,
    {listedAttempts: [2, null]});
  assert.equal(lostAttemptIdentity.now, 100);
  assert.match(lostAttemptIdentity.failures[0], /within the snapshot convergence allowance/);
  assert.equal(lostAttemptIdentity.proofReads, 1,
    "a sparse row after positive identification neither reads proof early nor resets the terminal window");
  const tooLateReplacement = await sameTupleCancellation("completed", ["ordinary"], false, {visibleAt: 60});
  assert.equal(tooLateReplacement.now, 50);
  assert.match(tooLateReplacement.failures[0], /has no exact repository_dispatch replacement/);
  for (const options of [
    {visibleAt: 40, completeAt: 180}, {visibleAt: 50, completeAt: 180},
    {visibleAt: 190, completeAt: 400, recoverableOriginal: true},
  ]) {
    const lateCompletion = await sameTupleCancellation("in_progress", ["snapshot-pending", "ordinary"], false,
      options);
    assert.deepEqual(lateCompletion.failures, [], "a visible exact replacement can finish after discovery expires");
    assert.deepEqual(lateCompletion.outputs, []);
    assert.equal(lateCompletion.now, options.completeAt + 10, "terminal proof may converge within its separate bounded allowance");
    assert.equal(lateCompletion.proofReads, 2);
    assert.equal(lateCompletion.runtimeJobReads, 0, "only freshly verified exact proof becomes authoritative");
  }
  const overOverallLimit = await sameTupleCancellation("in_progress", ["ordinary"], false,
    {visibleAt: 40, completeAt: 180, overallMs: 150});
  assert.equal(overOverallLimit.now, 150);
  assert.match(overOverallLimit.failures[0], /^Timed out waiting for the exact/);
  assert.equal(overOverallLimit.proofReads, 0, "discovery cannot extend the overall Smoke cap");
  const supersedingReplacement = await sameTupleCancellation("completed", ["attempt-superseded", "ordinary"], false,
    {listedAttempts: [2, 3]});
  assert.deepEqual(supersedingReplacement.failures, []);
  assert.equal(supersedingReplacement.proofReads, 2, "a freshly listed superseding exact attempt may recover");
  const regressedReplacement = await sameTupleCancellation("completed", ["attempt-superseded", "attempt-superseded", "ordinary"], false,
    {listedAttempts: [2, 3, 2]});
  assert.match(regressedReplacement.failures[0], /regressed to an older run or attempt/);
  assert.equal(regressedReplacement.proofReads, 2, "an older attempt cannot replace an already observed newer attempt");
  assert.equal((await recoveredFailure({original: {conclusion: "timed_out"}})).accepted, true);
  await pendingRefreshCaller(["queued", "completed"], false, {originalConclusion: "timed_out"});
  for (const siblingStatus of ["in_progress", "queued"]) {
    assert.equal(await verify(data => {data.jobs.push({id: 999, status: siblingStatus, conclusion: null});},
      "repository_dispatch", true, true), "snapshot-pending");
  }
  assert.equal(await verify(data => {data.jobs.push({id: 999, status: "completed", conclusion: "skipped"});},
    "repository_dispatch", true, true), true);
  assert.equal(await verify(data => {data.jobs.push({id: 999, status: "completed", conclusion: "failure"});},
    "repository_dispatch", true, true), false);
  const nullableSibling = data => {
    data.jobs.push({id: 999, run_id: data.source.id, run_attempt: data.source.run_attempt,
      head_sha: data.source.head_sha, status: "completed", conclusion: null});
  };
  assert.equal(await verify(nullableSibling, "repository_dispatch", true, true), "snapshot-pending");
  assert.equal(await verify(nullableSibling, "repository_dispatch", true, false), false,
    "a missing sibling conclusion cannot be accepted without bounded convergence");
  assert.equal(await verify(nullableSibling, "pull_request", true, true), false,
    "typed snapshot convergence does not broaden native PR proof");
  for (const change of [
    {run_id: 98}, {run_attempt: 3}, {head_sha: "e".repeat(40)},
    {check_run_url: "https://example.com/check"}, {id: candidate.id},
    {conclusion: "failure"}, {conclusion: "timed_out"}, {conclusion: "cancelled"}, {conclusion: "unknown"}, {conclusion: ""},
  ]) {
    assert.equal(await verify(data => {
      nullableSibling(data);
      Object.assign(data.jobs.at(-1), change);
    }, "repository_dispatch", true, true), false, `missing sibling metadata cannot hide contradictory proof: ${JSON.stringify(change)}`);
  }
  assert.equal(await verify(data => {
    nullableSibling(data);
    data.jobs.push({id: 998, status: "completed", conclusion: "failure"});
  }, "repository_dispatch", true, true), false, "a pending sibling snapshot cannot hide a different terminal sibling failure");
  assert.equal(await verify(data => {
    data.jobs.push({id: 999, status: "in_progress", conclusion: null});
    data.currentPullRequest.head.sha = "e".repeat(40);
  }, "repository_dispatch", true, true), false, "unfinished sibling cannot hide invalid live identity");
  for (const directSnapshots of [["pending", "complete"], ["pending", "pending", "pending", "complete"], ["invalid"]]) {
    await pendingRefreshCaller(["completed", "completed", "completed", "completed"], false, {
      recoverDrift: true, finalIdentity: {baseSha: "d".repeat(40), mergeSha: "e".repeat(40)}, directSnapshots,
      snapshotExpires: directSnapshots.length === 4, directInvalid: directSnapshots[0] === "invalid",
    });
    await pendingRefreshCaller(["completed", "completed", "completed", "completed"], false, {
      recoverDrift: true, finalIdentity: {baseSha: "d".repeat(40), mergeSha: "e".repeat(40)}, directSnapshots,
      successfulSnapshots: true,
      snapshotExpires: directSnapshots.length === 4, directInvalid: directSnapshots[0] === "invalid",
    });
  }
  for (const state of ["complete", "invalid"]) {
    await pendingRefreshCaller(["completed", "completed"], false, {
      recoverDrift: true, finalIdentity: {baseSha: "d".repeat(40), mergeSha: "e".repeat(40)},
      directSnapshots: [state], successfulSnapshots: true, omitGeneralMarker: true,
      directInvalid: state === "invalid",
    });
  }
  await pendingRefreshCaller(["missing-step", "completed"]);
  await pendingRefreshCaller(["nonterminal-step", "completed"]);
  await pendingRefreshCaller(["missing-attempt", "completed"]);
  await pendingRefreshCaller(["null-attempt", "completed"]);
  await pendingRefreshCaller(["missing-attempt", "null-attempt", "missing-attempt", "completed"], false, {snapshotExpires: true});
  await pendingRefreshCaller(["missing-conclusion", "completed"]);
  await pendingRefreshCaller(["null-conclusion", "completed"]);
  await pendingRefreshCaller(["missing-conclusion", "null-conclusion", "missing-conclusion", "completed"], false, {snapshotExpires: true});
  await pendingRefreshCaller(["missing-step", "missing-step", "missing-step", "completed"], false, {snapshotExpires: true});
  const missingCleanup = candidate.steps.filter(step => step.name !== "Stop smoke stack");
  assert.equal((await recoveredFailure({candidate: {steps: missingCleanup}, mutateProof: data => {
    data.definitions[workflowPath].content = Buffer.from("untrusted").toString("base64");
  }})).accepted, false, "missing step metadata cannot hide invalid workflow authority");
  assert.equal((await recoveredFailure({candidate: {steps: missingCleanup}, mutateProof: data => {
    data.currentPullRequest.head.sha = "e".repeat(40);
  }})).accepted, false, "missing steps cannot hide changed live identity");
  assert.equal((await recoveredFailure({candidate: {steps: candidate.steps.map(step =>
    step.name === "Stop smoke stack" ? {...step, conclusion: "failure"} : step)}})).accepted, false);
  assert.equal((await recoveredFailure({candidate: {steps: candidate.steps.map(step =>
    step.name.startsWith("Known canonical") ? {...step, conclusion: "skipped"} : step)}})).accepted.status, "ordinary");

  for (const change of [{run_attempt: 3}, {run_attempt: 1}, {id: 98}, {status: "in_progress"}, {conclusion: "failure"}]) {
    assert.equal(await finalAttemptCheck({...currentAttempt, ...change}), false);
  }
  assert.deepEqual(await recoveredFailure(), {accepted: true, verified: 1, queries: 1});
  const alternateIdentity = {...identity, baseSha: "e".repeat(40), mergeSha: "f".repeat(40)};
  assert.equal((await recoveredFailure({}, {...source, id: 199, conclusion: "failure"}, alternateIdentity)).accepted, true);
  assert.equal((await recoveredFailure({replacement: {conclusion: "failure"}, legacyProof: true})).accepted, false);
  assert.equal((await recoveredFailure({replacement: {conclusion: "failure"}})).accepted, false);
  assert.equal((await recoveredFailure({mutateProof: data => {
    data.jobs[0].steps.push(step("Start database", "failure"));
  }})).accepted, false, "a latest refresh with unrelated failure never supplies exception proof");
  assert.equal((await recoveredFailure({latest: {run_attempt: 3}, mutateProof: data => {
    data.latest.run_attempt = 3;
  }})).accepted, "pending");
  assert.equal((await recoveredFailure({mutateProof: data => {
    data.jobs[0].steps.push(step("Start database", "failure"));
  }, latest: {run_attempt: 2}})).accepted, false);
  await pendingRefreshCaller(["absent", "absent", "absent", "absent", "absent", "completed"], false, {absentExpires: true});
  await pendingRefreshCaller(["cancelled", "queued", "completed"]);
  await pendingRefreshCaller(["timed_out", "queued", "completed"]);
  await pendingRefreshCaller(["cancelled", "timed_out", "cancelled", "timed_out", "timed_out", "completed"], false,
    {absentExpires: true});
  await pendingRefreshCaller(["cancelled", "cancelled", "cancelled", "cancelled", "cancelled", "completed"], false,
    {absentExpires: true});
  await pendingRefreshCaller(["absent", "absent", "absent", "completed"]); // Validation may outlast the former5min-equivalent window.
  await pendingRefreshCaller(["missing-job", "missing-job", "missing-job", "completed"], false, {snapshotExpires: true});
  await pendingRefreshCaller(["completed"], false, {rejectedObject: true});
  await pendingRefreshCaller(["completed", "older", "completed"], false, {finalNull: true});
  await pendingRefreshCaller(["older", "completed"]);
  await pendingRefreshCaller(["completed", "queued", "completed"], false, {rerunFinal: true});
  await pendingRefreshCaller(["completed"], false, {withdrawDuringProof: true});
  await pendingRefreshCaller(["completed"], false, {recoverDrift: true, ordinaryAfterDrift: true, labelRemoved: true,
    finalIdentity: {baseSha: "e".repeat(40), mergeSha: "f".repeat(40)}});
  await pendingRefreshCaller(["absent", "queued", "in_progress", "in_progress", "completed"]);
  await pendingRefreshCaller(["absent", "queued", "absent", "absent", "absent", "completed"]);
  await pendingRefreshCaller(["superseded", "queued", "completed"]);

  for (const status of ["queued", "in_progress", "waiting", "pending", "requested"]) {
    assert.deepEqual(await recoveredFailure({replacement: {status, conclusion: null}}),
      {accepted: "pending", verified: 0, queries: 1});
    assert.equal((await recoveredFailure({replacement: {status, conclusion: "success", run_attempt: undefined}})).accepted, false,
      "a missing attempt must not hide a contradictory nonterminal conclusion");
  }
  for (const run_attempt of [undefined, null]) {
    assert.deepEqual(await recoveredFailure({replacement: {run_attempt}}),
      {accepted: "snapshot-pending", verified: 0, queries: 1},
      "a missing typed replacement attempt waits without reading attempt proof");
  }
  for (const conclusion of [undefined, null]) {
    assert.deepEqual(await recoveredFailure({replacement: {run_attempt: 2, status: "completed", conclusion}}),
      {accepted: "snapshot-pending", verified: 0, queries: 1},
      "an exact completed typed attempt with missing conclusion must wait without reading job proof");
    assert.deepEqual(await recoveredFailure({replacement: {run_attempt: 0, conclusion}}),
      {accepted: false, verified: 0, queries: 1}, "a missing conclusion cannot hide an invalid supplied attempt");
  }
  for (const conclusion of ["cancelled", "timed_out"]) {
    assert.deepEqual(await recoveredFailure({replacement: {conclusion}}),
      {accepted: conclusion, verified: 0, queries: 1}, "a known cancelled/timed-out refresh is bounded pending, never proof");
    for (const change of [
      {run_attempt: null}, {workflow_id: null}, {path: ".github/workflows/other.yml"},
      {repository: {full_name: "other/repo"}}, {head_repository: {full_name: "other/repo"}},
      {head_sha: "not-an-oid"}, {head_sha: [workflowSha]}, {head_branch: undefined},
      {head_branch: "feature"}, {display_title: "ambiguous"},
    ]) {
      assert.deepEqual(await recoveredFailure({replacement: {conclusion, ...change}}),
        {accepted: false, verified: 0, queries: 1}, "ambiguous unusable source identity cannot enter recovery");
    }
  }
  for (const conclusion of ["", false, 0, {}]) {
    assert.deepEqual(await recoveredFailure({replacement: {conclusion}}),
      {accepted: false, verified: 0, queries: 1}, "an invalid present conclusion cannot become pending");
  }
  for (const run_attempt of [0, -1, 1.5, "2", true, {}]) {
    assert.deepEqual(await recoveredFailure({replacement: {run_attempt}}),
      {accepted: false, verified: 0, queries: 1}, "an invalid present attempt cannot become pending or read proof");
  }
  assert.equal((await recoveredFailure({mutateProof: data => {data.source.run_attempt = 3;}})).accepted, false,
    "an already-positive listed attempt still must match the exact attempt proof");
  assert.deepEqual(await recoveredFailure({headRepository: "fork/FireMUD", absent: true}),
    {accepted: false, verified: 0, queries: 0});
  await pendingRefreshCaller(["completed"], false, {labelRemoved: true});
  await pendingRefreshCaller(["completed"], false, {headRepository: "fork/FireMUD"});
  await pendingRefreshCaller(["completed"], false, {directProof: true});
  await pendingRefreshCaller(["completed"], false, {directProof: true, labelRemoved: true});
  await pendingRefreshCaller(["completed"], false, {directProof: true, withdrawDuringFinal: true});
  await pendingRefreshCaller(["completed", "completed"], false, {
    recoverDrift: true, labelRemoved: true,
    finalIdentity: {baseSha: "d".repeat(40), mergeSha: "e".repeat(40)},
  });
  await pendingRefreshCaller(["absent"], false, {labelRemoved: true});
  await pendingRefreshCaller(["completed", "completed"], false, {
    recoverDrift: true, proofDrift: true,
    finalIdentity: {baseSha: "d".repeat(40), mergeSha: "e".repeat(40)},
  });
  await pendingRefreshCaller(["queued", "in_progress", "completed"]);
  await pendingRefreshCaller(["queued", "in_progress"], true);
  assert.equal((await recoveredFailure({absent: true})).accepted, "absent");
  assert.equal((await recoveredFailure({noProducer: true})).accepted, "snapshot-pending");
  assert.equal((await recoveredFailure({noProducer: true, mutateProof(data) {
    data.definitions[workflowPath].content = Buffer.from("wrong immutable producer").toString("base64");
    data.definitions[workflowPath].size = Buffer.byteLength("wrong immutable producer");
  }})).accepted, false, "an untrusted typed run must fail before waiting for omitted jobs");
  for (const knownPlay of [false, true]) {
    for (const event of ["pull_request", "repository_dispatch"]) {
      for (const suffix of ["", "@develop", "@refs/heads/develop", "@feature+metadata", "@feature@metadata", "@refs/heads/feature./test", "@feature/ā"]) {
        assert.equal(await verify(data => { data.source.path = workflowPath + suffix; }, event, knownPlay), true);
      }
      assert.equal(await verify(data => {
        data.source.path = `${workflowPath}@refs/pull/${data.pr}/merge`;
      }, event, knownPlay), event === "pull_request", "merge-ref spelling requires a native current-PR attempt");
      for (const suffix of ["@refs/heads/a..b", "@refs/heads/trailing.", "@@", "@refs/tags/develop",
        "@refs/pull/3391/merge", "@refs/pull/03390/merge", "@refs/pull/3390/head",
        "@refs/pull/3390/merge/extra", "@refs/pull/3390/merge@develop", "@refs/pull/3390/merge.lock"]) {
        assert.equal(await verify(data => { data.source.path = workflowPath + suffix; }, event, knownPlay), false,
          `${event}: invalid runtime source path suffix ${suffix}`);
      }
      assert.equal(await verify(data => { data.source.path = ".github/workflows/other.yml@develop"; }, event, knownPlay), false);
    }
    assert.equal(await verify(data => {
      data.pr = "3451";
      data.source.display_title = data.source.display_title.replace("pr-3390", `pr-${data.pr}`);
      data.source.path = `${workflowPath}@refs/pull/${data.pr}/merge`;
    }, "pull_request", knownPlay), true, "merge-ref matching follows the current PR number, not a fixed allowlist");
    for (const invalidate of [
      data => {data.source.id++;}, data => {data.source.run_attempt++;},
      data => {data.source.repository.full_name = "attacker/FireMUD";},
      data => {data.source.display_title += " unrelated";},
      data => {data.source.head_sha = "e".repeat(40);},
      data => {data.latest.run_attempt++;},
      data => {data.jobs[0].conclusion = "failure";},
      data => {data.definitions[workflowPath].size++;},
    ]) {
      assert.equal(await verify(data => {
        data.source.path = `${workflowPath}@refs/pull/${data.pr}/merge`;
        invalidate(data);
      }, "pull_request", knownPlay), false, "merge-ref spelling cannot bypass existing exact producer proof");
    }
  }
  const marker = "Known canonical transition PLAY failure with successful authenticated cleanup";
  const ordinary = candidate.steps.map(step => step.name === marker
    ? {...step, conclusion: "skipped"} : {...step});
  const ordinaryOptions = {candidate: {steps: ordinary}, mutateProof(data) {data.currentPullRequest.labels = [];}};
  assert.equal((await recoveredFailure(ordinaryOptions, null, identity, true)).accepted.status, "ordinary",
    "an authenticated passing typed run with explicitly skipped exception needs no label");
  const ordinaryWithoutSmoke = ordinary.filter(step => step.name !== "Run credential-free full-stack smoke");
  assert.equal((await recoveredFailure({...ordinaryOptions, candidate: {steps: ordinaryWithoutSmoke}})).accepted.status, "ordinary",
    "a fingerprinted successful native job and guard attest an omitted smoke row during recovery too");
  assert.equal(await verify(data => {
    Object.assign(data.run, data.source);
    data.legacyDefinition = true;
    data.candidate.steps = structuredClone(ordinaryWithoutSmoke);
  }, "repository_dispatch", false, true), false, "a preclaim typed producer cannot attest ordinary proof");
  const ordinaryMissingCleanup = ordinary.map(step => step.name === "Stop smoke stack"
    ? {...step, conclusion: "failure"} : step);
  assert.equal((await recoveredFailure({...ordinaryOptions, candidate: {steps: ordinaryMissingCleanup}})).accepted, false,
    "a typed recovery with unsuccessful cleanup is not ordinary proof");
  assert.equal((await recoveredFailure({...ordinaryOptions, candidate: {steps: ordinary.concat(ordinary.find(step => step.name === marker))}})).accepted, false,
    "duplicate exception markers are terminal");
  assert.equal((await recoveredFailure({candidate: {status: "in_progress", conclusion: null}})).accepted, "snapshot-pending");
  await pendingRefreshCaller(["absent", "queued", "completed"]);
  await pendingRefreshCaller(["missing-job", "pending-job", "completed"]);
  await pendingRefreshCaller(["absent", "absent"], true);
  await pendingRefreshCaller(["completed"], false, {originalError: Object.assign(new Error("missing"), {status: 404})});
  const unavailableOriginal = () => Object.assign(new Error("original attempt jobs remain unavailable"), {status: 502});
  const recoveredUnavailable = await pendingRefreshCaller(["missing-conclusion", "completed"], false,
    {originalError: unavailableOriginal()});
  assert.equal(recoveredUnavailable.originalJobReads, 2);
  assert.equal(recoveredUnavailable.sleeps, 1, "a null replacement conclusion waits before fresh exact proof, despite original read errors");
  await pendingRefreshCaller(["missing-conclusion", "completed"], false,
    {originalError: unavailableOriginal(), ordinaryRecovery: true});
  await pendingRefreshCaller(["completed"], false, {originalError: unavailableOriginal(), rejectedObject: true});
  await pendingRefreshCaller(["missing-conclusion", "null-conclusion", "missing-conclusion", "completed"], false,
    {originalError: unavailableOriginal(), snapshotExpires: true});
  await pendingRefreshCaller(["absent", "absent", "absent", "absent", "absent", "completed"], false,
    {originalError: unavailableOriginal(), absentExpires: true});
  const originalPermissionDenied = new TerminalGitHubRequestError("original attempt jobs permission denied");
  await assert.rejects(pendingRefreshCaller(["completed"], false, {originalError: originalPermissionDenied}),
    error => error === originalPermissionDenied, "terminal permission errors must not enter refresh recovery");
  for (const change of [
    data => {data.jobs = [];},
    data => {data.jobs[0].status = "in_progress"; data.jobs[0].conclusion = null;},
  ]) {
    assert.equal(await verify(change, "repository_dispatch", true, true), "snapshot-pending");
    assert.equal(await verify(change, "repository_dispatch", true, false), false);
    for (const invalidate of [
      data => {data.currentPullRequest.labels = [];},
      data => {data.currentPullRequest.head.sha = "e".repeat(40);},
      data => {data.currentBase.object.sha = "e".repeat(40);},
      data => {data.latest.id++;},
      data => {data.definitions[workflowPath].size++;},
    ]) {
      assert.equal(await verify(data => {change(data); invalidate(data);}, "repository_dispatch", true, true), false,
        "incomplete producer must not hide failed identity/definition/currentness");
    }
  }
  for (const invalidate of [
    data => {data.jobs.push({...data.jobs[0], id: 124});},
    data => {data.jobs[0].head_sha = "e".repeat(40);},
    data => {data.jobs[0].conclusion = "failure";},
    data => {data.jobs[0].status = "unrecognized";},
    data => {data.jobs[0].status = "in_progress";},
  ]) assert.equal(await verify(invalidate, "repository_dispatch", true, true), false,
    "duplicates, provenance, terminal mismatch and contradictory nonterminal conclusion never become pending");
  await refreshFinalIdentity();
  await refreshFinalIdentity(true);
  for (const event of ["pull_request", "repository_dispatch"]) {
    await selectedProducerFinalFence(event);
    await selectedProducerFinalFence(event, true);
    await selectedProducerFinalFence(event, false, false, false, "label");
  }
  await selectedProducerFinalFence("repository_dispatch", false, true);
  await selectedProducerFinalFence("repository_dispatch", false, false, true);
  for (const change of ["base", "closed", "head", "retarget", "rerun", "deadline", "attempt-deadline"]) {
    await selectedProducerFinalFence("repository_dispatch", false, false, false, change);
  }
  for (const disposition of ["ordinary", "verified"]) {
    for (const change of [null, "base", "closed", "head", "retarget", "unavailable", "rerun-at-final-attempt",
      ...(disposition === "verified" ? ["label", "deadline"] : [])]) {
      await recoveredFinalFence(disposition, change);
    }
  }
  await pendingRefreshCaller(["completed"], true, {finalIdentity: {baseSha: "d".repeat(40)}});
  await pendingRefreshCaller(["completed"], true, {finalIdentity: {mergeSha: "e".repeat(40)}});
  await pendingRefreshCaller(["completed", "completed"], false, {
    recoverDrift: true, finalIdentity: {baseSha: "d".repeat(40), mergeSha: "e".repeat(40)},
  });
  await pendingRefreshCaller(["absent", "completed"], false, {
    recoverDrift: true, finalIdentity: {baseSha: "d".repeat(40), mergeSha: "e".repeat(40)},
  });



  for (const options of [
    {repository: "attacker/FireMUD"}, {original: {event: "repository_dispatch"}},
    {original: {status: "in_progress"}}, {original: {conclusion: "success"}},
    {original: {id: 0}},
    {replacement: {run_attempt: 0}}, {replacement: {event: "pull_request"}},
    {replacement: {status: "unknown"}},
    {replacement: {conclusion: "cancelled", head_branch: "other"}},
  ]) {
    const result = await recoveredFailure(options);
    assert.equal(result.accepted, false, JSON.stringify(options));
    assert.equal(result.verified, 0, JSON.stringify(options));
  }
  for (const mutateProof of [
    d => {d.currentPullRequest.labels = [];},
    d => {d.identity.headSha = "e".repeat(40);},
    d => {d.source.head_repository.full_name = "attacker/FireMUD";},
    d => {d.source.head_branch = "other";},
    d => {d.latest.id++;},
    d => {d.candidate.steps.find(s => s.name === "Stop smoke stack").conclusion = "failure";},
    d => {d.candidate.steps.find(s => s.name === "Export fixed-tag preview image artifact").conclusion = "success";},
    d => {d.definitions[workflowPath].content = Buffer.from("untrusted workflow").toString("base64");},
  ]) assert.equal((await recoveredFailure({mutateProof})).accepted, false);
  await assert.rejects(recoveredFailure({lookupError: new Error("unavailable")}), /unavailable/);
  assert.equal(markerAccepted(), true);
  const refreshMarker = {"github.event_name": "repository_dispatch",
    "github.event.pull_request.labels.*.name": [], "needs.image-meta.outputs.canonical_play_transition": "true"};
  assert.equal(markerAccepted(refreshMarker), true);
  for (const overrides of [
    {"github.event.action": "other"}, {"needs.image-meta.outputs.canonical_play_transition": "false"},
    {"needs.image-meta.outputs.canonical_play_transition": ""}, {"steps.runtime-cleanup.outcome": "failure"},
    {"steps.runtime-smoke.outputs.known_play_failure": ""}, {"steps.runtime-smoke.outcome": "success"},
    {"needs.image-meta.outputs.runtime_smoke_required": "false"}, {"github.repository": "attacker/FireMUD"},
  ]) assert.equal(markerAccepted({...refreshMarker, ...overrides}), false);
  for (const overrides of [
    {"steps.runtime-smoke.outputs.known_play_failure": ""},
    {"steps.runtime-smoke.outputs.known_play_failure": "malformed"},
    {"steps.runtime-smoke.outcome": "success"},
    {"steps.runtime-cleanup.outcome": "failure"},
    {"steps.runtime-cleanup.outcome": "skipped"},
    {"needs.image-meta.outputs.runtime_smoke_required": "false"},
    {"github.event.pull_request.labels.*.name": []},
    {"github.repository": "attacker/FireMUD"},
    {"github.event_name": "repository_dispatch"},
    {"github.event_name": "workflow_run"},
  ]) assert.equal(markerAccepted(overrides), false);
  assert.equal(await verify(), true);
  for (const event of ["pull_request", "repository_dispatch"]) {
    assert.equal(await verify(d => {
      d.legacyDefinition = true;
      d.run.conclusion = d.source.conclusion = d.latest.conclusion = d.candidate.conclusion = "failure";
      for (const step of d.candidate.steps) if (failures.includes(step.name)) step.conclusion = "failure";
    }, event), event === "pull_request", "the exact historical fail-red definition remains eligible for native PR proof");
  }
  assert.equal(await verify(() => {}, "repository_dispatch"), true);
  const omitTypedPlayJobAttempt = data => {
    delete data.candidate.run_attempt;
    delete data.jobs[0].run_attempt;
    data.source.run_started_at = "2026-09-01T00:00:01Z";
    data.source.updated_at = "2026-09-01T00:30:01Z";
    data.jobs[0].started_at = data.source.run_started_at;
    data.jobs[0].completed_at = data.source.updated_at;
  };
  assert.equal(await verify(omitTypedPlayJobAttempt, "repository_dispatch", true, true), true);
  assert.equal(await verify(data => {
    omitTypedPlayJobAttempt(data);
    data.jobs[0].started_at = "2026-09-01T00:00:00Z";
  }, "repository_dispatch", true, true), false, "PLAY cannot use an omitted-field job from outside the attempt window");
  assert.equal(await verify(data => {
    omitTypedPlayJobAttempt(data);
    delete data.jobs[0].completed_at;
  }, "repository_dispatch", true, true), "snapshot-pending", "an incomplete job window grants no PLAY proof");
  assert.equal(await verify(data => {
    omitTypedPlayJobAttempt(data);
    data.jobs[0].run_attempt = 1;
  }, "repository_dispatch", true, true), false, "an explicit different attempt cannot use the time fallback");
  assert.equal(await verify(data => {
    omitTypedPlayJobAttempt(data);
    data.jobs[0].steps = data.jobs[0].steps.filter(step => step.name !== "Stop smoke stack");
  }, "repository_dispatch", true, true), "snapshot-pending", "an exact job window cannot substitute for cleanup");
  const preclaimWorkflow = Buffer.from(`
name: Build Runtime Images
on:
  repository_dispatch:
    types: [pr-runtime-base-refresh]
jobs:
  image-meta:
    name: Derive Runtime Image Metadata
    runs-on: ubuntu-latest
    steps:
      - run: echo 'Prepare runtime image metadata'
`);
  for (const knownPlay of [true, false]) {
    const accepted = await verify(data => Object.assign(data.definitions[workflowPath], {
      content: preclaimWorkflow.toString("base64"), size: preclaimWorkflow.length,
    }), "repository_dispatch", knownPlay);
    assert.equal(accepted, false,
      `a preclaim typed definition cannot prove its base ref for ${knownPlay ? "the PLAY exception" : "ordinary smoke"}`);
  }
  const acceptsWorkflowHash = new Function("canonicalRuntimeWorkflowSha256",
    `${fn}; return isSuccessfulRuntimeWorkflowDefinition;`)(canonicalRuntimeWorkflowSha256);
  assert.equal(acceptsWorkflowHash(canonicalRuntimeWorkflowSha256), true);
  for (const preclaimDigest of [
    "2a769961890119fc91a83b2987537122704f6624035d1572b446569d5f9d11a1",
    "877a1a1656f6b625c9c2cbece0cf55d8657de320ceae45f3e6c50301a850b30b",
    "ea6ade0f69718573aeac4e4b5a1e9050e53e1e3cef3426b8791f182d8d49e112",
    "107a7bc895f890173161ea09f707ce93d8e170093aa8c8c528fc5f98430e1bac",
  ]) assert.equal(acceptsWorkflowHash(preclaimDigest), false, "a retired preclaim digest must not regain authority");
  const arbitraryBytes = Buffer.concat([bytes, Buffer.from("\n# Independently rehashed, not allowlisted\n")]);
  for (const event of ["pull_request", "repository_dispatch"]) {
    assert.equal(await verify(data => Object.assign(data.definitions[workflowPath], {
      content: arbitraryBytes.toString("base64"), size: arbitraryBytes.length,
    }), event), false, "an arbitrary recomputed digest is not authority");
  }
  for (const path of Object.keys(classifierDefinitions)) {
    assert.equal(await verify(d => {
      const altered = Buffer.concat([Buffer.from(d.definitions[path].content, "base64"), Buffer.from("\n# altered classifier\n")]);
      d.definitions[path].content = altered.toString("base64");
      d.definitions[path].size = altered.length;
    }), false, `altered classifier bytes must fail closed: ${path}`);
    for (const change of [
      {type: "dir"}, {path: "other-classifier"}, {encoding: "none"}, {content: null}, {size: 0},
    ]) assert.equal(await verify(d => {Object.assign(d.definitions[path], change);}), false, `${path}: ${JSON.stringify(change)}`);
    await assert.rejects(verify(d => {delete d.definitions[path];}), /definition unavailable/);
  }
  assert.equal(await verify(d => {
    const marker = d.jobs[0].steps.find(step => step.name.startsWith("Known canonical"));
    marker.conclusion = "skipped";
    d.currentPullRequest.labels = [];
    const compose = d.definitions["docker/docker-compose.smoke-images.override.yml"];
    const changed = Buffer.concat([Buffer.from(compose.content, "base64"), Buffer.from("\n# changed compose\n")]);
    Object.assign(compose, {content: changed.toString("base64"), size: changed.length});
  }, "repository_dispatch", true, false, true), "ordinary",
  "the exact ordinary proof must not depend on exception-only classifier hashes");
  for (const stackPr of [3405, 3409, 3407, 3408, 3410]) {
    assert.equal(await verify(d => {d.pr = String(stackPr); d.source.display_title = d.source.display_title.replace("pr-3390", `pr-${stackPr}`);}), true);
  }
  for (const mutate of [
    d => {d.pr = "3391";},
    d => {d.consumerRepository = "attacker/FireMUD";},
    d => {d.currentPullRequest.labels = [];},
    d => {d.currentPullRequest.labels = [{name: "other"}];},
    d => {d.currentPullRequest.state = "closed";},
    d => {d.currentPullRequest.head.sha = "e".repeat(40);},
    d => {d.currentPullRequest.head.repo.full_name = "attacker/FireMUD";},
    d => {d.currentPullRequest.base.repo.full_name = "attacker/FireMUD";},
    d => {d.eventHeadRepository = "fork-owner/FireMUD"; d.source.head_repository.full_name = d.eventHeadRepository;},
    d => {d.currentPullRequest.base.ref = "main";},
    d => {d.identity.baseSha = "d".repeat(40);},
    d => {d.identity.headSha = "d".repeat(40);},
    d => {d.identity.mergeSha = "d".repeat(40);},
    d => {d.run.event = "workflow_dispatch";},
    d => {d.source.event = "workflow_run";},
    d => {d.source.run_attempt = 1;},
    d => {d.latest.id = 123;},
    d => {d.latest.run_attempt = 1;},
    d => {d.latest.conclusion = "failure"; assert.equal(d.source.conclusion, "success");},
    d => {d.source.path = ".github/workflows/spoof.yml";},
    d => {d.source.repository.full_name = "attacker/FireMUD";},
    d => {d.definitions[workflowPath].content = Buffer.from("spoof").toString("base64"); d.definitions[workflowPath].size = 5;},
    d => {d.jobs.push({...d.candidate, id: 124});},
    d => {d.jobs.push({id: 2, status: "completed", conclusion: "failure"});},
    d => {d.jobs[0].steps.push(step("Unrelated failure", "failure"));},
    d => {d.jobs[0].steps.find(s => s.name === "Stop smoke stack").conclusion = "failure";},
    d => {d.jobs[0].steps.find(s => s.name.startsWith("Known canonical transition")).conclusion = "skipped";},
    d => {d.jobs[0].steps = d.jobs[0].steps.filter(s => !s.name.startsWith("Known canonical transition"));},
    d => {d.jobs[0].steps.find(s => s.name.startsWith("Export fixed")).conclusion = "success";},
    d => {d.jobs[0].steps = d.jobs[0].steps.filter(s => !s.name.startsWith("Export fixed"));},
    d => {d.source.conclusion = "failure";},
    d => {d.jobs[0].steps.find(s => s.name === "Run credential-free full-stack smoke").conclusion = "failure";},
    d => {d.jobs[0].steps.find(s => s.name === "Require successful runtime smoke and authenticated cleanup").conclusion = "failure";},
    d => {d.jobs = [];},
    d => {d.jobs[0].steps = [];},
    d => {delete d.jobs[0].steps;},
  ]) {
    for (const event of ["pull_request", "repository_dispatch"]) {
      assert.equal(await verify(mutate, event), false, `${event}: ${mutate.toString()}`);
    }
  }
  assert.equal(await verify(d => {d.latest.run_attempt = 3;}, "pull_request"), false);
  assert.equal(await verify(d => {d.latest.run_attempt = 3;}, "repository_dispatch"), "attempt-superseded");
  for (const mutate of [
    d => {d.source.head_branch = "feature/untrusted";},
    d => {d.source.head_sha = "invalid";},
    d => {d.source.event = "pull_request";},
    d => {d.currentPullRequest.merge_commit_sha = "e".repeat(40);},
    d => {d.currentBase.object.sha = "e".repeat(40);},
    d => {d.currentBase.ref = "refs/heads/main";},
    d => {delete d.currentBase.object;},
  ]) assert.equal(await verify(mutate, "repository_dispatch"), false, mutate.toString());
  for (const knownPlay of [false, true]) {
    assert.equal(await verify(data => {
      data.identity.baseRef = data.currentPullRequest.base.ref = "main";
      data.currentBase.ref = "refs/heads/main"; // All three object IDs remain unchanged.
    }, "repository_dispatch", knownPlay), false,
      "an otherwise exact typed attempt is not proof for another base ref at the same commit");
    assert.equal(await verify(data => {
      data.jobs.find(job => job.name === "Derive Runtime Image Metadata").steps[0].name =
        "Runtime refresh claim generation 1 attempt 1 tag " + data.claimTag;
    }, "repository_dispatch", knownPlay), false, "retained marker must bind the current native attempt");
  }
  console.log("Canonical PLAY transition exception positive and negative contracts passed.");
})().catch(error => {console.error(error); process.exitCode = 1;});
NODE


# Exercise the actual trusted completion-reconciler script without provider calls.
python3 - "$ROOT_DIR" "$smoke_clock_fixture.reconcile" <<'PY'
import sys
from pathlib import Path
import yaml
root = Path(sys.argv[1])
publisher = yaml.load((root / ".github/workflows/publish-pr-runtime-images.yml").read_text(), Loader=yaml.BaseLoader)
runtime = yaml.load((root / ".github/workflows/runtime-images.yml").read_text(), Loader=yaml.BaseLoader)
job = publisher["jobs"]["reconcile-failed-pr-runtime"]
assert job["permissions"] == {"actions": "read", "pull-requests": "read", "contents": "write"}
assert job["concurrency"] == runtime["jobs"]["dispatch-pr-base-refreshes"]["concurrency"] == {"group": "runtime-pr-refresh-dispatch", "queue": "max"}
assert "concurrency" not in runtime["jobs"]["image-meta"]
def queue_paths(value, prefix=()):
    if not isinstance(value, dict):
        return []
    return [prefix + (key,) for key in value if key == "queue"] + [path for key, child in value.items() for path in queue_paths(child, prefix + (key,))]
assert queue_paths(publisher) == [("jobs", "reconcile-failed-pr-runtime", "concurrency", "queue")]
assert queue_paths(runtime) == [("concurrency", "queue"), ("jobs", "dispatch-pr-base-refreshes", "concurrency", "queue")]

assert all("checkout" not in step.get("uses", "") for step in job["steps"])
assert "github.event.workflow_run.event == 'pull_request'" in job["if"]
assert publisher["on"]["workflow_run"] == {
    "workflows": ["Build Runtime Images", "CI — Validation"], "types": ["completed"],
}
# Exercise the admission expressions themselves, not just the downstream JS proof.
import json
Path(sys.argv[2] + ".admission").write_text(json.dumps(
    {name: publisher["jobs"][name]["if"] for name in ("source", "reconcile-failed-pr-runtime")}
))
Path(sys.argv[2]).write_text(next(step["with"]["script"] for step in job["steps"] if "github-script" in step.get("uses", "")))
Path(sys.argv[2] + ".dispatcher").write_text(next(
    step["with"]["script"] for step in runtime["jobs"]["dispatch-pr-base-refreshes"]["steps"] if "github-script" in step.get("uses", "")
))
PY
node - "$smoke_clock_fixture.reconcile" <<'NODE'
const assert = require("node:assert/strict"), fs = require("node:fs");
const admission = JSON.parse(fs.readFileSync(process.argv[2] + ".admission", "utf8"));
const runtimePath = ".github/workflows/runtime-images.yml", validationPath = ".github/workflows/ci.yml";
const topologyBase = "b".repeat(40), topologyHead = "a".repeat(40), topologyMerge = "c".repeat(40);
const runtimeName = `Build Runtime Images secure-pr-artifact pr-42 base-${topologyBase} head-${topologyHead} merge-${topologyMerge} mode-required`;
const validationName = `CI — Validation pr-42 base-${topologyBase} head-${topologyHead}`;
function admits(job, overrides = {}) {
  const {eventName = "workflow_run", event = "pull_request", name = "Build Runtime Images", displayTitle = runtimeName, path = runtimePath,
    conclusion = "success", foreign = false, action = "", branch = "main"} = overrides;
  // The fixture exercises the workflow's string-only admission expressions.
  // Fold string literals and input values as Actions does for comparisons.
  const expression = admission[job].replace(/'[^']*'/g, literal => literal.toLowerCase());
  assert.match(expression, /^\$\{\{ .* \}\}$/);
  const evaluate = new Function("github", "contains", "fromJSON", "format", "startsWith", "return " + expression.slice(3, -2));
  return Boolean(evaluate({event_name: eventName.toLowerCase(), repository: "example/firemud", ref: "refs/heads/" + branch.toLowerCase(),
    event: {action: action.toLowerCase(), repository: {default_branch: "main"},
      workflow_run: {name: name.toLowerCase(), display_title: displayTitle.toLowerCase(), path: path.toLowerCase(),
        event: event.toLowerCase(), conclusion: conclusion.toLowerCase(),
        head_repository: {full_name: foreign ? "fork/foreign" : "example/firemud"}}}},
    (values, value) => values.includes(value), JSON.parse, (template, arg) => template.replace("{0}", arg),
    (value, prefix) => value.toLowerCase().startsWith(prefix.toLowerCase())));
}
const reconciler = "reconcile-failed-pr-runtime";
const validation = {name: "CI — Validation", displayTitle: validationName, path: validationPath};
for (const conclusion of ["success", "failure", "timed_out", "cancelled"]) {
  assert.equal(admits("source", {...validation, conclusion}), false, conclusion);
  assert.equal(admits(reconciler, {...validation, conclusion}), ["success", "cancelled"].includes(conclusion), conclusion);
  assert.equal(admits("source", {conclusion}), conclusion === "success", conclusion);
  assert.equal(admits(reconciler, {conclusion}), conclusion !== "success", conclusion);
}
const qualified = path => `${path}@refs/heads/develop`;
assert.equal(admits("source", {path: qualified(runtimePath)}), true);
assert.equal(admits(reconciler, {path: qualified(runtimePath), conclusion: "failure"}), true);
assert.equal(admits(reconciler, {...validation, path: qualified(validationPath), conclusion: "cancelled"}), true);
assert.equal(admits(reconciler, {...validation, path: qualified(validationPath), conclusion: "success"}), true);
assert.equal(admits("source", {path: ".github/workflows/untrusted.yml"}), false);
assert.equal(admits(reconciler, {...validation, path: ".github/workflows/untrusted.yml", conclusion: "cancelled"}), false);
assert.equal(admits(reconciler, {...validation, conclusion: "cancelled", event: "push"}), false);
assert.equal(admits(reconciler, {...validation, conclusion: "cancelled", foreign: true}), false);
assert.equal(admits("source", {event: "repository_dispatch"}), true);
assert.equal(admits("source", {eventName: "repository_dispatch", action: "pr-runtime-image-publication"}), true);
assert.equal(admits("source", {eventName: "repository_dispatch", action: "pr-runtime-image-publication", branch: "other"}), false);
assert.equal(admits("source", {eventName: "REPOSITORY_DISPATCH", action: "PR-RUNTIME-IMAGE-PUBLICATION", branch: "Main"}), true);
const execute = new Function("github", "context", "core", "Date", "setTimeout", "require",
  `return (async () => {${fs.readFileSync(process.argv[2], "utf8")}\n})()`);
async function exactRerunChronology() {
  const source = fs.readFileSync(process.argv[2] + ".dispatcher", "utf8");
  const classifierStart = source.indexOf("const classifyTypedOutcome =");
  const classifierEnd = source.indexOf("const exactRuntimeProducerTitle =", classifierStart);
  assert.ok(classifierStart >= 0 && classifierEnd > classifierStart, "Runtime Images must define its typed outcome classifier");
  const declaration = source.slice(classifierStart, classifierEnd);
  const buildClassifier = new Function("github", "context", "fanoutOptions",
    "expiredPublicationCanBeRebuilt", `${declaration}\nreturn classifyTypedOutcome;`);
  const repository = {full_name: "example/firemud"};
  const run = {
    id: 100, workflow_id: 7, run_attempt: 2, path: runtimePath, display_title: "typed refresh",
    event: "repository_dispatch", head_branch: "develop", head_sha: "d".repeat(40),
    status: "completed", conclusion: "success", name: "Build Runtime Images",
    repository, head_repository: repository, created_at: "2026-11-23T01:58:34Z",
  };
  const attempt = {
    ...run, created_at: "2026-11-23T03:36:17Z", run_started_at: "2026-11-23T03:36:16Z",
    updated_at: "2026-11-23T03:38:00Z",
  };
  const job = {
    id: 101, name: "PR Full-Stack Smoke (runtime-required=false)", run_id: run.id,
    run_attempt: run.run_attempt, head_sha: run.head_sha, workflow_name: run.name,
    status: "completed", conclusion: "success",
    started_at: "2026-11-23T03:36:18Z", completed_at: "2026-11-23T03:37:59Z",
    steps: [
      {name: "Known canonical transition PLAY failure with successful authenticated cleanup",
        status: "completed", conclusion: "skipped"},
      {name: "Upload preview image artifact", status: "completed", conclusion: "success",
        started_at: "2026-11-23T03:37:53Z", completed_at: "2026-11-23T03:37:58Z"},
    ],
  };
  let observed = attempt;
  let latest = run;
  let artifactChecks = 0;
  const github = {rest: {actions: {
    getWorkflowRunAttempt: async ({run_id, attempt_number}) => {
      assert.equal(run_id, run.id);
      assert.equal(attempt_number, run.run_attempt);
      return {data: observed};
    },
    listJobsForWorkflowRunAttempt: async () => ({data: {jobs: [job], total_count: 1}}),
    getWorkflowRun: async () => ({data: latest}),
  }}};
  const classify = buildClassifier(github, {repo: {owner: "example", repo: "firemud"}},
    value => value, async () => {artifactChecks++; return true;});
  assert.equal(await classify(run, run.name, {}), "expired-unpublished");
  assert.equal(artifactChecks, 1);
  observed = {...attempt, created_at: "2026-11-23T03:39:00Z"};
  assert.equal(await classify(run, run.name, {}), false);
  assert.equal(artifactChecks, 1);
  observed = attempt;
  latest = {...run, run_attempt: 3};
  await assert.rejects(classify(run, run.name, {}), /changed during exact attempt proof/);
}
async function run(kind, shared = {visible: false, posts: 0}) {
  const base = "b".repeat(40), head = "a".repeat(40), merge = "c".repeat(40), repository = "example/firemud";
  const title = `Build Runtime Images secure-pr-artifact pr-42 base-${base} head-${head} merge-${merge} mode-required`;
  const source = {id: 100, run_attempt: 1, workflow_id: 7, name: "Build Runtime Images", path: ".github/workflows/runtime-images.yml",
    display_title: title, head_sha: head, head_branch: "feature", event: "pull_request", status: "completed", conclusion: "failure",
    repository: {full_name: repository}, head_repository: {full_name: repository}, created_at: "2026-11-18T00:00:00Z"};
  const ci = {...source, id: 90, workflow_id: 8, path: ".github/workflows/ci.yml", name: "CI — Validation",
    display_title: `CI — Validation pr-42 base-${base} head-${head}`};
  const wake = kind.startsWith("wake-");
  if (wake) kind = kind.slice("wake-".length);
  const metadataWake = kind.startsWith("metadata-wake-");
  const cancelledCase = kind.startsWith("cancel-") || metadataWake;
  if (kind === "qualified-runtime") source.path = qualified(runtimePath);
  const olderCi = cancelledCase && !["cancel-older-failed", "metadata-wake-older-failed"].includes(kind) ? {...ci, conclusion: "success"} : ci;
  const newerCancelled = {...ci, id: 91, conclusion: "cancelled",
    path: kind === "cancel-qualified" ? qualified(validationPath) : validationPath};
  const newerMetadata = {...ci, id: 92, conclusion: "success",
    path: kind === "metadata-wake-qualified" ? qualified(validationPath) : validationPath};
  const refresh = {...source, id: 110, event: "repository_dispatch", head_branch: "develop", head_sha: "d".repeat(40),
    created_at: shared.refreshCreatedAt ?? source.created_at};
  const claimTag = "f".repeat(40);
  const claimRef = `tags/firemud-runtime-refresh-intent/v1/pr-42/${merge}/${require("node:crypto")
    .createHash("sha256").update("develop", "utf8").digest("hex")}/g1`;
  const replacementRefresh = () => ({...refresh, id: refresh.id + 1, status: "queued", conclusion: null});
  if (kind === "visible-pending-refresh") Object.assign(refresh, {status: "in_progress", conclusion: null});
  const event = structuredClone(wake ? metadataWake ? newerMetadata : newerCancelled : source);
  if (kind === "malformed-callback-path") event.path += "@refs/heads/a..b";
  if (kind === "cancel-wake-wrong-id") event.workflow_id = source.workflow_id;
  if (kind === "cancel-wake-stale-head") event.head_sha = base;
  if (kind === "cancel-wake-fork") event.head_repository.full_name = "fork/repo";
  if (kind === "cancel-wake-nonterminal") event.status = "in_progress";
  if (kind === "metadata-wake-wrong-workflow") event.workflow_id = source.workflow_id;
  if (kind === "metadata-wake-wrong-attempt") event.run_attempt = 2;
  if (kind === "metadata-wake-stale-head") event.head_sha = base;
  if (kind === "metadata-wake-foreign") event.repository.full_name = "foreign/repo";
  if (kind === "metadata-wake-fork") event.head_repository.full_name = "foreign/repo";
  if (kind === "metadata-wake-malformed-path") event.path += "@refs/heads/a..b";
  if (kind === "typed-callback") event.event = "repository_dispatch";
  if (kind === "nested-callback") event.event = "workflow_run";
  if (kind === "fork") event.head_repository.full_name = "fork/repo";
  if (kind === "success") event.conclusion = "success";
  const startClock = Date.parse(source.created_at);
  const sameSecond = ["same-second", "ambiguous-same-second"].includes(kind);
  let clock = startClock + (sameSecond ? 200 : 0), tupleReads = 0, sourceReads = 0, metadataReads = 0, wakeReads = 0, ciInventoryReads = 0, refreshInventoryReads = 0;
  let cancelledAttemptReads = 0;
  const github = {rest: {
    actions: {
      listJobsForWorkflowRunAttempt: async request => {
        const {run_id, attempt_number, per_page, page} = request;
        assert.equal(attempt_number, 1);
        assert.equal(per_page, 100);
        assert.equal(page, 1);
        const recheck = run_id === 91 && cancelledCase && ++cancelledAttemptReads % 2 === 0;
        const jobs = structuredClone(await fixtureCIJobs(request));
        if (recheck && kind === "cancel-inventory-disagrees") jobs[1].conclusion = "failure";
        return {data: {jobs, total_count: jobs.length + (recheck && kind === "cancel-inventory-short" ? 1 : 0)}};
      },
      getWorkflow: async ({workflow_id}) => ({data: workflow_id === "ci.yml"
        ? {id: 8, path: ".github/workflows/ci.yml", name: "CI — Validation"}
        : {id: 7, path: runtimePath, name: source.name}}),
      getWorkflowRunAttempt: async ({run_id, attempt_number}) => {
        assert.equal(run_id, refresh.id);
        assert.equal(attempt_number, refresh.run_attempt);
        (shared.exactRefreshAttempts ??= []).push(run_id);
        return {data: {...refresh, run_started_at: refresh.created_at, updated_at: refresh.created_at}};
      },
      getWorkflowRun: async ({run_id}) => {
        (shared.nativeRunReads ??= []).push(run_id);
        if (run_id === refresh.id) return {data: kind === "visible-mismatched-refresh" ? source : refresh};
        if (run_id === refresh.id + 1 && kind === "visible-typed-failure") return {data: replacementRefresh()};
        if (cancelledCase && kind === "cancel-wake-newer-ci" && run_id === 92)
          return {data: {...ci, id: 92, status: "in_progress", conclusion: null}};
        if (metadataWake && run_id === 92) {
          wakeReads++;
          if (kind === "metadata-wake-missing" || kind === "metadata-wake-late-missing" && wakeReads >= 8) return {data: null};
          if (kind === "metadata-wake-unavailable" || kind === "metadata-wake-late-unavailable" && wakeReads >= 8) {
            throw new Error("wake unavailable");
          }
          return {data: {...newerMetadata,
            ...(kind === "metadata-wake-late-rerun" && wakeReads >= 8 ? {run_attempt: 2} : {}),
            ...(kind === "metadata-wake-late-path" && wakeReads >= 8 ? {path: qualified(validationPath)} : {})}};
        }
        if (metadataWake && run_id === 93) return {data: {...ci, id: 93, status: "in_progress", conclusion: null}};
        if (run_id === 91) metadataReads++;
        if (cancelledCase && run_id === 90) return {data: olderCi};
        if (cancelledCase && run_id === 91) return {data: {...newerCancelled,
          ...(kind === "cancel-rerun" && metadataReads > 1 ? {run_attempt: 2} : {}),
          ...(kind === "cancel-native-failure" ? {conclusion: "failure"} : {})}};
        if (run_id === 90 || run_id === 91) return {data: {...ci, id: run_id,
          ...((run_id === 91 && ["pending-newer", "late-ci-pending"].includes(kind) || run_id === 90 && kind === "ci-pending")
            ? {status: "in_progress", conclusion: null} : {}),
          ...(kind === "ci-rerun" || ["new-meta-rerun", "old-meta-rerun"].includes(kind) && run_id === 91 && metadataReads > 1 ? {run_attempt: 2} : {})}};
        sourceReads++;
        return {data: {...source, ...((kind === "stale-attempt" || kind === "late-rerun" && sourceReads > 1) ? {run_attempt: 2} : {})}};
      },
      listWorkflowRuns: async ({workflow_id, page, event: runEvent, created}) => {
        (shared.inventoryPages ??= []).push({workflow_id, page, event: runEvent, post: shared.posts});
        if (workflow_id === "ci.yml") ciInventoryReads++;
        let runs = workflow_id === "ci.yml" ? [{...ci, ...(kind === "ci-pending" ? {status: "in_progress", conclusion: null} : {})}]
          : shared.visible ? [refresh] : [];
        if (workflow_id === "ci.yml" && (["metadata-newer", "old-meta-rerun", "unclassified-newer", "pending-newer"].includes(kind) || kind.startsWith("new-meta"))) {
          runs = [{...ci, id: 91, ...(kind === "pending-newer" ? {status: "in_progress", conclusion: null} : {})}, ci];
          if (kind === "new-meta-only") runs = runs.slice(0, 1);
        }
        if (workflow_id === "ci.yml" && cancelledCase) runs = kind === "cancel-wake-not-inventory"
          ? [olderCi] : kind === "cancel-wake-newer-ci" ? [{...ci, id: 92, status: "in_progress", conclusion: null}, newerCancelled, olderCi] : [newerCancelled, olderCi];
        if (workflow_id === "ci.yml" && metadataWake) {
          runs = [newerMetadata, newerCancelled, olderCi];
          if (kind === "metadata-wake-only") runs = [newerMetadata];
          if (kind === "metadata-wake-absent" || kind === "metadata-wake-late-absent" && ciInventoryReads > 1) runs = [newerCancelled, olderCi];
          if (kind === "metadata-wake-newer-pending") runs.unshift({...ci, id: 93, status: "in_progress", conclusion: null});
        }
        if (workflow_id === "ci.yml" && ciInventoryReads > 1 && kind.startsWith("late-ci-")) {
          runs = kind === "late-ci-absent" ? [] : [{...ci, id: 91, ...(kind === "late-ci-pending" ? {status: "in_progress", conclusion: null} : {})}, ci];
        }
        if (workflow_id === "runtime-images.yml" && runEvent === "pull_request") {
          runs = ["newer-original", "cancel-wake-newer-original"].includes(kind)
            ? [{...source, id: 105, status: "in_progress"}, source] : kind === "cancel-wake-no-original" ? [] : [source];
        }
        if (workflow_id === "runtime-images.yml" && runEvent === "repository_dispatch") {
          refreshInventoryReads++;
          if (refreshInventoryReads === 2 && !shared.posts) {
            if (kind === "late-refresh") runs = [refresh];
            if (kind === "late-refresh-incomplete") return {data: {total_count: 1, workflow_runs: []}};
          }
        }
        if (workflow_id === "runtime-images.yml" && runEvent === "repository_dispatch" && shared.posts) {
          if (kind === "visible-typed-failure") {
            runs = [replacementRefresh()];
          }
          shared.observations = (shared.observations || 0) + 1;
          if ((kind === "post-read-transient" && shared.observations === 1) || kind === "post-read-timeout") {
            throw Object.assign(new Error("temporary post visibility error"), {status: 502});
          }
          if (kind === "post-read-forbidden") throw Object.assign(new Error("visibility forbidden"), {status: 403});
          if (kind === "post-read-incomplete") return {data: {total_count: 1, workflow_runs: []}};
          if (kind.startsWith("visibility-")) {
            (shared.visibilityPages ??= []).push(page);
            const drift = kind === "visibility-drift-timeout" || shared.observations <= 2;
            if (drift) {
              const noise = Array.from({length: 101}, (_, i) => ({...refresh, id: 1000 + i, display_title: "unrelated"}));
              const duplicate = kind.includes("duplicate");
              runs = page === 1 ? [refresh, ...noise.slice(0, 99)] : duplicate ? [refresh] : noise.slice(99);
              if (kind === "visibility-contradictory-duplicate" && page === 2) runs[0] = {...refresh, head_sha: "e".repeat(40)};
              if (kind === "visibility-malformed-provenance" && page === 2) runs[0] = {...refresh, workflow_id: 999};
              return {data: {total_count: page === 1 || duplicate ? 101 : kind === "visibility-malformed-total" ? "102" : 102,
                workflow_runs: runs}};
            }
          }
          if (kind === "ambiguous-same-second") runs = [refresh, {...refresh, id: refresh.id + 1}];
          if (kind === "ambiguous-visible" && clock - startClock >= 5000) {
            shared.visible = true;
            runs = [refresh];
          }
        }
        if (workflow_id === "runtime-images.yml" && runEvent === "repository_dispatch" && kind === "second-page") {
          runs = Array.from({length: 100}, (_, i) => ({...refresh, id: 1000 + i, display_title: "unrelated"})).concat(refresh);
        }
        if (created !== undefined) {
          const range = /^(.+)\.\.\*$/.exec(created);
          assert.ok(range, `expected an open-ended created range, got ${created}`);
          const floor = Date.parse(range[1]);
          assert(Number.isFinite(floor));
          runs = runs.filter(run => Date.parse(run.created_at) >= floor);
        }
        if (["at-cap", "below-cap"].includes(kind) && workflow_id === "ci.yml") {
          const count = kind === "at-cap" ? 1000 : 999;
          runs = [ci, ...Array.from({length: count - 1}, (_, i) => ({...ci, id: 1000 + i, display_title: "unrelated"}))];
        }
        return {data: {total_count: kind === "incomplete" ? 1001 : runs.length, workflow_runs: runs.slice((page - 1) * 100, page * 100)}};
      },
    },
    pulls: {get: async () => { tupleReads++; return {data: {state: "open",
      mergeable: kind === "merge-conflict" ? false : kind === "merge-unknown" || kind === "merge-drift" || kind === "merge-pending" && tupleReads === 1 ? null : true,
      merge_commit_sha: kind === "merge-moved" ? head : merge,
      head: {sha: kind === "head-moved" ? base : head, ref: "feature", repo: {full_name: repository}},
      base: {ref: kind === "base-ref-moved" && tupleReads > 1 ? "main" : "develop", sha: kind === "cached-base-stale" || kind === "merge-drift" && tupleReads > 1 ? head : base, repo: {full_name: repository}}}};}},
    git: {getRef: async ({ref}) => {
      if (ref.startsWith("tags/")) {
        assert.equal(ref, claimRef);
        (shared.claimReads ??= []).push(ref);
        return {data: {ref: `refs/${ref}`, object: {type: "tag", sha: kind === "visible-wrong-claim" ? head : claimTag}}};
      }
      return {data: {ref: `refs/${kind === "wrong-ref" ? "heads/main" : ref}`,
        object: {sha: kind === "ref-moved" || kind === "late-drift" && tupleReads > 1 ? head : base}}};
    }},
    repos: {
      getCommit: async () => ({data: {sha: merge, parents: kind === "parents-reversed" ? [{sha: head}, {sha: base}] : [{sha: base}, {sha: head}]}}),
      createDispatchEvent: async ({request, ...payload}) => {
        assert.equal(request.retries, 0);
        assert.ok(request.signal instanceof AbortSignal && !request.signal.aborted);
        assert.deepEqual(payload, {owner: "example", repo: "firemud", event_type: "pr-runtime-base-refresh-request",
          client_payload: {pr_number: "42", base_ref: "develop", base_sha: base, head_sha: head, merge_sha: merge}});
        shared.posts++;
        const createdTime = sameSecond ? Math.floor(clock / 1000) * 1000 : clock + 1000;
        shared.refreshCreatedAt = refresh.created_at = new Date(createdTime).toISOString();
        if (["ambiguous-post", "ambiguous-visible"].includes(kind)) throw new Error("unknown POST outcome");
        if (kind === "rejected-post") throw Object.assign(new Error("validation rejected"), {status: 422, response: {status: 422}});
        if (kind !== "invisible") shared.visible = true;
      },
    },
  }};
  async function fixtureCIJobs(request) {
    assert.equal(request.attempt_number, 1);
    if ((shared.posts || kind === "visible-pending-refresh") &&
        request.run_id === (kind === "visible-typed-failure" ? refresh.id + 1 : refresh.id)) {
      return [{id: 40, run_id: request.run_id, run_attempt: 1, head_sha: refresh.head_sha,
        name: "Derive Runtime Image Metadata", status: "completed", conclusion: "success", steps: [
          {name: `Runtime refresh claim generation 1 attempt 1 tag ${claimTag}`, status: "completed", conclusion: "success"},
        ]}];
    }
    if (request.run_id === refresh.id) {
      const marker = "Known canonical transition PLAY failure with successful authenticated cleanup";
      return [{id: 41, run_id: refresh.id, run_attempt: refresh.run_attempt, head_sha: refresh.head_sha,
        name: "PR Full-Stack Smoke (runtime-required=true)", workflow_name: refresh.name, status: "completed",
        conclusion: "failure", started_at: refresh.created_at, completed_at: refresh.created_at,
        steps: [{name: marker, status: "completed", conclusion: kind === "visible-typed-failure" ? "skipped" : "success"}]}];
    }
    if (metadataWake && request.run_id === 92) {
      const expression = "github.event_name == 'pull_request' && github.event.action == 'edited' && github.event.changes.base.ref == null && 'PR Metadata Edit (Validation Gate)' || 'Validation Gate'";
      const gate = {id: 32, run_id: 92, run_attempt: 1, head_sha: head,
        name: kind === "metadata-wake-expression" ? expression : kind === "metadata-wake-wrapped" ? "${{ " + expression + " }}" : "PR Metadata Edit (Validation Gate)",
        workflow_name: "CI — Validation", status: "completed", conclusion: "skipped",
        check_run_url: `https://api.github.com/repos/${repository}/check-runs/32`};
      if (kind === "metadata-wake-job-attempt") gate.run_attempt = 2;
      if (kind === "metadata-wake-job-run") gate.run_id = 91;
      if (kind === "metadata-wake-job-head") gate.head_sha = base;
      if (kind === "metadata-wake-job-url") gate.check_run_url = "https://api.github.com/repos/foreign/repo/check-runs/32";
      if (kind === "metadata-wake-job-success") gate.conclusion = "success";
      if (kind === "metadata-wake-job-pending") gate.status = "in_progress";
      if (kind === "metadata-wake-plain-success") return [];
      if (kind === "metadata-wake-mixed") return [gate, {...gate, id: 33, name: "Validation Gate"}];
      if (kind.startsWith("metadata-wake-preservation") || kind === "metadata-wake-substantive-success") {
        Object.assign(gate, {name: "Validation Gate", conclusion: "success", steps: [
          {name: "Preserve successful required gate on metadata-only edit", status: "completed",
            conclusion: kind === "metadata-wake-substantive-success" ? "skipped" : kind === "metadata-wake-preservation-failed" ? "failure" : "success"},
          {name: "Enforce validation success", status: "completed",
            conclusion: kind === "metadata-wake-substantive-success" ? "success" : "skipped"},
        ]});
        if (kind === "metadata-wake-preservation-duplicate") gate.steps.push({...gate.steps[0]});
      }
      return [gate];
    }
    if ((kind.startsWith("new-meta") || kind === "late-ci-new-metadata") && request.run_id === 91) {
      const expression = "github.event_name == 'pull_request' && github.event.action == 'edited' && github.event.changes.base.ref == null && 'PR Metadata Edit (Validation Gate)' || 'Validation Gate'";
      const job = {id: 31, run_id: 91, run_attempt: 1, head_sha: head,
        name: kind === "new-meta-expression" ? expression : kind === "new-meta-wrapped" ? "${{ " + expression + " }}" : "PR Metadata Edit (Validation Gate)",
        workflow_name: "CI — Validation", status: "completed", conclusion: "skipped",
        check_run_url: `https://api.github.com/repos/${repository}/check-runs/31`};
      if (kind === "new-meta-wrong-attempt") job.run_attempt = 2;
      if (kind === "new-meta-wrong-head") job.head_sha = base;
      if (kind === "new-meta-wrong-url") job.check_run_url = "https://api.github.com/repos/foreign/repo/check-runs/31";
      if (kind === "new-meta-pending") job.status = "in_progress";
      if (kind === "new-meta-success") job.conclusion = "success";
      if (kind === "new-meta-unknown") job.name = "unknown " + expression;
      if (kind === "new-meta-open-wrapper") job.name = "${{ " + expression;
      if (kind === "new-meta-close-wrapper") job.name = expression + " }}";
      if (kind === "new-meta-duplicate") return [job, {...job, id: 32}];
      if (kind === "new-meta-mixed") return [job, {...job, id: 32, name: "Validation Gate"}];
      return [job];
    }
    if (cancelledCase) {
      const newer = request.run_id === 91;
      const result = newer ? "cancelled" : olderCi.conclusion;
      const step = {name: "Enforce validation success", status: "completed",
        conclusion: newer ? kind === "cancel-enforced" ? "failure" : "skipped" : result,
        ...(kind === "cancel-missing-time" ? {} : {started_at: kind === "cancel-started" ? "2026-11-18T00:01:00Z" : null})};
      const gate = {id: 30, run_id: request.run_id, run_attempt: 1, head_sha: head, name: "Validation Gate",
        workflow_name: "CI — Validation", status: "completed",
        conclusion: newer && kind === "cancel-gate-failed" ? "failure" : result,
        check_run_url: `https://api.github.com/repos/${repository}/check-runs/30`,
        steps: [{name: "Preserve successful required gate on metadata-only edit", status: "completed", conclusion: "skipped"},
          ...(newer && kind === "cancel-missing-step" ? [] : [step])]};
      if (!newer) return [gate];
      if (kind === "cancel-upstream-malformed") return [gate, null];
      const upstream = {...gate, id: kind === "cancel-upstream-duplicate" ? gate.id : 31,
        name: "Build and Test (account-service / 3)",
        run_attempt: kind === "cancel-upstream-wrong-attempt" ? 2 : 1,
        check_run_url: `https://api.github.com/repos/${repository}/check-runs/31`,
        conclusion: ({
          "metadata-wake-masked-failure": "failure",
          "cancel-upstream-failure": "failure", "cancel-upstream-timeout": "timed_out",
          "cancel-upstream-action": "action_required", "cancel-upstream-startup": "startup_failure",
          "cancel-upstream-in-flight": "cancelled",
        })[kind] ?? "success",
        steps: kind === "cancel-upstream-step-failed"
          ? [{name: "Run tests", status: "completed", conclusion: "failure"}]
          : kind === "cancel-upstream-in-flight"
            ? [{name: "Run tests", status: "completed", conclusion: "cancelled", started_at: "2026-11-18T00:01:00Z"}]
            : [{name: "Run tests", status: "completed", conclusion: "success"}]};
      if (kind === "cancel-metadata-upstream-failure") return [
        {...gate, name: "PR Metadata Edit (Validation Gate)", conclusion: "skipped", steps: []},
        {...upstream, conclusion: "failure"},
      ];
      return kind === "cancel-gate-only" ? [gate] : [gate, upstream];
    }
    const metadata = kind === "metadata" || ["metadata-newer", "old-meta-rerun", "late-ci-old-metadata"].includes(kind) && request.run_id === 91;
    return [{id: 30, run_id: request.run_id, run_attempt: 1, head_sha: head, name: "Validation Gate",
      workflow_name: "CI — Validation", status: "completed", check_run_url: `https://api.github.com/repos/${repository}/check-runs/30`,
      steps: ["unclassified-newer", "late-ci-unknown"].includes(kind) && request.run_id === 91 ? [] : [
        {name: "Preserve successful required gate on metadata-only edit", status: "completed", conclusion: metadata ? "success" : "skipped"},
        {name: "Enforce validation success", status: "completed", conclusion: metadata ? "skipped" : "failure"}]}];
  }
  await execute(github, {repo: {owner: "example", repo: "firemud"}, eventName: "workflow_run",
    payload: {workflow_run: event, repository: {full_name: repository, default_branch: "develop"}}},
    {info: () => {}, warning: message => { (shared.warnings ??= []).push(message); },
      setFailed: message => { shared.failure = message; }},
    class extends Date {
      constructor(...args) { super(...(args.length ? args : [clock])); }
      static now() { return clock; }
    }, (callback, delay) => {clock += delay; callback();}, require);
  if (kind === "merge-unknown") assert.equal(tupleReads, 6, "unresolved mergeability retries are bounded");
  if (kind === "merge-pending") assert.equal(tupleReads, 3, "one convergence retry plus final current tuple fence");
  return shared.posts;
}
(async () => {
  await exactRerunChronology();
  const valid = {visible: false, posts: 0};
  assert.equal(await run("valid", valid), 1);
  assert.equal(valid.failure, undefined, "a completed exact handoff must not report workflow failure");
  assert.equal(valid.claimReads.length, 1, "a visible receiver must prove the same-base claim");
  const wrongClaim = {visible: false, posts: 0};
  await assert.rejects(run("visible-wrong-claim", wrongClaim), /accepted but visibility is unknown/);
  assert.equal(wrongClaim.posts, 1);
  assert.equal(wrongClaim.claimReads.length, 24);
  const sameSecondHandoff = {visible: false, posts: 0};
  assert.equal(await run("same-second", sameSecondHandoff), 1);
  assert.equal(sameSecondHandoff.observations, 1, "a unique new exact run is visible in the POST's own timestamp second");
  const ambiguousSameSecond = {visible: false, posts: 0};
  await assert.rejects(run("ambiguous-same-second", ambiguousSameSecond), /Multiple new exact typed producers are visible/);
  assert.equal(ambiguousSameSecond.posts, 1, "ambiguous visibility must never repeat the POST");
  assert.equal(await run("cancel-before-enforcement"), 1);
  for (const kind of ["cancel-gate-only", "cancel-inventory-short", "cancel-inventory-disagrees"]) {
    assert.equal(await run("wake-" + kind), 0, "incomplete cancellation proof cannot reveal older CI: " + kind);
  }
  assert.equal(await run("qualified-runtime"), 1);
  assert.equal(await run("wake-cancel-qualified"), 1);
  assert.equal(await run("malformed-callback-path"), 0);
  assert.equal(await run("late-refresh"), 0, "a trusted late replacement suppresses dispatch");
  const lateIncomplete = {visible: false, posts: 0};
  await assert.rejects(run("late-refresh-incomplete", lateIncomplete), /inventory is incomplete/);
  assert.equal(lateIncomplete.posts, 0, "unverifiable final inventory cannot authorize a POST");
  const delayedWake = {visible: false, posts: 0};
  assert.equal(await run("pending-newer", delayedWake), 0, "original completion cannot ignore pending CI");
  assert.ok(delayedWake.nativeRunReads.includes(91), "read the newer pending CI before refusing the POST");
  assert.equal(await run("wake-cancel-before-enforcement", delayedWake), 1, "exact cancelled CI wake restores liveness");
  assert.equal(await run("wake-cancel-before-enforcement", delayedWake), 1, "replayed wake does not redispatch");
  for (const kind of ["native", "qualified", "expression", "wrapped", "preservation"]) {
    assert.equal(await run("wake-metadata-wake-" + kind), 1, "exact positive metadata wake reveals older substantive success: " + kind);
  }
  assert.equal(await run("wake-metadata-wake-native", delayedWake), 1, "metadata wake cannot redispatch an already visible refresh");
  for (const kind of ["wrong-workflow", "wrong-attempt", "stale-head", "foreign", "fork", "malformed-path",
    "late-rerun", "late-path", "missing", "late-missing", "only", "absent", "late-absent", "newer-pending", "older-failed", "masked-failure",
    "job-attempt", "job-run", "job-head", "job-url", "job-success", "job-pending", "plain-success", "mixed",
    "preservation-failed", "preservation-duplicate", "substantive-success"]) {
    const state = {visible: false, posts: 0};
    assert.equal(await run("wake-metadata-wake-" + kind, state), 0, "metadata wake fails closed: " + kind);
    if (kind === "newer-pending") assert.ok(state.nativeRunReads.includes(93));
  }
  for (const kind of ["unavailable", "late-unavailable"]) {
    const state = {visible: false, posts: 0};
    await assert.rejects(run("wake-metadata-wake-" + kind, state), /wake unavailable/);
    assert.equal(state.posts, 0);
  }
  for (const scenario of ["cancel-wake-wrong-id", "cancel-wake-stale-head", "cancel-wake-fork",
    "cancel-wake-nonterminal", "cancel-rerun", "cancel-upstream-step-failed", "cancel-older-failed",
    "cancel-wake-not-inventory", "cancel-wake-newer-ci", "cancel-wake-newer-original", "cancel-wake-no-original"]) {
    const state = {visible: false, posts: 0};
    assert.equal(await run("wake-" + scenario, state), 0, scenario);
    if (scenario === "cancel-wake-newer-ci") assert.ok(state.nativeRunReads.includes(92));
  }
  for (const scenario of ["cancel-older-failed", "cancel-native-failure", "cancel-enforced",
      "cancel-missing-time", "cancel-started", "cancel-rerun", "cancel-gate-failed", "cancel-missing-step",
      "cancel-upstream-failure", "cancel-upstream-timeout", "cancel-upstream-action", "cancel-upstream-startup",
      "cancel-upstream-step-failed", "cancel-upstream-in-flight", "cancel-upstream-duplicate",
      "cancel-upstream-wrong-attempt", "cancel-upstream-malformed", "cancel-metadata-upstream-failure"]) {
    assert.equal(await run(scenario), 0, scenario);
  }
  assert.equal(await run("metadata-newer"), 1, "proven metadata completion cannot hide substantive CI");
  for (const scenario of ["new-meta", "new-meta-expression", "new-meta-wrapped"]) {
    assert.equal(await run(scenario), 1, scenario);
  }
  for (const scenario of ["new-meta-only", "new-meta-wrong-attempt", "new-meta-wrong-head", "new-meta-wrong-url",
    "new-meta-pending", "new-meta-success", "new-meta-unknown", "new-meta-duplicate", "new-meta-mixed", "new-meta-rerun",
    "old-meta-rerun", "new-meta-open-wrapper", "new-meta-close-wrapper"]) {
    assert.equal(await run(scenario), 0, scenario);
  }
  for (const scenario of ["late-ci-pending", "late-ci-substantive", "late-ci-unknown", "late-ci-absent"]) {
    const state = {visible: false, posts: 0};
    assert.equal(await run(scenario, state), 0, "newer exact CI owns recovery: " + scenario);
    if (scenario === "late-ci-pending") assert.ok(state.nativeRunReads.includes(91));
  }
  for (const scenario of ["late-ci-old-metadata", "late-ci-new-metadata"]) {
    assert.equal(await run(scenario), 1, "proven newer metadata must not hide selected substantive CI: " + scenario);
  }
  assert.equal(await run("cached-base-stale"), 1, "live ref and ordered parents override cached PR base SHA");
  for (const scenario of ["head-moved", "merge-moved", "ref-moved", "wrong-ref", "parents-reversed", "base-ref-moved"]) {
    assert.equal(await run(scenario), 0, scenario);
  }
  assert.equal(await run("merge-pending"), 1, "mergeability may converge without tuple changes");
  for (const scenario of ["typed-callback", "nested-callback", "fork", "success", "stale-attempt", "late-rerun", "ci-rerun", "ci-pending", "metadata", "late-drift", "second-page", "newer-original", "unclassified-newer", "pending-newer", "merge-unknown", "merge-conflict", "merge-drift"]) {
    assert.equal(await run(scenario), 0, scenario);
  }
  for (const scenario of ["incomplete", "at-cap"]) {
    const state = {visible: false, posts: 0};
    await assert.rejects(run(scenario, state));
    assert.equal(state.posts, 0, "incomplete inventory cannot authorize a POST");
    if (scenario === "at-cap") assert.deepEqual(state.inventoryPages.filter(call => call.workflow_id === "ci.yml").map(call => call.page), [1],
      "a coherent 1,000-row inventory is refused on page one, not because its page is short");
  }
  const belowCap = {visible: false, posts: 0};
  assert.equal(await run("below-cap", belowCap), 1);
  assert.deepEqual(belowCap.inventoryPages.filter(call => call.workflow_id === "ci.yml").map(call => call.page),
    [...Array.from({length: 10}, (_, i) => i + 1), ...Array.from({length: 10}, (_, i) => i + 1)],
    "the comparable 999-row inventory must paginate completely on both selections");
  for (const scenario of ["visibility-total-drift", "visibility-duplicate-drift"]) {
    const state = {visible: false, posts: 0};
    assert.equal(await run(scenario, state), 1);
    assert.deepEqual(state.visibilityPages, [1, 2, 1], "discard all pages and restart visibility at page one");
    assert.equal(state.posts, 1);
  }
  for (const [scenario, reason] of [
    ["visibility-contradictory-duplicate", /contradictory duplicate/],
    ["visibility-malformed-provenance", /conflicting native provenance/],
    ["visibility-malformed-total", /inventory is incomplete/],
  ]) {
    const state = {visible: false, posts: 0};
    await assert.rejects(run(scenario, state), reason);
    assert.deepEqual(state.visibilityPages, [1, 2], "malformed evidence must not restart visibility");
    assert.equal(state.posts, 1);
  }
  const drifting = {visible: false, posts: 0};
  await assert.rejects(run("visibility-drift-timeout", drifting), /accepted but visibility is unknown/);
  assert.equal(drifting.posts, 1);
  assert.deepEqual(drifting.visibilityPages, Array.from({length: 48}, (_, i) => i % 2 + 1),
    "persistent drift retains the existing 120-second budget and lock, not a fresh deadline");
  const readTransient = {visible: false, posts: 0};
  assert.equal(await run("post-read-transient", readTransient), 1);
  assert.equal(readTransient.observations, 2);
  assert.equal(readTransient.warnings.length, 1);
  for (const [scenario, reason, observations] of [
    ["post-read-timeout", /accepted but visibility is unknown/, 24],
    ["post-read-forbidden", /visibility forbidden/, 1],
    ["post-read-incomplete", /inventory is incomplete/, 1],
  ]) {
    const state = {visible: false, posts: 0};
    await assert.rejects(run(scenario, state), reason);
    assert.equal(state.posts, 1, "only the inventory read may retry");
    assert.equal(state.observations, observations, scenario);
  }
  const rejectedPost = {visible: false, posts: 0};
  await assert.rejects(run("rejected-post", rejectedPost), /validation rejected/);
  assert.equal(rejectedPost.posts, 1);
  assert.equal(rejectedPost.observations, undefined, "a documented rejection must not hold the mutex for observation");
  const acceptedInvisible = {visible: false, posts: 0};
  await assert.rejects(run("invisible", acceptedInvisible), /accepted but visibility is unknown/);
  assert.equal(acceptedInvisible.posts, 1);
  assert.equal(acceptedInvisible.observations, 24, "accepted invisible POST holds the lock for the existing bounded observation");
  const ambiguousInvisible = {visible: false, posts: 0};
  await assert.rejects(run("ambiguous-post", ambiguousInvisible), /attempted but visibility is unknown/);
  assert.equal(ambiguousInvisible.posts, 1);
  assert.equal(ambiguousInvisible.observations, 24, "ambiguous invisible POST holds lock for the existing bounded observation");
  const ambiguousVisible = {visible: false, posts: 0};
  assert.equal(await run("ambiguous-visible", ambiguousVisible), 1);
  assert.equal(ambiguousVisible.observations, 2, "observe an exact late handoff after losing the POST response");
  assert.equal(ambiguousVisible.failure, undefined);
  assert.match(ambiguousVisible.warnings[0], /response is unknown; no retry issued/);
  await run("valid", ambiguousVisible);
  assert.equal(ambiguousVisible.posts, 1, "the next serialized callback sees the exact handoff and does not retry");
  // Under the shared job mutex, a CI-first visible refresh suppresses completion recovery.
  assert.equal(await run("valid", {visible: true, posts: 0}), 0);
  // The dispatch here requests trusted admission. The claim remains the actual send authority.
  for (const [scenario, posts, nativeReads, exactReads] of [
    ["visible-pending-refresh", 0, true, false],
    ["visible-mismatched-refresh", 0, true, false],
    ["valid", 0, true, true],
    ["visible-typed-failure", 1, true, true],
  ]) {
    const state = {visible: true, posts: 0};
    assert.equal(await run(scenario, state), posts, scenario);
    assert.equal(state.nativeRunReads.includes(110), nativeReads, scenario);
    assert.equal(Boolean(state.exactRefreshAttempts?.includes(110)), exactReads, scenario);
  }
  console.log("Failed original runtime reconciliation contracts passed (offline serialized model, not GitHub delivery proof).");
})().catch(error => {console.error(error); process.exitCode = 1;});
NODE

# The dispatcher must use the same whole-inventory visibility restart, never a POST retry.
node - "$smoke_clock_fixture.reconcile.dispatcher" <<'NODE'
const assert = require("node:assert/strict"), fs = require("node:fs");
const execute = new Function("github", "context", "core", "Date", "setTimeout", "require",
  `return (async () => {${fs.readFileSync(process.argv[2], "utf8")}\n})()`);
async function dispatch(kind) {
  const repository = "example/firemud", base = "b".repeat(40), head = "a".repeat(40), merge = "c".repeat(40);
  const title = `Build Runtime Images secure-pr-artifact pr-42 base-${base} head-${head} merge-${merge} mode-required`;
  const pr = {number: 42, state: "open", mergeable: true, mergeable_state: "clean", merge_commit_sha: merge,
    base: {ref: "develop", sha: base, repo: {full_name: repository}},
    head: {ref: "feature", sha: head, repo: {full_name: repository}},
    user: {login: "renovate[bot]"}, labels: [], changed_files: 1}; // No independent preview POST in this model.
  const start = Date.parse("2026-11-18T00:00:00Z");
  let now = start, posts = 0, observations = 0, preflightJobReads = 0;
  const pages = [], events = [], claimReads = [], failures = [], warnings = [], infos = [], dispatchRequests = [];
  const claimTag = "f".repeat(40);
  const claimRef = `tags/firemud-runtime-refresh-intent/v1/pr-42/${merge}/${require("node:crypto")
    .createHash("sha256").update("develop", "utf8").digest("hex")}/g1`;
  const refresh = {id: 110, workflow_id: 7, run_attempt: 1, event: "repository_dispatch",
    display_title: title, name: "Build Runtime Images", path: ".github/workflows/runtime-images.yml",
    repository: {full_name: repository}, head_repository: {full_name: repository}, head_branch: "develop",
    head_sha: "d".repeat(40), created_at: new Date(start).toISOString(), status: "queued", conclusion: null};
  const completedRefresh = {...refresh, status: "completed", conclusion: "success",
    run_started_at: refresh.created_at, updated_at: new Date(start + 10_000).toISOString()};
  const earlierGainsClaim = ["earlier-gains-claim", "earlier-completes-with-claim"].includes(kind);
  const native = {...refresh, id: 109, event: "pull_request", head_branch: "feature", head_sha: head};
  const noise = Array.from({length: 101}, (_, i) => ({...refresh, id: 1000 + i, display_title: "unrelated"}));
  const github = {rest: {
    actions: {
      getWorkflow: async () => ({data: {id: 7, path: ".github/workflows/runtime-images.yml", name: "Build Runtime Images"}}),
      getWorkflowRun: async ({run_id}) => {
        assert.equal(run_id, refresh.id);
        return {data: posts && kind === "earlier-completes-with-claim" ? completedRefresh : refresh};
      },
      getWorkflowRunAttempt: async ({run_id, attempt_number}) => {
        assert.deepEqual([run_id, attempt_number], [refresh.id, 1]);
        return {data: completedRefresh};
      },
      listJobsForWorkflowRunAttempt: async ({run_id, attempt_number, per_page, page}) => {
        assert.deepEqual([run_id, attempt_number, per_page, page], [refresh.id, 1, 100, 1]);
        const claimAttempt = kind === "wrong-claim-attempt" ? 2 : 1;
        const marker = {name: `Runtime refresh claim generation 1 attempt ${claimAttempt} tag ${claimTag}`,
          status: "completed", conclusion: "success"};
        if (!posts) preflightJobReads++;
        const steps = !posts && earlierGainsClaim ? [] : [marker];
        const jobs = [{
          id: 301, name: "Derive Runtime Image Metadata", run_id, run_attempt: attempt_number,
          head_sha: refresh.head_sha, status: "completed", conclusion: "success",
          steps,
        }];
        if (posts && kind === "earlier-completes-with-claim") jobs.push({
          ...jobs[0], id: 302, workflow_name: refresh.name, name: "PR Full-Stack Smoke (runtime-required=true)",
          started_at: refresh.created_at, completed_at: completedRefresh.updated_at,
          steps: ["Known canonical transition PLAY failure with successful authenticated cleanup",
            "Run credential-free full-stack smoke", "Stop smoke stack",
            "Require successful runtime smoke and authenticated cleanup"]
            .map((name, index) => ({name, status: "completed", conclusion: index === 0 ? "skipped" : "success"})),
        });
        return {data: {total_count: jobs.length, jobs}};
      },
      listWorkflowRuns: async ({page, event}) => {
        events.push(event);
        if (event === "pull_request") {
          return {data: kind === "native-only" ? {total_count: 1, workflow_runs: [native]}
            : {total_count: 0, workflow_runs: []}};
        }
        if (!posts && kind !== "preflight-drift") {
          return {data: (kind === "existing-typed" || earlierGainsClaim) ? {total_count: 1, workflow_runs: [refresh]}
            : {total_count: 0, workflow_runs: []}};
        }
        if (posts) observations++;
        pages.push(page);
        if (kind === "native-only") return {data: {total_count: 0, workflow_runs: []}};
        if ((["wrong-claim-attempt", "wrong-claim-ref"].includes(kind) || earlierGainsClaim)) {
          return {data: {total_count: 1, workflow_runs: [refresh]}};
        }
        const drift = kind === "preflight-drift" || kind === "persistent-drift" || observations <= 2;
        if (!drift) return {data: {total_count: 1, workflow_runs: [refresh]}};
        const duplicate = kind.includes("duplicate");
        let rows = page === 1 ? [refresh, ...noise.slice(0, 99)] : duplicate ? [refresh] : noise.slice(99);
        if (kind === "contradictory-duplicate" && page === 2) rows = [{...refresh, head_sha: "e".repeat(40)}];
        if (kind === "malformed-provenance" && page === 2) rows[0] = {...refresh, workflow_id: 999};
        if (kind === "same-page-duplicate" && page === 1) rows[1] = refresh;
        return {data: {total_count: page === 1 || duplicate ? 101 : kind === "malformed-total" ? "102" : 102,
          workflow_runs: rows}};
      },
    },
    pulls: {
      list: async ({state, base: baseBranch, per_page, page, request}) => {
        assert.deepEqual([state, baseBranch, per_page, page], ["open", "develop", 100, 1]);
        assert.ok(request.signal instanceof AbortSignal);
        return {data: [pr]};
      },
      listFiles: async ({pull_number, per_page, page, request}) => {
        assert.deepEqual([pull_number, per_page, page], [42, 100, 1]);
        assert.ok(request.signal instanceof AbortSignal);
        return {data: [{filename: "services/example/build.gradle.kts"}]};
      },
      get: async () => ({data: pr}),
    },
    git: {getRef: async ({ref}) => {
      if (ref === "heads/develop") return {data: {ref: "refs/heads/develop", object: {sha: base}}};
      assert.equal(ref, claimRef, "runtime visibility qualifies a claim for the selected base ref");
      claimReads.push(ref);
      if (kind === "wrong-claim-ref") throw Object.assign(new Error("claim ref absent for develop"), {status: 404});
      return {data: {ref: `refs/${claimRef}`, object: {type: "tag", sha: claimTag}}};
    }},
    repos: {
      getCommit: async () => ({data: {sha: merge, parents: [{sha: base}, {sha: head}]}}),
      createDispatchEvent: async ({event_type, client_payload, request}) => {
        dispatchRequests.push({event_type, client_payload, retries: request.retries});
        posts++;
      },
    },
  }};
  await execute(github, {repo: {owner: "example", repo: "firemud"}, payload: {
    repository: {full_name: repository, default_branch: "develop"},
    workflow_run: {event: "push", head_branch: "develop", head_sha: base, updated_at: new Date(start).toISOString()},
  }}, {info: text => infos.push(text), warning: text => warnings.push(text), setFailed: text => failures.push(text)},
  class extends Date {
    constructor(...args) { super(...(args.length ? args : [now])); }
    static now() { return now; }
  }, (callback, delay) => { now += delay; callback(); }, require);
  for (const request of dispatchRequests) {
    assert.deepEqual(request, {event_type: "pr-runtime-base-refresh-request", retries: 0,
      client_payload: {pr_number: "42", base_ref: "develop", base_sha: base,
        head_sha: head, merge_sha: merge, require_typed_proof: true}}, kind);
  }
  return {posts, pages, events, claimReads, preflightJobReads, failures, warnings, infos, elapsed: now - start};
}
(async () => {
  for (const kind of ["total-drift", "duplicate-drift"]) {
    const result = await dispatch(kind);
    assert.equal(result.posts, 1);
    assert.deepEqual(result.pages, [1, 2, 1], "restart the actual dispatcher inventory from page one");
    assert.deepEqual(result.failures, []);
    assert.equal(result.elapsed, 5000);
    assert.equal(result.claimReads.length, 1);
  }
  const existingTyped = await dispatch("existing-typed");
  assert.equal(existingTyped.posts, 0, "an active exact typed producer with the same-base-ref claim suppresses duplicate fan-out");
  assert.equal(existingTyped.claimReads.length, 1);
  assert.deepEqual(existingTyped.failures, []);
  const boundEarlier = await dispatch("earlier-gains-claim");
  assert.equal(boundEarlier.posts, 1);
  assert.equal(boundEarlier.preflightJobReads, 2, "the same typed attempt had no bound claim in either preflight");
  assert.equal(boundEarlier.claimReads.length, 1);
  assert.deepEqual(boundEarlier.failures, []);
  assert(boundEarlier.infos.some(message => /^Existing exact typed runtime producer 110\/1 is active/.test(message)),
    "same-base claim readback recognizes existing active work without attributing it to this POST");
  const completedEarlier = await dispatch("earlier-completes-with-claim");
  assert.equal(completedEarlier.posts, 1);
  assert.deepEqual(completedEarlier.failures, []);
  assert(completedEarlier.infos.some(message => message.includes("producer 110/1 is reusable")),
    "same earlier attempt remains reusable after a proven completion");
  for (const kind of ["native-only", "wrong-claim-attempt", "wrong-claim-ref"]) {
    const result = await dispatch(kind);
    assert.equal(result.posts, 1, "unqualified producers cannot suppress or cause a repeat POST");
    assert.deepEqual([...new Set(result.events)], ["repository_dispatch", "pull_request"]);
    assert.equal(result.elapsed, 120000);
    assert.equal(result.failures.length, 1);
    assert.match(result.failures[0], /visibility is unknown/);
    assert.equal(result.claimReads.length, kind === "wrong-claim-ref" ? 24 : 0);
  }
  for (const [kind, reason, pages] of [
    ["contradictory-duplicate", /contradictory duplicate/, [1, 2]],
    ["malformed-provenance", /untrusted native workflow identity/, [1, 2]],
    ["malformed-total", /inventory is malformed/, [1, 2]],
    ["same-page-duplicate", /duplicate or invalid run IDs/, [1]],
  ]) {
    const result = await dispatch(kind);
    assert.equal(result.posts, 1);
    assert.deepEqual(result.pages, pages, "malformed visibility evidence is terminal");
    assert.equal(result.failures.length, 1);
    assert.match(result.failures[0], reason);
    assert.equal(result.elapsed, 0, "no retry or early successful lock release on malformed evidence");
  }
  const persistent = await dispatch("persistent-drift");
  assert.equal(persistent.posts, 1);
  assert.equal(persistent.elapsed, 120000, "drift cannot renew the observation deadline or release the lock early");
  assert.equal(persistent.failures.length, 1);
  assert.match(persistent.failures[0], /visibility is unknown/);
  assert.deepEqual(persistent.pages, Array.from({length: 48}, (_, i) => i % 2 + 1));
  const preflight = await dispatch("preflight-drift");
  assert.equal(preflight.posts, 0, "pre-POST inventory drift remains fail closed, not retryable");
  assert.deepEqual(preflight.pages, [1, 2]);
  assert.equal(preflight.failures.length, 1);
  assert.match(preflight.failures[0], /inventory shifted/);
  console.log("Runtime dispatcher visibility drift contracts passed (offline model only).");
})().catch(error => {console.error(error); process.exitCode = 1;});
NODE
