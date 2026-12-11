#!/usr/bin/env bash
# The protected branch requires these exact check names. Each must come from
# exactly one pull_request workflow job that reports a result on every
# substantive PR event; title and body edits leave the last result alone.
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

# A title or body edit is a pull_request edited event without a base change.
# The gate job skips then, under a different check name, so the skip never
# replaces the gate's last real result. A base change runs the gate as usual.
EDIT = "github.event_name == 'pull_request' && github.event.action == 'edited' && github.event.changes.base.ref == null"
SKIP_EDIT = f"!({EDIT})"

def gate_name(job_name):
    """The check name a job reports on a substantive event, or None."""
    for name in PROTECTED:
        if job_name == f"${{{{ {EDIT} && '{name} (title or body edit)' || '{name}' }}}}":
            return name
    return job_name if job_name in PROTECTED else None

owners = {}
for path in sorted([*(root / ".github/workflows").glob("*.yml"), *(root / ".github/workflows").glob("*.yaml")]):
    workflow = yaml.load(path.read_text(encoding="utf-8"), Loader=yaml.BaseLoader)
    triggers = workflow.get("on", {})
    # A scalar or list trigger has no filters.
    triggers = triggers if isinstance(triggers, dict) else {t: None for t in ([triggers] if isinstance(triggers, str) else triggers)}
    if "pull_request" not in triggers:
        continue
    for job_id, job in (workflow.get("jobs") or {}).items():
        name = gate_name(str(job.get("name", "")))
        if name:
            owners.setdefault(name, []).append((path.name, job_id, job, triggers["pull_request"] or {}))

for name, expected_file in PROTECTED.items():
    found = owners.get(name, [])
    assert len(found) == 1, f"{name} must come from exactly one pull_request job, found {[(f, j) for f, j, *_ in found]}"
    filename, job_id, job, pr_trigger = found[0]
    assert filename == expected_file, f"{name} moved from {expected_file} to {filename}"
    assert job["name"] != name, f"{name} must take another check name on title or body edits"
    condition = str(job.get("if", ""))
    assert condition in (f"${{{{ always() && {SKIP_EDIT} }}}}",
                         "${{ always() && github.event_name == 'pull_request' && !(github.event.action == 'edited' && github.event.changes.base.ref == null) }}"), \
        f"{name} must report for every substantive PR event and skip only title or body edits: {condition!r}"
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
print("required gate names contract passed")
PY
