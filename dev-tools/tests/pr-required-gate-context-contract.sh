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
  if [[ "$workflow" == runtime-images.yml ]]; then
    # The runtime title appends the built merge and a mode the publisher matches
    # (mode-required for substantive PRs and refreshes, mode-metadata for edits).
    expected_run_name="run-name: ${workflow_name} \${{ (github.event_name == 'pull_request' || github.event_name == 'repository_dispatch') && format('pr-{0} base-{1} head-{2} merge-{3} mode-{4}', github.event_name == 'pull_request' && github.event.pull_request.number || github.event.client_payload.pr_number, github.event_name == 'pull_request' && github.event.pull_request.base.sha || github.event.client_payload.base_sha, github.event_name == 'pull_request' && github.event.pull_request.head.sha || github.event.client_payload.head_sha, github.event_name == 'pull_request' && github.sha || github.event.client_payload.merge_sha, github.event_name == 'pull_request' && ((github.event.action == 'edited' && github.event.changes.base.ref == null) || (github.event.action == 'labeled' && !(((github.event.label.name == 'preview:priority' && !(github.event.pull_request.base.ref == 'main' || github.event.pull_request.base.ref == 'develop')) || (github.event.label.name == 'run-smoke' && github.event.pull_request.base.ref == 'develop')) && github.event.pull_request.head.repo.full_name == github.repository && github.event.pull_request.base.repo.full_name == github.repository))) && 'metadata' || 'required') || github.event_name == 'workflow_run' && github.event.workflow_run.event == 'push' && github.event.workflow_run.conclusion == 'success' && format('trusted-branch branch-{0} sha-{1}', github.event.workflow_run.head_branch, github.event.workflow_run.head_sha) || github.event_name == 'workflow_run' && format('base-refresh-only branch-{0} sha-{1} ci-{2}', github.event.workflow_run.head_branch, github.event.workflow_run.head_sha, github.event.workflow_run.conclusion) || github.ref_name }}"
  fi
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
  if [[ "$workflow" != "runtime-images.yml" ]] && ! grep -Fxq "    name: $gate" <<<"$gate_block"; then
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
  if [[ "$workflow" == "runtime-images.yml" ]]; then
    # shellcheck disable=SC2016 # Assert literal smoke classification output syntax.
    expected_preserve_condition="        if: \${{ steps.smoke_gate_context.outputs.required == 'false' }}"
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
  if [[ "$workflow" == "license-scan.yml" ]]; then
    grep -Fxq '          ref: refs/heads/develop' <<<"$checkout_block" || {
      echo "$workflow $gate must load reporting code from protected develop" >&2
      exit 1
    }
  else
    # shellcheck disable=SC2016 # Assert literal trusted pull request base expression.
    grep -Fq '          ref: ${{ github.event.pull_request.base.sha }}' <<<"$checkout_block" || {
      echo "$workflow $gate must load the shared action from the trusted pull request base SHA" >&2
      exit 1
    }
  fi
  # shellcheck disable=SC2016 # Assert literal polling syntax is absent from gate callers.
  if grep -Fq 'gh api' <<<"$gate_block" ||
    grep -Eq 'for[[:space:]]+(attempt|poll_attempt|retry_attempt)[[:space:]]+in|while[[:space:]]+.*(attempt|poll|retry)' <<<"$gate_block"; then
    echo "$workflow must delegate required-gate polling to the shared action" >&2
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
    "runtime-images.yml": "Detect Smoke-Relevant Changes",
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
  if [[ "$workflow" == "ci.yml" || "$workflow" == "security.yml" || "$workflow" == "runtime-images.yml" ]]; then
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
  # runtime-images never cancels: superseded comparisons skip smoke instead.
  # Only PR runs cancel within their namespace; push runs always finish.
  if ! grep -Fq "  cancel-in-progress: \${{ github.event_name == 'pull_request' }}" "$path" && [[ "$workflow" != runtime-images.yml ]]; then
    echo "$workflow must cancel superseded PR runs only within its metadata/required concurrency namespace and never cancel a push run" >&2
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
runtime-images.yml|smoke-gate|Smoke Gate|Build Runtime Images|runtime-images.yml|.github/workflows/runtime-images.yml
codeql.yml|codeql-gate|CodeQL Gate|CodeQL Analysis|codeql.yml|.github/workflows/codeql.yml
EOF

python3 - "$ROOT_DIR" <<'PY'
import ast
import io
import os
from pathlib import Path
import re
import subprocess
import sys
import tokenize

import yaml

if not __debug__:
    raise SystemExit("Required-gate assertions must run with Python optimization disabled")

root = Path(sys.argv[1])
META = "github.event_name == 'pull_request' && github.event.action == 'edited' && github.event.changes.base.ref == null"
SUBSTANTIVE = "(github.event_name != 'pull_request' || github.event.action != 'edited' || github.event.changes.base.ref != null)"
PR_SUBSTANTIVE = "(github.event.action != 'edited' || github.event.changes.base.ref != null)"
gates = {
    # workflow: (workflow name, gate job, gate name, change job name, result step, PR-only, run-scoped metadata group)
    "ci.yml": ("CI — Validation", "validation-gate", "Validation Gate", "Detect CI-Relevant Changes", "Enforce validation success", False, True),
    "security.yml": ("Security Gate", "security-gate", "Security Gate", "Detect Security-Relevant Changes", "Enforce security success", False, True),
    "license-scan.yml": ("License Gate", "license-gate", "License Gate", "Detect License-Relevant Changes", "Verify ORT results", False, False),
    "runtime-images.yml": ("Build Runtime Images", "smoke-gate", "Smoke Gate", "Detect Smoke-Relevant Changes", "Classify smoke gate execution", True, True),
    "codeql.yml": ("CodeQL Analysis", "codeql-gate", "CodeQL Gate", "Detect CodeQL-Relevant Changes", "Enforce successful CodeQL analysis", True, False),
}


def translate_actions(body, values):
    tokens = re.compile(
        r"""(?P<single>'(?:''|[^'])*')|(?P<double>"(?:\\.|[^"\\])*")|"""
        + r"(?P<context>(?<![\w.])(?:" + "|".join(map(re.escape, values)) + r")(?![\w.]))"
        + r"|(?P<operator>&&|\|\|)|(?P<keyword>\b(?:null|true|false)\b)|(?P<identifier>[A-Za-z_][A-Za-z0-9_]*)"
    )
    translations = {"&&": " and ", "||": " or ", "null": "None", "true": "True", "false": "False"}

    def translate(token):
        value = token[0]
        if token.lastgroup == "single":
            return repr(value[1:-1].replace("''", "'"))
        if token.lastgroup == "double":
            raise ValueError("Actions expression string literals must be single-quoted")
        if token.lastgroup == "context":
            return values[value]
        if token.lastgroup == "identifier":
            if value == "format":
                return value
            raise ValueError(f"Unsupported Actions expression token: {value}")
        return translations[value]

    translated = tokens.sub(translate, body)
    previous = None
    for token in tokenize.generate_tokens(io.StringIO(translated.strip()).readline):
        if token.type in (tokenize.NEWLINE, tokenize.NL):
            continue
        if token.type == tokenize.COMMENT:
            raise ValueError("Actions expressions do not allow comments")
        if token.type == tokenize.STRING and previous == tokenize.STRING:
            raise ValueError("Actions expression does not allow adjacent string literals")
        previous = token.type
    return translated


def evaluate(expression, action, base_ref, event="pull_request"):
    """Evaluate the narrow boolean gate expressions used here."""
    body = expression.strip()
    if body.startswith("${{") and body.endswith("}}"):
        body = body[3:-2].strip()
    values = {
        "github.event.changes.base.ref": repr(base_ref),
        "github.event.action": repr(action),
        "github.event_name": repr(event),
        "always()": "True",
    }
    return bool(evaluate_selector(ast.parse(translate_actions(body, values).strip(), mode="eval").body))


def push_branch_matches(push_config, branch):
    if not isinstance(push_config, dict):
        raise ValueError("Unsupported push trigger shape")
    if "branches-ignore" in push_config:
        raise ValueError("Unsupported push branch exclusion syntax")
    if "paths" in push_config or "paths-ignore" in push_config:
        raise ValueError("Protected push triggers must not filter paths")
    branches = push_config.get("branches")
    if branches is None:
        return "tags" not in push_config and "tags-ignore" not in push_config
    if not isinstance(branches, list) or any(not isinstance(pattern, str) for pattern in branches):
        raise ValueError("Unsupported push branch filter shape")
    for pattern in branches:
        if any(character in pattern for character in "!?[]+") or "**" in pattern:
            raise ValueError(f"Unsupported push branch glob syntax: {pattern!r}")
    for pattern in branches:
        expression = "^" + re.escape(pattern).replace(r"\*", "[^/]*") + "$"
        if re.fullmatch(expression, branch):
            return True
    return False


assert push_branch_matches({"branches": ["main", "release/*"]}, "main")
assert push_branch_matches({}, "main")
assert not push_branch_matches({"tags": ["release-*"]}, "main")
assert not push_branch_matches({"tags-ignore": ["next-*"]}, "develop")
assert push_branch_matches({"branches": ["main", "release/*"]}, "release/2026")
assert not push_branch_matches({"branches": ["main", "release/*"]}, "release/2026/hotfix")
for unsupported_filter in (
    {"branches": ["!main"]}, {"branches": ["release/**"]},
    {"branches": ["feature/?"]}, {"branches": ["release/[0-9]"]},
    {"branches": ["m+ain", "develop"]},
    {"branches-ignore": ["main"]},
    {"branches": ["main"], "paths": ["README.md"]},
    {"branches": ["main"], "paths-ignore": ["**"]},
):
    try:
        push_branch_matches(unsupported_filter, "main")
    except ValueError:
        pass
    else:
        raise AssertionError(f"accepted unsupported push branch filter: {unsupported_filter!r}")



def actions_scalar_text(value):
    if value is None:
        return ""
    if type(value) is bool:
        return "true" if value else "false"
    if type(value) is int and abs(value) > 2**53 - 1:
        raise ValueError("Actions integer formatting exceeds the supported precision")
    return str(value)


def literal_format(pattern, *args):
    if type(pattern) is not str:
        raise ValueError("Concurrency format requires a literal string")
    parts = []
    cursor = 0
    for match in re.finditer(r"\{([0-9]+)\}", pattern):
        literal = pattern[cursor:match.start()]
        if "{" in literal or "}" in literal:
            raise ValueError("Unsupported concurrency format placeholder")
        index = int(match[1])
        if index >= len(args):
            raise ValueError("Concurrency format placeholder out of range")
        parts.extend((literal, actions_scalar_text(args[index])))
        cursor = match.end()
    tail = pattern[cursor:]
    if "{" in tail or "}" in tail:
        raise ValueError("Unsupported concurrency format placeholder")
    return "".join((*parts, tail))


def selector_equal(left, right):
    # GitHub Actions compares like kinds directly and coerces unlike kinds
    # to numbers. Object values compare only with values of the same kind.
    if type(left) is type(right):
        if isinstance(left, str):
            if left == right:
                return True
            # The harness also uses the known Unicode display name for Validation.
            # Its em dash has no case variants.
            if not left.replace("—", "").isascii() or not right.replace("—", "").isascii():
                raise ValueError("Unsupported non-ASCII Actions string comparison")
            return left.lower() == right.lower()
        if type(left) is int:
            return float(left) == float(right)
        return left == right
    if type(left) not in (str, bool, int, float, type(None)) or \
            type(right) not in (str, bool, int, float, type(None)):
        return False

    def to_number(value):
        if value is None:
            return 0
        if type(value) in (bool, int, float):
            return float(value)
        if type(value) is str:
            number = value.strip()
            if not number:
                return 0
            if re.fullmatch(r"[+-]?(?:[0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[eE][+-]?[0-9]+)?", number):
                return float(number)
            if number.startswith(("0x", "0o")) or number.lstrip("+-").casefold() == "infinity":
                raise ValueError("Unsupported concurrency numeric string")
            return float("nan")
        raise ValueError("Unsupported concurrency comparison operand")

    return to_number(left) == to_number(right)


assert selector_equal("DeVeLoP", "develop")
try:
    selector_equal("straße", "strasse")
except ValueError:
    pass
else:
    raise AssertionError("non-ASCII Actions equality must not use Python folding")


def validate_selector(node):
    if isinstance(node, ast.Constant) and type(node.value) in (str, int, bool, type(None)):
        return
    if isinstance(node, ast.Dict):
        children = [*node.keys, *node.values]
    elif isinstance(node, ast.BoolOp) and isinstance(node.op, (ast.And, ast.Or)):
        children = node.values
    elif (isinstance(node, ast.Compare) and len(node.ops) == 1
          and isinstance(node.ops[0], (ast.Eq, ast.NotEq))):
        children = [node.left, *node.comparators]
    elif (isinstance(node, ast.Call) and isinstance(node.func, ast.Name)
          and node.func.id == "format" and not node.keywords and node.args
          and isinstance(node.args[0], ast.Constant) and isinstance(node.args[0].value, str)):
        children = node.args
    else:
        raise ValueError("Unsupported concurrency selector")
    for child in children:
        validate_selector(child)


def evaluate_selector(node):
    validate_selector(node)
    return interpret_selector(node)


def interpret_selector(node):
    if isinstance(node, ast.Constant) and type(node.value) in (str, int, bool, type(None)):
        return node.value
    if isinstance(node, ast.Dict):
        return {interpret_selector(key): interpret_selector(value) for key, value in zip(node.keys, node.values)}
    if isinstance(node, ast.BoolOp) and isinstance(node.op, (ast.And, ast.Or)):
        # GitHub's boolean operators return operands and short-circuit.
        value = interpret_selector(node.values[0])
        for operand in node.values[1:]:
            if bool(value) == isinstance(node.op, ast.Or):
                return value
            value = interpret_selector(operand)
        return value
    if (isinstance(node, ast.Compare) and len(node.ops) == 1
            and isinstance(node.ops[0], (ast.Eq, ast.NotEq))):
        left = interpret_selector(node.left)
        right = interpret_selector(node.comparators[0])
        return selector_equal(left, right) == isinstance(node.ops[0], ast.Eq)
    if (isinstance(node, ast.Call) and isinstance(node.func, ast.Name)
            and node.func.id == "format" and not node.keywords and node.args
            and isinstance(node.args[0], ast.Constant)):
        return literal_format(*(interpret_selector(arg) for arg in node.args))
    raise ValueError("Unsupported concurrency selector")


for expression, expected in (
    ("'Develop' == 'develop'", True),
    ("'Develop' != 'develop'", False),
    ("12 == '12'", True),
    ("9007199254740993 != '9007199254740993'", False),
    ("9007199254740993 == 9007199254740992", True),
    ("12 != ' 1.2e1 '", False),
    ("False == 0", True),
    ("None == 0", True),
    ("1 == 'one'", False),
    ("1 == '01'", True),
    ("2 == '+002.0'", True),
    ("0 == '   '", True),
):
    assert interpret_selector(ast.parse(expression, mode="eval").body) is expected

assert not evaluate(SUBSTANTIVE + " && github.event.action != 'SYNCHRONIZE'", "synchronize", None)
try:
    evaluate('github.event.action == "synchronize"', "synchronize", None)
except ValueError as error:
    assert "single-quoted" in str(error)
else:
    raise AssertionError("double-quoted Actions literal was accepted")



assert literal_format("metadata-{0}", 123) == "metadata-123"
assert literal_format("{0}", 2**53 - 1) == str(2**53 - 1)
for value in (2**53, -(2**53)):
    try:
        literal_format("{0}", value)
    except ValueError as error:
        assert "precision" in str(error)
    else:
        raise AssertionError("Actions formatting accepted an integer outside the supported precision")
for forbidden in ("{name}", "{0.attr}", "{0[0]}", "{0:04}", "{0!r}", "{{0}}", "{1}"):
    try:
        literal_format(forbidden, 123)
    except ValueError:
        pass
    else:
        raise AssertionError(f"Accepted unsupported concurrency format: {forbidden}")


for expression in ("true || unsupported()", "false && unsupported()",
                   SUBSTANTIVE + " and true", "false or true", "True", "None", "not false",
                   "0xffffffff != '-1'", "1_000 == 1000", "true # 0"):
    try:
        evaluate(expression, "edited", None)
    except ValueError:
        pass
    else:
        raise AssertionError(f"Unsupported Actions expression was accepted: {expression}")
assert evaluate("github.event.changes.base.ref == null", "edited", None)
assert not evaluate("'null' == 'None'", "edited", None)
assert evaluate("'it''s' == 'IT''S'", "edited", None)
assert evaluate("'head#0' == 'HEAD#0'", "edited", None)
try:
    evaluate("true && 'run' 'me'", "edited", None)
except ValueError:
    pass
else:
    raise AssertionError("Actions expressions cannot concatenate adjacent literals")
assert evaluate("'room!=hall||garden' == 'room!=hall||garden'", "edited", None)
assert not evaluate("'room!=hall' == 'room != hall'", "edited", None)


def effective_group(group, action, base_ref, workflow_name="Required Gate", *,
                    pr_number=42, push_branch=None, run_id="123", base_sha="a" * 40, head_sha="b" * 40,
                    base_branch="develop", run_attempt="1"):
    values = {
        "github.event.changes.base.ref": repr(base_ref),
        "github.event.pull_request.number": repr("") if push_branch else repr(pr_number),
        "github.event.pull_request.base.sha": repr("" if push_branch else base_sha),
        "github.event.pull_request.head.sha": repr("" if push_branch else head_sha),
        "github.event.pull_request.base.ref": repr("" if push_branch else base_branch),
        "github.run_attempt": repr(run_attempt),
        "github.event.action": repr(action),
        "github.event_name": repr("push" if push_branch else "pull_request"),
        "github.workflow": repr(workflow_name),
        "github.run_id": repr(run_id),
        "github.ref": repr(f"refs/heads/{push_branch}" if push_branch else f"refs/pull/{pr_number}/merge"),
    }
    # Build Runtime Images also keys typed refreshes and CI callbacks; those
    # contexts are empty for pull_request and push events.
    for context_name in (
        "github.sha", "github.event.client_payload.pr_number", "github.event.client_payload.base_sha",
        "github.event.client_payload.head_sha", "github.event.client_payload.merge_sha",
        "github.event.workflow_run.event", "github.event.workflow_run.id", "github.event.workflow_run.run_attempt",
        "github.event.workflow_run.conclusion", "github.event.workflow_run.head_branch",
        "github.event.workflow_run.head_sha",
    ):
        values.setdefault(context_name, repr(""))

    def render(match):
        body = translate_actions(match[1].strip(), values)
        tree = ast.parse(body, mode="eval")
        return actions_scalar_text(evaluate_selector(tree.body))
    return re.sub(r"\$\{\{(.*?)\}\}", render, group, flags=re.DOTALL)


assert effective_group("${{ 'null' == 'None' && 'failed' || 'ok' }}", None, None) == "ok"
assert effective_group("${{ 'true && false' }}", None, None) == "true && false"
assert effective_group("${{ 'github.ref' }}", None, None) == "github.ref"
assert effective_group("${{ 'it''s null' }}", None, None) == "it's null"
assert effective_group("${{ true && 'a||b' == 'a or b' }}", None, None) == "false"

assert effective_group("${{ format('gate{0}{1}{2}', null, true, false) }}", None, None) == "gatetruefalse"
assert effective_group("${{ null }}-${{ true }}-${{ false }}", None, None) == "-true-false"
assert effective_group("${{\n  github.run_id }}-required", None, None, run_id="456") == "456-required"


def concurrency_group_collisions(rendered_groups):
    owners = {}
    collisions = []
    for workflow, owner, group in rendered_groups:
        key = group.casefold()
        prior = owners.get(key)
        if prior is not None and prior[:2] != (workflow, owner):
            collisions.append((prior, (workflow, owner, group)))
        else:
            owners[key] = (workflow, owner, group)
    return collisions


def can_reuse_required_name(name, required_names):
    if not name:
        return False
    # These current matrix templates have fixed delimiters that can never
    # render any required context. Do not assume arbitrary dynamics are safe.
    matrix_prefixes = (
        "Build and Test (${{ matrix.module }} / ${{ matrix.partition }})",
        "Build and Test (account-service / ${{ matrix.partition }})",
        "Build and Test (game-session-service / ${{ matrix.partition }})",
        "Build and Test (world-management-service / ${{ matrix.partition }})",
        "CodeQL Analysis (${{ matrix.language }})",
    )
    if name in matrix_prefixes and all(
        not gate.startswith(("Build and Test (", "CodeQL Analysis (")) for gate in required_names
    ):
        return False
    # A rendered name starts with its literal text before the first
    # expression, so it cannot equal a required context without that prefix.
    literal = name.split("${{", 1)[0]
    if "${{" in name and literal and not any(gate.startswith(literal) for gate in required_names):
        return False
    dynamic = re.fullmatch(r"\$\{\{(.*?)\}\}", name)
    if not dynamic:
        return "${{" in name or name in required_names
    body = dynamic[1].strip()
    # Limit dynamic names to the existing exact metadata ternary shape or a
    # constant literal; other shapes need an explicitly reviewed model.
    if re.fullmatch(r"'[^']*'", body):
        return body[1:-1] in required_names
    summary = re.fullmatch(
        re.escape("github.event.action == 'edited' && github.event.changes.base.ref == null")
        + r" && '([^']*)' \|\| '([^']*)'",
        body,
    )
    return not summary or any(option in required_names for option in summary.groups())


assert can_reuse_required_name("${{ 'CodeQL Gate' }}", {"CodeQL Gate"})
assert not can_reuse_required_name("${{ 'Auxiliary Report' }}", {"CodeQL Gate"})
assert can_reuse_required_name("${{ matrix.language }}", {"CodeQL Gate"})
assert not can_reuse_required_name("CodeQL Analysis (${{ matrix.language }})", {"CodeQL Gate"})


def isolates_metadata_group(group, run_scoped, workflow_name, *, pr_number=42):
    metadata_groups = [
        effective_group(group, "edited", None, workflow_name, pr_number=pr_number, run_id=run_id)
        for run_id in ("123", "456")
    ]
    expected_suffixes = ("-metadata-123", "-metadata-456") if run_scoped else ("-metadata", "-metadata")
    substantive = [
        effective_group(group, action, base_ref, workflow_name, pr_number=pr_number, run_id=run_id)
        for action, base_ref in (
            ("edited", {"from": "main", "to": "develop"}), ("opened", None), ("synchronize", None), ("reopened", None),
        )
        for run_id in ("123", "456")
    ]
    if len({name.casefold() for name in substantive}) != 1:
        return False
    distinct_metadata_groups = metadata_groups[0].casefold() != metadata_groups[1].casefold()
    if distinct_metadata_groups != run_scoped:
        return False
    return all(
        name.endswith(suffix) for name, suffix in zip(metadata_groups, expected_suffixes)
    ) and all(name.endswith("-required") for name in substantive)


def excludes_metadata(expression):
    body = expression.strip()
    if body.startswith("${{") and body.endswith("}}"):
        body = body[3:-2].strip()
    if body == SUBSTANTIVE[1:-1] or body == PR_SUBSTANTIVE[1:-1]:
        return True
    # Only a required top-level conjunction can enforce the exclusion.
    # Parenthesized additional conditions may contain OR without bypassing it.
    depth = 0
    quoted = False
    start = 0
    terms = []
    index = 0
    while index < len(body):
        char = body[index]
        if char == "'":
            if quoted and index + 1 < len(body) and body[index + 1] == "'":
                index += 2
                continue
            quoted = not quoted
        elif not quoted:
            if char == "(":
                depth += 1
            elif char == ")":
                depth -= 1
                if depth < 0:
                    return False
            elif depth == 0 and body[index:index + 2] == "||":
                return False
            elif depth == 0 and body[index:index + 2] == "&&":
                terms.append(body[start:index].strip())
                start = index + 2
                index += 1
        index += 1
    terms.append(body[start:].strip())
    return not quoted and depth == 0 and any(term in (SUBSTANTIVE, PR_SUBSTANTIVE) for term in terms)


assert excludes_metadata("${{ " + SUBSTANTIVE + " && needs.changes.result == 'success' }}")
assert excludes_metadata("${{ always() && " + PR_SUBSTANTIVE + " && (true || false) }}")
assert not excludes_metadata("${{ github.event_name == 'pull_request' || github.event.action != 'edited' || github.event.changes.base.ref != null }}")
assert not excludes_metadata("${{ " + SUBSTANTIVE + " || always() }}")
assert not excludes_metadata("${{ (" + SUBSTANTIVE + " || always()) }}")

for workflow, (workflow_name, gate_job, gate_name, change_job, result_step, pr_only, run_scoped) in gates.items():
    path = root / ".github/workflows" / workflow
    text = path.read_text(encoding="utf-8")
    data = yaml.load(text, Loader=yaml.BaseLoader)
    if data.get("name") != workflow_name:
        raise SystemExit(f"{workflow} must keep workflow name {workflow_name!r}")
    pr_trigger = data["on"]["pull_request"]
    expected_pr_types = {"opened", "synchronize", "reopened", "edited"}
    if workflow == "runtime-images.yml":
        expected_pr_types.add("labeled")
    if not isinstance(pr_trigger, dict) or set(pr_trigger) != {"types"} or set(pr_trigger["types"]) != expected_pr_types:
        raise SystemExit(f"{workflow} must trigger on all supported PR comparisons, including base retargets")
    expected_title = (
        f"{workflow_name} ${{{{ github.event_name == 'pull_request' && format('pr-{{0}} base-{{1}} head-{{2}}', "
        "github.event.pull_request.number, github.event.pull_request.base.sha, github.event.pull_request.head.sha) || github.ref_name }}"
    )
    if workflow == "runtime-images.yml":
        # Pinned in full by the run-name check above; here only the mode switch.
        title_matches = "{4}', github.event_name == 'pull_request' && github.event.pull_request.number || github.event.client_payload.pr_number, github.event_name == 'pull_request' && github.event.pull_request.base.sha || github.event.client_payload.base_sha, github.event_name == 'pull_request' && github.event.pull_request.head.sha || github.event.client_payload.head_sha, github.event_name == 'pull_request' && github.sha || github.event.client_payload.merge_sha, github.event_name == 'pull_request' && ((github.event.action == 'edited' && github.event.changes.base.ref == null) || (github.event.action == 'labeled' && !(((github.event.label.name == 'preview:priority' && !(github.event.pull_request.base.ref == 'main' || github.event.pull_request.base.ref == 'develop')) || (github.event.label.name == 'run-smoke' && github.event.pull_request.base.ref == 'develop')) && github.event.pull_request.head.repo.full_name == github.repository && github.event.pull_request.base.repo.full_name == github.repository))) && 'metadata' || 'required')" in str(data.get("run-name", ""))
    else:
        title_matches = data.get("run-name") == expected_title
    if not title_matches:
        raise SystemExit(f"{workflow} must publish its canonical pull-request run title")
    if data["jobs"]["changes"].get("name") != change_job:
        raise SystemExit(f"{workflow} change detection job must stay {change_job!r}")

    gate = data["jobs"][gate_job]
    expected_gate_name = "${{ github.run_attempt == '1' && needs.changes.result == 'success' && needs.image-meta.result == 'success' && needs.image-meta.outputs.smoke_owner != '' && 'Smoke duplicate follower' || needs.changes.outputs.run_smoke_full == 'held' && 'Smoke waiting for review close' || ((github.event.action != 'labeled' && github.event.pull_request.base.ref == 'main') || (github.event.pull_request.base.ref == 'develop' && needs.changes.result != 'skipped')) && 'Smoke Gate' || 'Optional stacked Smoke' }}" if workflow == "runtime-images.yml" else gate_name
    if gate.get("name") != expected_gate_name:
        raise SystemExit(f"{workflow} {gate_name} must retain its required context for metadata edits")
    expected_if = "${{ always() && github.event_name == 'pull_request' }}" if pr_only else "${{ always() }}"
    if gate.get("if") != expected_if or not evaluate(gate["if"], "edited", None):
        raise SystemExit(f"{workflow} {gate_name} must evaluate the preservation path on title/body edits")
    retarget_change = {"from": "main", "to": "develop"}
    for action, base_ref in (("edited", retarget_change), ("opened", None), ("synchronize", None), ("reopened", None)):
        if not evaluate(gate["if"], action, base_ref):
            raise SystemExit(f"{workflow} {gate_name} must run for {action} (base change={base_ref})")
    if not pr_only and not evaluate(gate["if"], None, None, event="push"):
        raise SystemExit(f"{workflow} {gate_name} must still run on push")
    needs = gate.get("needs")
    needs = needs if isinstance(needs, list) else [needs]
    if "changes" not in needs:
        raise SystemExit(f"{workflow} {gate_name} must depend on change detection")
    if workflow == "codeql.yml" and "analyze" not in needs:
        raise SystemExit(f"{workflow} {gate_name} must depend directly on analyze")
    result_steps = [step for step in gate.get("steps", []) if step.get("name") == result_step]
    if len(result_steps) != 1 or result_steps[0].get("env", {}).get("CHANGES_RESULT") != "${{ needs.changes.result }}":
        raise SystemExit(f"{workflow} {gate_name} must enforce through one {result_step!r} step reading CHANGES_RESULT")
    if result_steps[0].get("continue-on-error", "false") != "false":
        raise SystemExit(f"{workflow} {gate_name} result step cannot ignore failures")
    if workflow == "runtime-images.yml":
        if result_steps[0].get("if") != "${{ steps.smoke_follower.outcome == 'skipped' && !(github.event.action == 'labeled' && needs.changes.result == 'skipped') && (!(github.event.action == 'edited' && github.event.changes.base.ref == null) || github.event.pull_request.base.ref == 'main') }}" or result_steps[0]["env"].get("SMOKE_GATE_REQUIRED") != (
            "${{ github.event.action != 'edited' || github.event.changes.base.ref != null }}"
        ):
            raise SystemExit("Smoke classification must distinguish metadata edits from substantive proof")
    else:
        condition = result_steps[0].get("if", "")
        if not condition or evaluate(condition, "edited", None):
            raise SystemExit(f"{workflow} {gate_name} substantive enforcement must skip metadata edits")
        for action, base_ref in (("edited", retarget_change), ("opened", None), ("synchronize", None), ("reopened", None)):
            if not evaluate(condition, action, base_ref):
                raise SystemExit(f"{workflow} {gate_name} must enforce failure for {action}")
        if not pr_only and not evaluate(condition, None, None, event="push"):
            raise SystemExit(f"{workflow} {gate_name} must enforce failure on push")
    if workflow == "ci.yml":
        step = result_steps[0]
        if step["env"].get("HELM_TRANSACTION_PROOF") != "${{ needs.helm-transaction-proof.result }}":
            raise SystemExit("Validation enforcement must use the Helm transaction proof result")
        # A gate can read only the results of its direct dependencies.
        if "helm-transaction-proof" not in data["jobs"][gate_job].get("needs", []):
            raise SystemExit("Validation Gate must depend directly on the Helm transaction proof")
        successful_results = {name: "success" for name, binding in step["env"].items()
                              if binding.endswith(".result }}")}
        validation_inputs = dict.fromkeys((
            "DOCS_CHANGED", "FRONTEND_CHANGED", "PYTHON_CHANGED", "DESIGN_DOCS_CHANGED",
            "VALIDATION_PYTHON_CHANGED", "POSTGRES_RUNTIME_PROOF_CHANGED", "OTHER_MODULES_AFFECTED",
            "ACCOUNT_MODULE_AFFECTED", "GAME_SESSION_MODULE_AFFECTED", "WORLD_MODULE_AFFECTED",
            "QUICK_CHECKS",
        ), "true")
        validation_inputs["LIGHTWEIGHT_ONLY"] = "false"
        for changes, helm_proof, diagnostic in (
            ("success", "success", None),
            ("failure", "success", "Change detection did not succeed: failure"),
            ("success", "failure", "Helm Transaction Proof => failure"),
        ):
            outcome = subprocess.run(["bash", "-e", "-c", step["run"]], check=False, capture_output=True,
                                     env={**os.environ, **successful_results, **validation_inputs,
                                          "CHANGES_RESULT": changes, "HELM_TRANSACTION_PROOF": helm_proof}, text=True)
            if diagnostic is None and outcome.returncode != 0:
                raise SystemExit(f"Validation enforcement rejected successful dependencies: {outcome.stderr}")
            if diagnostic is not None and (
                outcome.returncode != 1 or diagnostic not in outcome.stdout + outcome.stderr
            ):
                raise SystemExit(f"Validation enforcement did not fail for {diagnostic}")
    if workflow == "codeql.yml":
        detector_condition = data["jobs"]["changes"].get("if", "")
        for action, base_ref in (("edited", retarget_change), ("opened", None), ("synchronize", None), ("reopened", None)):
            if not detector_condition or not evaluate(detector_condition, action, base_ref):
                raise SystemExit(f"CodeQL detector must run for {action} (base change={base_ref})")
        # Protected pushes rely on the same detector to start analysis.
        if not evaluate(detector_condition, None, None, event="push"):
            raise SystemExit("CodeQL detector must run on protected pushes")
        step = result_steps[0]
        if step["env"].get("SHOULD_RUN") != "${{ needs.changes.outputs.should_run }}" or \
           step["env"].get("ANALYZE_RESULT") != "${{ needs.analyze.result }}":
            raise SystemExit("CodeQL enforcement must use actual detector and analyzer results")
        for changes, should_run, analyze, success in (
            ("success", "true", "failure", False),
            ("success", "true", "success", True),
            ("success", "false", "skipped", True),
            ("failure", "false", "skipped", False),
            ("success", "", "skipped", False),
        ):
            outcome = subprocess.run(["bash", "-e", "-c", step["run"]], check=False, capture_output=True,
                                     env={**os.environ, "CHANGES_RESULT": changes,
                                          "SHOULD_RUN": should_run, "ANALYZE_RESULT": analyze})
            if (outcome.returncode == 0) != success:
                raise SystemExit(f"CodeQL enforcement returned {outcome.returncode} for {changes}/{should_run}/{analyze}")

    # Every other job also stays idle for metadata-only edits, and none of
    # them may hold a required gate name.
    for job_id, job in data["jobs"].items():
        if job_id == gate_job:
            continue
        if can_reuse_required_name(job.get("name", job_id), {name for _, _, name, *_ in gates.values()}):
            raise SystemExit(f"{workflow} job {job_id} has a possible required gate name collision")
        condition = job.get("if", "")
        if workflow == "runtime-images.yml" and (
            "github.event_name == 'pull_request'" not in condition or
            "github.event_name != 'pull_request'" in condition or
            PR_SUBSTANTIVE[1:-1] in condition
        ):
            # Runtime jobs serve several events; a pull_request path must carry the guard.
            continue
        if not excludes_metadata(condition):
            raise SystemExit(f"{workflow} job {job_id} can run for a metadata-only edit")

    # Metadata runs never cancel or replace the substantive run.
    concurrency = data["concurrency"]
    group = concurrency["group"]
    suffix = "format('metadata-{0}', github.run_id) || 'required'" if run_scoped else "&& 'metadata' || 'required'"
    if "github.event.pull_request.number" not in group or META.split(" && ", 1)[1] not in group or suffix not in group:
        raise SystemExit(f"{workflow} concurrency group must keep metadata runs out of the PR's required namespace")
    for pr_number in (42, 43, 44):
        if workflow == "runtime-images.yml":
            # Every PR run has its own workflow group; metadata runs stay out of the required namespace.
            metadata = effective_group(group, "edited", None, workflow_name, pr_number=pr_number)
            substantive = effective_group(group, "synchronize", None, workflow_name, pr_number=pr_number)
            if not (metadata.endswith("-metadata-123") and substantive.endswith("-required") and metadata != substantive):
                raise SystemExit(f"{workflow} PR {pr_number} effective metadata and substantive groups must differ")
            continue
        if not isolates_metadata_group(group, run_scoped, workflow_name, pr_number=pr_number):
            raise SystemExit(f"{workflow} PR {pr_number} effective metadata and substantive groups must differ")
    # The old substring guard would accept this expression despite its bypass.
    bypassed = group.replace(META, "true && 'required' || " + META, 1)
    assert bypassed != group and META in bypassed and suffix in bypassed
    assert effective_group(bypassed, "edited", None, workflow_name) == effective_group(
        bypassed, "edited", {"from": "main", "to": "develop"}, workflow_name
    ), workflow
    assert effective_group(bypassed, "edited", None, workflow_name).endswith("-required"), workflow
    assert not isolates_metadata_group(bypassed, run_scoped, workflow_name), workflow
    collided = group.replace(META, f"github.event.action == 'synchronize' || {META}", 1)
    assert collided != group and not isolates_metadata_group(collided, run_scoped, workflow_name), workflow
    per_run = "${{ github.run_id }}-" + group
    assert not isolates_metadata_group(per_run, run_scoped, workflow_name), workflow
    if workflow == "ci.yml":
        split_opened = (
            "${{ github.workflow == 'CI — Validation' && github.event.action == 'opened' && 'opened-' || '' }}"
            + group
        )
        assert isolates_metadata_group(split_opened, run_scoped, "Required Gate")
        assert not isolates_metadata_group(split_opened, run_scoped, workflow_name), workflow
    # Build Runtime Images queues (queue: max) and so never cancels at workflow level;
    # its PR build jobs cancel the older PR build instead.
    # The others cancel only an obsolete PR run, so nothing cancels a push run (12 Dec 2026).
    expected_cancel = "false" if workflow == "runtime-images.yml" else "${{ github.event_name == 'pull_request' }}"
    if concurrency.get("cancel-in-progress") != expected_cancel:
        raise SystemExit(f"{workflow} must cancel obsolete PR runs within each namespace and never cancel a push run")

rendered_groups = []
workflow_data = {}
for workflow, (workflow_name, *_rest) in gates.items():
    data = yaml.load((root / ".github/workflows" / workflow).read_text(encoding="utf-8"), Loader=yaml.BaseLoader)
    workflow_data[workflow] = data
    group = data["concurrency"]["group"]
    if data.get("name") != workflow_name:
        raise SystemExit(f"{workflow} actual name must match its required-gate contract")
    run_scoped = gates[workflow][-1]
    for pr_number in (42, 43, 44):
        for run_id in ("123", "456"):
            metadata_owner = ("metadata", pr_number, run_id) if run_scoped else ("metadata", pr_number)
            rendered_groups.append((
                workflow, metadata_owner,
                effective_group(group, "edited", None, workflow_name, pr_number=pr_number, run_id=run_id),
            ))
    if workflow != "runtime-images.yml":
        # Model a late old-base event arriving after the same-head retarget.
        # GitHub cancels or replaces pending work by group, not event order, so
        # the old base branch must not share the retargeted comparison's group.
        # Newer heads and base moves on the same branch share it and cancel.
        current = effective_group(group, "edited", "develop", workflow_name, base_sha="a" * 40, run_id="420")
        late_old_base = effective_group(group, "synchronize", None, workflow_name, base_sha="c" * 40,
                                        base_branch="feature/parent", run_id="421")
        newer_head = effective_group(group, "synchronize", None, workflow_name, head_sha="d" * 40, run_id="422")
        moved_base = effective_group(group, "synchronize", None, workflow_name, base_sha="e" * 40, run_id="423")
        duplicate = effective_group(group, "reopened", None, workflow_name, run_id="424")
        assert current.casefold() != late_old_base.casefold(), workflow
        assert len({key.casefold() for key in (current, newer_head, moved_base, duplicate)}) == 1, workflow
        # A re-run keeps its original (older) head, so it must never join and
        # cancel the current head's group; separate re-runs stay separate too.
        reruns = [effective_group(group, "synchronize", None, workflow_name, run_id=run_id, run_attempt="2")
                  for run_id in ("427", "428")]
        assert len({key.casefold() for key in (current, *reruns)}) == 3, workflow
        for incomplete in ({"base_branch": None}, {"base_branch": ""}, {"pr_number": 0}):
            first, second = (effective_group(group, "synchronize", None, workflow_name, run_id=run_id, **incomplete)
                             for run_id in ("425", "426"))
            assert len({key.casefold() for key in (current, first, second)}) == 3, (workflow, incomplete)
    pr_group_owners = {}
    for action, base_ref in (("opened", None), ("synchronize", None), ("reopened", None),
                             ("edited", {"from": "main", "to": "develop"})):
        for pr_number in (42, 43, 44):
            rendered = effective_group(group, action, base_ref, workflow_name, pr_number=pr_number)
            prior_pr = pr_group_owners.setdefault(rendered.casefold(), pr_number)
            if prior_pr != pr_number:
                raise SystemExit(f"{workflow} PRs {prior_pr} and {pr_number} share concurrency group {rendered!r}")
            rendered_groups.append((workflow, ("pr", pr_number), rendered))

required_push_branches = {
    "ci.yml": ("main", "develop"),
    "codeql.yml": ("main",),
    "security.yml": ("main", "develop"),
    "license-scan.yml": ("main", "develop"),
}
for workflow, branches in required_push_branches.items():
    triggers = workflow_data[workflow]["on"]
    for branch in branches:
        if "push" not in triggers or not push_branch_matches(triggers["push"] or {}, branch):
            raise SystemExit(f"{workflow} must admit protected push branch {branch}")

for branch in ("main", "develop"):
    for workflow, data in workflow_data.items():
        if "push" not in data["on"]:
            continue
        if not push_branch_matches(data["on"]["push"] or {}, branch):
            continue
        groups = [
            effective_group(data["concurrency"]["group"], None, None, data["name"],
                            push_branch=branch, run_id=run_id)
            for run_id in ("123", "456")
        ]
        assert groups[0].casefold() == groups[1].casefold(), (workflow, branch, groups)
        rendered_groups.append((workflow, ("push", branch), groups[0]))
missing_pr_collision = "${{ github.event.pull_request.number == null && 'protected-main' || github.ref }}"
assert effective_group(missing_pr_collision, None, None, push_branch="develop") == effective_group(
    missing_pr_collision, None, None, push_branch="main"
), "missing push PR context must expose a cross-branch collision"
collisions = concurrency_group_collisions(rendered_groups)
if collisions:
    first, second = collisions[0]
    raise SystemExit(
        f"{first[0]} {first[1]} and {second[0]} {second[1]} share a "
        f"concurrency group (case-insensitive): {first[2]!r} / {second[2]!r}"
    )
assert concurrency_group_collisions([
    ("ci.yml", ("pr", 42), "required-pr-42"),
    ("runtime-images.yml", ("pr", 42), "REQUIRED-PR-42"),
]), "the collision detector must model GitHub's case-insensitive group comparison"
assert concurrency_group_collisions([
    ("ci.yml", ("pr", 42), "required-pr-42"),
    ("ci.yml", ("push", "develop"), "required-pr-42"),
]), "a push and PR in the same workflow cannot replace each other"
assert concurrency_group_collisions([
    ("ci.yml", ("metadata", 42, "123"), "pr-42-metadata-123"),
    ("runtime-images.yml", ("push", "develop"), "PR-42-METADATA-123"),
]), "a metadata edit cannot share another workflow's protected-push group"
assert not concurrency_group_collisions([
    ("ci.yml", ("pr", 42), "required-pr-42"),
    ("ci.yml", ("pr", 42), "REQUIRED-PR-42"),
]), "substantive events of the same PR and base branch may share its concurrency group"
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
if scenario.startswith(("cancellation-dev-tool-", "cancellation-helm-", "cancellation-sanity-")):
    names.insert(-1, "Dev Tool Validation Contracts")
if scenario.startswith(("cancellation-helm-", "cancellation-sanity-")):
    names.remove("Helm Chart Lint")
    names.remove("Helm Render Validation")
    names.insert(-1, "Helm Chart and Render Validation")
if scenario.startswith("cancellation-sanity-"):
    names.remove("Flyway Migration Sanity Checks")
    names.remove("gRPC Transport Configuration Sanity Checks")
    names.insert(-1, "Flyway and gRPC Sanity Checks")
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
if scenario.startswith(("cancellation-dev-tool-", "cancellation-helm-", "cancellation-sanity-")):
    gate["steps"].append(step("Declare dev tool contract split", "skipped"))
if scenario in ("cancellation-helm-combined", "cancellation-helm-missing", "cancellation-helm-duplicate-marker") or scenario.startswith("cancellation-sanity-"):
    gate["steps"].append(step("Declare combined Helm validation", "skipped"))
if scenario == "cancellation-helm-duplicate-marker":
    gate["steps"].append(step("Declare combined Helm validation", "skipped"))
if scenario == "cancellation-helm-missing":
    jobs = [job for job in jobs if job["name"] != "Helm Chart and Render Validation"]
if scenario in ("cancellation-sanity-combined", "cancellation-sanity-missing") or scenario.startswith("cancellation-sanity-quick-"):
    gate["steps"].append(step("Declare combined Flyway and gRPC validation", "skipped"))
# Stacked PR quick checks add one compile job, cancelled before it ran or skipped.
if scenario.startswith("cancellation-sanity-quick-"):
    quick = {**jobs[-2], "id": 590, "name": "Quick Compile (stacked PR)",
             "html_url": f"https://github.com/{repo}/actions/runs/100/job/590",
             "check_run_url": f"https://api.github.com/repos/{repo}/check-runs/690"}
    jobs.insert(-1, quick)
    if scenario == "cancellation-sanity-quick-skipped":
        quick["conclusion"] = "skipped"
    if scenario == "cancellation-sanity-quick-executed":
        quick["steps"] = [step("Compile affected modules", "success")]
    if scenario == "cancellation-sanity-quick-failed":
        quick["conclusion"] = "failure"
        quick["steps"] = [step("Compile affected modules", "failure")]
if scenario == "cancellation-sanity-missing":
    jobs = [job for job in jobs if job["name"] != "Flyway and gRPC Sanity Checks"]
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
  elif [[ "${GH_SCENARIO:-}" =~ ^(retargeted|dynamic-retargeted)-(stale-then-current-tuple|other-head|other-pr|wrong-path|wrong-workflow|wrong-repository|inconsistent-name|wrong-title|missing-name)$ ]]; then
    # After a base change GitHub reports the pull request current base and
    # head on every run, including the earlier-base run for the same head.
    pull_requests="[{\"number\":${PR_NUMBER},\"base\":{\"sha\":\"${BASE_SHA}\"},\"head\":{\"sha\":\"${HEAD_SHA}\"}}]"
    if [[ "${run_id}" == "200" ]]; then
      case "${GH_SCENARIO}" in
        retargeted-stale-then-current-tuple|dynamic-retargeted-*)
          display_title="${workflow_name} pr-${PR_NUMBER} base-cccccccccccccccccccccccccccccccccccccccc head-${HEAD_SHA}" ;;
        retargeted-other-head)
          display_title="${workflow_name} pr-${PR_NUMBER} base-cccccccccccccccccccccccccccccccccccccccc head-dddddddddddddddddddddddddddddddddddddddd" ;;
        retargeted-other-pr)
          display_title="${workflow_name} pr-456 base-cccccccccccccccccccccccccccccccccccccccc head-${HEAD_SHA}" ;;
      esac
      # Reproduce GitHub's dynamic run-name shape on an earlier base.
      # All variants still have a current exact full success: a foreign or
      # inconsistent older row must not be silently discarded as stale.
      if [[ "${GH_SCENARIO:-}" == dynamic-retargeted-* ]]; then
        case "${GH_SCENARIO}" in
          dynamic-retargeted-other-head) display_title="${workflow_name} pr-${PR_NUMBER} base-cccccccccccccccccccccccccccccccccccccccc head-dddddddddddddddddddddddddddddddddddddddd" ;;
          dynamic-retargeted-other-pr) display_title="${workflow_name} pr-456 base-cccccccccccccccccccccccccccccccccccccccc head-${HEAD_SHA}" ;;
          dynamic-retargeted-wrong-path) workflow_path='.github/workflows/other.yml' ;;
          dynamic-retargeted-wrong-workflow) workflow_id=99 ;;
          dynamic-retargeted-wrong-repository) run_repository='other-owner/firemud' ;;
          dynamic-retargeted-wrong-title) display_title="Security Checks pr-${PR_NUMBER} base-cccccccccccccccccccccccccccccccccccccccc head-${HEAD_SHA}" ;;
        esac
        workflow_name="$display_title"
        case "${GH_SCENARIO}" in
          dynamic-retargeted-inconsistent-name) workflow_name="CI — Validation pr-${PR_NUMBER} base-${BASE_SHA} head-${HEAD_SHA}" ;;
          dynamic-retargeted-missing-name) workflow_name='' ;;
        esac
      fi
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
  stale-then-current-tuple|retargeted-stale-then-current-tuple|retargeted-other-head|retargeted-other-pr|dynamic-retargeted-*)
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

for scenario in no-local-workflow-file latest-pending-preferred missing-created-at self-run-excluded fork-head-same-sha fork-empty-association dynamic-run-name dynamic-run-name-fork-empty run-path-ref-suffix run-path-ref-suffix-plus run-path-ref-suffix-at details-url-query details-url-fragment valid-new-tuple stale-then-current-tuple retargeted-stale-then-current-tuple dynamic-retargeted-stale-then-current-tuple completed-cancelled-missing-step completed-skipped-missing-step completed-stale-missing-step; do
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

for scenario in job-failure-retry completed-preservation-step-lag completed-preservation-step-persistent-lag pending-missing-step-with-failed-substantive failed-predecessor newer-failure-over-success same-timestamp-newer-failure duplicate-invalid-run-identity cross-workflow-same-name malformed-run-path-ref-suffix malformed-details-url-suffix wrong-run-repository wrong-run-name wrong-job-workflow-name unknown-app unknown-check-name invalid-job-id missing-job-id unsupported-status missing-timestamp empty-wrong-pr empty-wrong-base empty-wrong-head empty-wrong-title empty-malformed-association other-pr-association retargeted-other-head retargeted-other-pr dynamic-retargeted-other-head dynamic-retargeted-other-pr dynamic-retargeted-wrong-path dynamic-retargeted-wrong-workflow dynamic-retargeted-wrong-repository dynamic-retargeted-inconsistent-name dynamic-retargeted-wrong-title dynamic-retargeted-missing-name; do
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
for scenario in cancellation-only cancellation-dev-tool-only cancellation-helm-combined cancellation-helm-unmarked cancellation-sanity-combined cancellation-sanity-unmarked cancellation-sanity-quick-cancelled cancellation-sanity-quick-skipped cancellation-pending cancellation-metadata cancellation-later-attempt; do
  output_file="$tmp_dir/$scenario-output"
  run_action "$tmp_dir/$scenario-count" none "$scenario" "" "$output_file"
  [[ "$(<"$output_file")" == assessment=dependency-deferred ]] || {
    echo "cancellation lost missing-proof behavior: $scenario" >&2; exit 1;
  }
done
for scenario in cancellation-sanity-missing cancellation-sanity-quick-executed cancellation-sanity-quick-failed cancellation-helm-missing cancellation-helm-duplicate-marker cancellation-dev-tool-missing-sibling cancellation-dev-tool-duplicate-marker cancellation-dev-tool-wrong-name cancellation-dev-tool-duplicate-name cancellation-dev-tool-missing-original cancellation-dev-tool-missing-other cancellation-dev-tool-extra-name cancellation-dev-tool-real-failure cancellation-dev-tool-executed cancellation-dev-tool-skipped cancellation-pre-world-shape cancellation-world-missing-partition cancellation-world-aggregate-executed cancellation-world-aggregate-failed cancellation-old-shape cancellation-partial-new-shape cancellation-later-attempt-failed-source cancellation-real-failure cancellation-hidden-step-failure cancellation-executed-check cancellation-aggregate-executed cancellation-aggregate-failed cancellation-game-session-aggregate-executed cancellation-game-session-aggregate-failed cancellation-gate-other-failure cancellation-unknown-assertion cancellation-timed-out cancellation-action-required cancellation-partial cancellation-wrong-attempt cancellation-wrong-head cancellation-duplicate cancellation-missing-steps cancellation-wrong-app cancellation-check-conflict cancellation-run-conflict; do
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
    "CI — Validation", "Security Gate", "CodeQL Analysis", "License Gate", "Build Runtime Images",
}
assert workflow["concurrency"] == {
    "group": "required-gate-resolution-${{ github.event.workflow_run.workflow_id }}-${{ github.event.workflow_run.head_sha }}",
    "cancel-in-progress": "false",
    "queue": "max",
}
job = workflow["jobs"]["resolve"]
assert job["if"] == "${{ github.event.workflow_run.event == 'pull_request' && github.event.workflow_run.conclusion != 'cancelled' }}"
assert "REQUIRED_GATE_PROOF_ALLOWLIST" not in (job.get("env") or {})
assert job["permissions"] == {"contents": "read", "checks": "read", "pull-requests": "read", "actions": "write", "statuses": "write"}
checkouts = [step for step in job["steps"] if step.get("uses", "").startswith("actions/checkout@")]
assert len(checkouts) == 1 and checkouts[0]["with"] == {"ref": "${{ github.sha }}", "persist-credentials": "false"}
source_head = job["steps"][0]
assert source_head["id"] == "source-head"
assert "if" not in source_head
assert source_head["continue-on-error"] == "true"
assert source_head["uses"].startswith("actions/github-script@")
Path(sys.argv[2]).write_text(source_head["with"]["script"])
preflight = next(step for step in job["steps"] if step["name"] == "Preflight deferred gate resolution")
for step in (*job["steps"][1:3], preflight):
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

let skipped = 0;
let canonical = 0;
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
  if (obsolete) skipped++;
  else canonical++;
}

(async () => {
  for (const conclusion of ["cancelled", "success", "failure"]) {
    await check(source => {source.conclusion = conclusion;}, true, true);
    await check(source => {
      source.conclusion = conclusion;
      source.pull_requests[0].head.sha = oldHead;
    }, true, true);
  }
  await check((_, pull) => {pull.head.sha = oldHead;}, true, false);
  await check((_, pull) => {pull.head.sha = oldHead; pull.base.ref = "main";}, true, false);
  await check((_, pull) => {pull.head.sha = oldHead; pull.base.sha = newHead;}, true, false);
  await check((_, pull) => {pull.state = "closed"; pull.head.sha = oldHead;}, true, true);
  await check((_, pull) => {pull.state = "closed"; pull.head.repo.id = 9;}, true, false);
  await check((_, pull) => {pull.state = "unknown";}, true, false);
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
    source => {source.pull_requests[0].head.repo.id = 9;},
    source => {source.head_repository = {id: 9};},
    source => {source.display_title = source.display_title.replace("pr-123", "pr-124");},
    source => {source.display_title = source.display_title.replace(oldHead, newHead);},
    source => {source.head_branch = "another";},
    source => {source.conclusion = null;},
    source => {source.status = "queued";},
    source => {source.path = ".github/workflows/unrelated.yml";},
  ]) await check(mutate, false, false);
  console.log(`Required gate live-head check: ${skipped} one-read skips, ${canonical} canonical fallbacks.`);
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
    ("runtime-images.yml", "smoke-gate", "Smoke Gate", "Build Runtime Images"),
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

