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
    ("runtime-images.yml", "publish-playable-release"): PROTECTED_ONLY,
    ("publish-trusted-minio-source-images.yml", "publish"): None,
    ("dev-demo.yml", "dev-demo-deploy"): None,
}


def triggers(workflow):
    on = workflow.get("on", workflow.get(True, {}))
    if isinstance(on, str):
        return {on}
    return set(on)


def writes(permissions):
    # Omitted permissions inherit the repository default, which may write.
    if permissions is None or permissions == "write-all":
        return True
    return isinstance(permissions, dict) and any(value == "write" for value in permissions.values())


def top_level_or(body):
    depth, quoted = 0, False
    for index, char in enumerate(body):
        if char == "'":
            quoted = not quoted
        elif not quoted and char == "(":
            depth += 1
        elif not quoted and char == ")":
            depth -= 1
        elif not quoted and depth == 0 and body.startswith("||", index):
            return True
    return False


def guarded(condition, guard):
    """The guard must be a required top-level conjunct, not one side of an OR."""
    body = condition.strip()
    if not (body.startswith("${{") and body.endswith("}}")):
        return False
    body = body[3:-2].strip()
    for prefix in ("always() && ", "!cancelled() && "):
        if body.startswith(prefix):
            body = body[len(prefix):]
    return (body == guard or body.startswith(guard + " && ")) and not top_level_or(body)


def violations(name, workflow):
    found = []
    if not triggers(workflow) & PRIVILEGED:
        return found
    for job_name, job in (workflow.get("jobs") or {}).items():
        permissions = job.get("permissions", workflow.get("permissions"))
        # Workflow-level env is inherited by every job. Any secrets reference
        # (dot or index form) counts, except the job's own GITHUB_TOKEN.
        # Any secrets reference inside an expression (dot, index or whole context)
        # counts, except the job's own GITHUB_TOKEN.
        text = re.sub(r"secrets(\.GITHUB_TOKEN\b|\[\s*'GITHUB_TOKEN'\s*\])", "", str(job) + str(workflow.get("env", "")))
        # Quoted string literals inside an expression read no context.
        secrets = any(re.search(r"\bsecrets\b", re.sub(r"'[^']*'", "", expression))
                      for expression in re.findall(r"\$\{\{(.*?)\}\}", text, re.S))
        for step in job.get("steps") or []:
            if not str(step.get("uses", "")).startswith("actions/checkout@"):
                continue
            options = step.get("with") or {}
            if str(options.get("persist-credentials")).lower() != "false":
                found.append(f"{name}:{job_name} checkout persists credentials")
            ref = options.get("ref")
            # A default or trusted ref is trusted only in this repository.
            if ref in TRUSTED_REFS and options.get("repository") in (None, "${{ github.repository }}"):
                continue
            # pull_request_target runs carry PR refs, so no publication exception applies.
            if (name, job_name) in PROTECTED_BRANCH_JOBS and "pull_request_target" not in triggers(workflow):
                guard = PROTECTED_BRANCH_JOBS[(name, job_name)]
                if guard and not guarded(str(job.get("if", "")), guard):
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


# The exact GitHub-hosted labels in use; custom labels can name self-hosted machines.
GITHUB_HOSTED_LABELS = {"ubuntu-latest", "ubuntu-26.04"}


def self_hosted(name, workflow):
    return [
        f"{name}:{job_name} selects a self-hosted runner"
        for job_name, job in (workflow.get("jobs") or {}).items()
        # Only a GitHub-hosted image label is accepted; labels and runner groups
        # can otherwise select self-hosted machines.
        if not (isinstance(job.get("runs-on"), str) and job["runs-on"] in GITHUB_HOSTED_LABELS)
        and "uses" not in job and (name, job_name) not in SELF_HOSTED_PENDING
    ]


all_violations = []
for path in sorted([*(root / ".github/workflows").glob("*.yml"), *(root / ".github/workflows").glob("*.yaml")]):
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
disjunction = {"on": {"repository_dispatch": {}}, "jobs": {"build-runtime-images": {
    "if": "${{ (github.event_name != 'pull_request' && github.event_name != 'repository_dispatch') || github.event_name == 'repository_dispatch' }}",
    "permissions": {"packages": "write"},
    "steps": [{"uses": "actions/checkout@x", "with": {"ref": "x", "persist-credentials": "false"}}]}}}
assert violations("runtime-images.yml", disjunction), "a guard inside an OR must fail"
protected_only = {"on": {"repository_dispatch": {}}, "jobs": {"build-runtime-images": {
    "if": "${{ always() && github.event_name != 'pull_request' && github.event_name != 'repository_dispatch' && (github.ref == 'a' || github.ref == 'b') }}",
    "permissions": {"packages": "write"},
    "steps": [{"uses": "actions/checkout@x", "with": {"ref": "x", "persist-credentials": "false"}}]}}}
assert not violations("runtime-images.yml", protected_only), "a conjunctive protected guard is allowed"
assert violations("runtime-images.yml", {**protected_only, "on": {"pull_request_target": {}}}), \
    "a publication exception never covers pull_request_target"
workflow_secret = {"on": {"workflow_run": {}}, "env": {"TOKEN": "${{ secrets.DEPLOY_TOKEN }}"},
    "jobs": {"build": {"permissions": {"contents": "read"}, "steps": [
        {"uses": "actions/checkout@x", "with": {"ref": "refs/pull/1/merge", "persist-credentials": "false"}}]}}}
assert violations("fixture.yml", workflow_secret), "a workflow-level secret reaches candidate checkouts"
bracket_secret = {"on": {"workflow_run": {}}, "jobs": {"build": {"permissions": {"contents": "read"},
    "env": {"T": "${{ secrets['DEPLOY_TOKEN'] }}"}, "steps": [
        {"uses": "actions/checkout@x", "with": {"ref": "refs/pull/1/merge", "persist-credentials": "false"}}]}}}
assert violations("fixture.yml", bracket_secret), "an index-form secret reaches candidate checkouts"
inherited = {"on": {"workflow_run": {}}, "jobs": {"build": {"steps": [
    {"uses": "actions/checkout@x", "with": {"ref": "refs/pull/1/merge", "persist-credentials": "false"}}]}}}
assert violations("fixture.yml", inherited), "omitted permissions may inherit write access"
foreign = {"on": {"workflow_run": {}}, "jobs": {"build": {"permissions": {"contents": "write"}, "steps": [
    {"uses": "actions/checkout@x", "with": {"repository": "other/repo", "persist-credentials": "false"}}]}}}
assert violations("fixture.yml", foreign), "another repository's default branch is not trusted"
read_only = {
    "on": {"repository_dispatch": {}},
    "jobs": {"smoke": {"permissions": {"contents": "read"}, "steps": [
        {"uses": "actions/checkout@x", "with": {"ref": "refs/pull/1/merge", "persist-credentials": "false"}},
    ]}},
}
assert not violations("fixture.yml", read_only), "read-only candidate checkout is allowed"
assert self_hosted("hosted-identity-request.yml", {"jobs": {"deploy-runtime": {"runs-on": ["self-hosted", "preview"]}}}), \
    "a protected job on a self-hosted runner must fail"
assert self_hosted("fixture.yml", {"jobs": {"build": {"runs-on": "ubuntu-preview"}}}), \
    "a custom ubuntu-like label must fail"
assert not violations("fixture.yml", {"on": {"workflow_run": {}}, "jobs": {"build": {"permissions": {"contents": "read"},
    "steps": [{"name": "Check that no secrets are present"},
              {"uses": "actions/checkout@x", "with": {"ref": "refs/pull/1/merge", "persist-credentials": "false"}}]}}}), \
    "the word secrets outside an expression is not a secret reference"
assert violations("fixture.yml", {"on": {"workflow_run": {}}, "jobs": {"build": {"permissions": {"contents": "read"},
    "env": {"ALL": "${{ toJSON(secrets) }}"},
    "steps": [{"uses": "actions/checkout@x", "with": {"ref": "refs/pull/1/merge", "persist-credentials": "false"}}]}}}), \
    "passing the whole secrets context reaches candidate checkouts"
assert not violations("fixture.yml", {"on": {"workflow_run": {}}, "jobs": {"build": {"permissions": {"contents": "read"},
    "env": {"LABEL": "${{ 'secrets' }}"},
    "steps": [{"uses": "actions/checkout@x", "with": {"ref": "refs/pull/1/merge", "persist-credentials": "false"}}]}}}), \
    "a quoted 'secrets' literal is not a secret reference"
assert not violations("fixture.yml", {"on": {"workflow_run": {}}, "jobs": {"build": {"permissions": {"contents": "read"},
    "env": {"GH_TOKEN": "${{ secrets['GITHUB_TOKEN'] }}"},
    "steps": [{"uses": "actions/checkout@x", "with": {"ref": "refs/pull/1/merge", "persist-credentials": "false"}}]}}}), \
    "the job's own token is exempt in index form too"
assert self_hosted("fixture.yml", {"jobs": {"build": {"runs-on": {"group": "private"}}}}), \
    "a runner group must fail"
print("privileged workflow policy contract passed")
PY
