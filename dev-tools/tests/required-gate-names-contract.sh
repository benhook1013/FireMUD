#!/usr/bin/env bash
# The protected branch requires these exact check names. Each must come from
# exactly one pull_request workflow job. Only protected-base, non-label runs
# may own Smoke Gate. A verified duplicate follower
# must leave the required context to its active proof owner.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

python3 - "$ROOT_DIR" <<'PY'
import sys
# The owner checks are assertions; optimized Python would drop them.
if sys.flags.optimize:
    raise SystemExit("required gate names contract must not run with PYTHONOPTIMIZE")
from pathlib import Path

import yaml

root = Path(sys.argv[1])
# Keep in step with develop's branch protection (checked by hand with
# `gh api repos/{owner}/{repo}/branches/develop/protection`).
PROTECTED = {
    "Validation Gate": "ci.yml",
    "Security Gate": "security.yml",
    "CodeQL Gate": "codeql.yml",
    "License Gate": "license-scan.yml",
    "Smoke Gate": "runtime-images.yml",
}
SMOKE_NAME = "${{ github.run_attempt == '1' && needs.changes.result == 'success' && needs.image-meta.result == 'success' && needs.image-meta.outputs.smoke_owner != '' && 'Smoke duplicate follower' || needs.changes.outputs.run_smoke_full == 'held' && 'Smoke waiting for review close' || ((github.event.action != 'labeled' && github.event.pull_request.base.ref == 'main') || (github.event.pull_request.base.ref == 'develop' && needs.changes.result != 'skipped')) && 'Smoke Gate' || 'Optional stacked Smoke' }}"

owners = {}
for path in sorted([*(root / ".github/workflows").glob("*.yml"), *(root / ".github/workflows").glob("*.yaml")]):
    workflow = yaml.load(path.read_text(encoding="utf-8"), Loader=yaml.BaseLoader)
    triggers = workflow.get("on", {})
    # A scalar or list trigger has no filters.
    triggers = triggers if isinstance(triggers, dict) else {t: None for t in ([triggers] if isinstance(triggers, str) else triggers)}
    if "pull_request" not in triggers:
        continue
    for job_id, job in (workflow.get("jobs") or {}).items():
        name = job.get("name")
        if path.name == "runtime-images.yml" and job_id == "smoke-gate":
            assert name == SMOKE_NAME, "Smoke Gate is reserved for protected-base non-label primary runs; followers and stacked runs use separate names"
            name = "Smoke Gate"
        if name in PROTECTED:
            owners.setdefault(name, []).append((path.name, job_id, job, triggers["pull_request"] or {}))

for name, expected_file in PROTECTED.items():
    found = owners.get(name, [])
    assert len(found) == 1, f"{name} must come from exactly one pull_request job, found {[(f, j) for f, j, *_ in found]}"
    filename, job_id, job, pr_trigger = found[0]
    assert filename == expected_file, f"{name} moved from {expected_file} to {filename}"
    condition = str(job.get("if", ""))
    assert condition in ("${{ always() }}", "${{ always() && github.event_name == 'pull_request' }}"), \
        f"{name} must report for every PR, not be skipped: {condition!r}"
    assert not {"paths", "paths-ignore", "branches", "branches-ignore"} & set(pr_trigger), \
        f"{name}'s workflow must not filter PR paths or branches"
    # A required gate (job or step) cannot swallow a failure.
    assert str(job.get("continue-on-error", "false")).lower() == "false", f"{name} job must not continue on error"
    assert not any(str(step.get("continue-on-error", "false")).lower() != "false" for step in job.get("steps", [])), \
        f"{name} steps must not continue on error"
    # Omitted types exclude edited, so a retarget would never report the gate.
    types = pr_trigger.get("types", [])
    types = [types] if isinstance(types, str) else types
    assert {"opened", "synchronize", "reopened", "edited"} <= set(types), f"{name} must run on PR retargets and updates"

# The shared preservation helpers accept the runtime title's trailing merge and mode.
assess = (root / ".github/actions/preserve-required-gate/assess-required-gate.sh").read_text()
capture = assess.split('(.display_title | capture("', 1)[1].split('"))', 1)[0]
import json, subprocess
sha = lambda c: c * 40
for title, expected in (
    (f"Security Gate pr-7 base-{sha('b')} head-{sha('c')}", "Security Gate"),
    (f"Build Runtime Images pr-7 base-{sha('b')} head-{sha('c')} merge-{sha('d')} mode-required", "Build Runtime Images"),
    (f"Build Runtime Images pr-7 base-{sha('b')} head-{sha('c')} merge-{sha('d')} mode-metadata", "Build Runtime Images"),
):
    out = subprocess.run(["jq", "-nr", "--arg", "t", title, f'$t | capture("{capture}") | .name'], capture_output=True, text=True, check=True)
    assert out.stdout.strip() == expected, (title, out.stdout)
print("required gate names contract passed")
PY
