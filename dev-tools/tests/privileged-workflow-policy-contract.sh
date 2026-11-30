#!/usr/bin/env bash
# Policy test: workflows started by workflow_run, repository_dispatch or
# pull_request_target run trusted definitions with repository credentials.
# A job there may check out candidate code only without write permissions or
# secrets, except named protected-branch publication jobs.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

python3 - "$ROOT_DIR" <<'PY'
import re
import sys
from pathlib import Path

import yaml

root = Path(sys.argv[1])
PRIVILEGED = {"workflow_run", "repository_dispatch", "pull_request_target"}
# github.sha is the default-branch head for these events.
TRUSTED_REFS = {None, "${{ github.event.repository.default_branch }}", "${{ github.workflow_sha }}", "${{ github.sha }}",
                "${{ github.event.pull_request.base.sha }}"}
PROTECTED_ONLY = "github.event_name != 'pull_request' && github.event_name != 'repository_dispatch'"
# Jobs that check out protected develop/main commits and publish from them.
PROTECTED_BRANCH_JOBS = {
    ("runtime-images.yml", "build-base-image"): PROTECTED_ONLY,
    ("runtime-images.yml", "build-runtime-images"): PROTECTED_ONLY,
    ("runtime-images.yml", "publish-backup-verifier"): PROTECTED_ONLY,
    ("runtime-images.yml", "publish-hosted-identity-controller"): PROTECTED_ONLY,
    ("publish-trusted-minio-source-images.yml", "publish"): None,
    ("dev-demo.yml", "dev-demo-deploy"): None,
}


def triggers(workflow):
    on = workflow.get("on", workflow.get(True, {}))
    if isinstance(on, str):
        return {on}
    return set(on)


def writes(permissions):
    if permissions in ("write-all",):
        return True
    return isinstance(permissions, dict) and any(value == "write" for value in permissions.values())


def violations(name, workflow):
    found = []
    if not triggers(workflow) & PRIVILEGED:
        return found
    for job_name, job in (workflow.get("jobs") or {}).items():
        permissions = job.get("permissions", workflow.get("permissions"))
        secrets = set(re.findall(r"secrets\.([A-Za-z_]+)", str(job))) - {"GITHUB_TOKEN"}
        for step in job.get("steps") or []:
            if not str(step.get("uses", "")).startswith("actions/checkout@"):
                continue
            options = step.get("with") or {}
            if str(options.get("persist-credentials")).lower() != "false":
                found.append(f"{name}:{job_name} checkout persists credentials")
            ref = options.get("ref")
            if ref in TRUSTED_REFS:
                continue
            if (name, job_name) in PROTECTED_BRANCH_JOBS:
                guard = PROTECTED_BRANCH_JOBS[(name, job_name)]
                if guard and guard not in str(job.get("if", "")):
                    found.append(f"{name}:{job_name} publication job can run for PR or dispatch events")
                continue
            if writes(permissions) or secrets:
                found.append(f"{name}:{job_name} checks out {ref} with write permissions or secrets")
    return found


# Protected jobs run on GitHub-hosted runners. These remaining self-hosted
# jobs await the owner's decision to move them as well; nothing may join them.
SELF_HOSTED_PENDING = {
    ("dev-demo-reconciler.yml", "reconcile-dev-demo"),
    ("dev-demo.yml", "dev-demo-deploy"),
    ("dev-demo.yml", "dev-demo-destroy"),
    ("preview-ca-recovery.yml", "recover-preview-ca"),
    ("preview-cleanup-proof.yml", "cleanup-proof"),
    ("preview-janitor.yml", "prune-stale-preview-namespaces"),
}


def self_hosted(name, workflow):
    return [
        f"{name}:{job_name} selects a self-hosted runner"
        for job_name, job in (workflow.get("jobs") or {}).items()
        if "self-hosted" in str(job.get("runs-on", "")) and (name, job_name) not in SELF_HOSTED_PENDING
    ]


all_violations = []
for path in sorted((root / ".github/workflows").glob("*.yml")):
    workflow = yaml.load(path.read_text(encoding="utf-8"), Loader=yaml.BaseLoader)
    all_violations += violations(path.name, workflow) + self_hosted(path.name, workflow)
if all_violations:
    raise SystemExit("\n".join(all_violations))

# The policy must reject the cases it exists for.
candidate_with_write = {
    "on": {"workflow_run": {}},
    "jobs": {"build": {"permissions": {"contents": "write"}, "steps": [
        {"uses": "actions/checkout@x", "with": {"ref": "${{ github.event.workflow_run.head_sha }}", "persist-credentials": "false"}},
    ]}},
}
assert violations("fixture.yml", candidate_with_write), "candidate checkout with write permission must fail"
candidate_with_secret = {
    "on": {"repository_dispatch": {}},
    "jobs": {"build": {"permissions": {"contents": "read"}, "env": {"T": "${{ secrets.DEPLOY_TOKEN }}"}, "steps": [
        {"uses": "actions/checkout@x", "with": {"ref": "refs/pull/1/merge", "persist-credentials": "false"}},
    ]}},
}
assert violations("fixture.yml", candidate_with_secret), "candidate checkout with a secret must fail"
persisted = {
    "on": {"pull_request_target": {}},
    "jobs": {"plan": {"steps": [{"uses": "actions/checkout@x"}]}},
}
assert violations("fixture.yml", persisted), "persisted checkout credentials must fail"
unguarded = {
    "on": {"repository_dispatch": {}},
    "jobs": {"build-runtime-images": {"if": "true", "permissions": {"packages": "write"}, "steps": [
        {"uses": "actions/checkout@x", "with": {"ref": "x", "persist-credentials": "false"}},
    ]}},
}
assert violations("runtime-images.yml", unguarded), "unguarded publication job must fail"
read_only = {
    "on": {"repository_dispatch": {}},
    "jobs": {"smoke": {"permissions": {"contents": "read"}, "steps": [
        {"uses": "actions/checkout@x", "with": {"ref": "refs/pull/1/merge", "persist-credentials": "false"}},
    ]}},
}
assert not violations("fixture.yml", read_only), "read-only candidate checkout is allowed"
assert self_hosted("hosted-identity-request.yml", {"jobs": {"deploy-runtime": {"runs-on": ["self-hosted", "preview"]}}}), \
    "a protected job on a self-hosted runner must fail"
print("privileged workflow policy contract passed")
PY
