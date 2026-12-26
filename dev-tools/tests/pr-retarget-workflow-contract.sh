#!/usr/bin/env bash
# shellcheck disable=SC2016 # This contract intentionally matches literal workflow and source expressions.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"

assert_job_condition() {
  local workflow="$1"
  local job="$2"
  local condition="$3"
  local path="$ROOT_DIR/.github/workflows/$workflow"

  if ! awk -v job="$job" -v condition="$condition" '
    $0 == "  " job ":" { in_job = 1; found = 1; next }
    in_job && /^  [A-Za-z0-9_-]+:/ { exit }
    in_job && index($0, condition) { matched = 1 }
    END { exit !(found && matched) }
  ' "$path"; then
    echo "$workflow job $job must be gated by PR base-ref changes" >&2
    exit 1
  fi
}

assert_job_contains() {
  local workflow="$1"
  local job="$2"
  local expected="$3"
  local path="$ROOT_DIR/.github/workflows/$workflow"

  if ! awk -v job="$job" -v expected="$expected" '
    $0 == "  " job ":" { in_job = 1; found = 1; next }
    in_job && /^  [A-Za-z0-9_-]+:/ { exit }
    in_job && index($0, expected) { matched = 1 }
    END { exit !(found && matched) }
  ' "$path"; then
    echo "$workflow job $job must contain: $expected" >&2
    exit 1
  fi
}

assert_job_excludes() {
  local workflow="$1"
  local job="$2"
  local forbidden="$3"
  local path="$ROOT_DIR/.github/workflows/$workflow"

  if ! awk -v job="$job" -v forbidden="$forbidden" '
    $0 == "  " job ":" { in_job = 1; found = 1; next }
    in_job && /^  [A-Za-z0-9_-]+:/ { exit }
    in_job && index($0, forbidden) { forbidden_found = 1 }
    END { exit !(found && !forbidden_found) }
  ' "$path"; then
    echo "$workflow job $job must exist and must not contain: $forbidden" >&2
    exit 1
  fi
}

require_contains() {
  local path="$1"
  local expected="$2"

  if ! grep -Fq -- "$expected" "$path"; then
    echo "$path must contain: $expected" >&2
    exit 1
  fi
}

require_contains_block() {
  local path="$1"
  local expected="$2"

  if ! python3 - "$path" "$expected" <<'PY'
import sys
from pathlib import Path

path = Path(sys.argv[1])
expected = sys.argv[2]
if expected not in path.read_text(encoding="utf-8"):
    raise SystemExit(1)
PY
  then
    echo "$path must contain the complete block:" >&2
    printf '%s\n' "$expected" >&2
    exit 1
  fi
}

require_exact_line() {
  local path="$1"
  local expected="$2"

  if ! grep -Fxq -- "$expected" "$path"; then
    echo "$path must contain the exact line: $expected" >&2
    exit 1
  fi
}

assert_publish_checkout_configuration() {
  local path="$1"

  if ! python3 - "$path" <<'PY'
import sys
from pathlib import Path

import yaml


path = Path(sys.argv[1])
workflow = yaml.safe_load(path.read_text(encoding="utf-8"))
jobs = workflow.get("jobs") if isinstance(workflow, dict) else None
checkouts = []
for job_name, job in (jobs.items() if isinstance(jobs, dict) else []):
    steps = job.get("steps") if isinstance(job, dict) else None
    for step in steps or []:
        if (
            isinstance(step, dict)
            and isinstance(step.get("uses"), str)
            and step["uses"].startswith("actions/checkout@")
        ):
            checkouts.append((job_name, step))
if len(checkouts) != 1:
    raise SystemExit("workflow must contain exactly one actions/checkout step")

checkout_job, checkout = checkouts[0]
if checkout_job != "publish":
    raise SystemExit("the workflow checkout must belong to the publish job")

checkout_with = checkout.get("with")
if not isinstance(checkout_with, dict):
    raise SystemExit("publish checkout must define a with mapping")
if set(checkout_with) != {"ref", "persist-credentials"}:
    raise SystemExit("publish checkout must define exactly ref and persist-credentials")
if checkout_with.get("ref") != "${{ github.event.repository.default_branch }}":
    raise SystemExit("publish checkout must use the repository default branch")
if type(checkout_with.get("persist-credentials")) is not bool or checkout_with["persist-credentials"] is not False:
    raise SystemExit("publish checkout must disable persisted credentials with boolean false")
PY
  then
    echo "$path publish job must have one default-branch, non-persisting checkout" >&2
    exit 1
  fi
}

require_ordered_sequence() {
  local path="$1"
  shift

  if ! awk -v sequence="$(printf '%s\034' "$@")" '
    BEGIN {
      count = split(sequence, expected, "\034") - 1
      current = 1
    }
    {
      remainder = $0
      while (current <= count) {
        matched_at = index(remainder, expected[current])
        if (!matched_at) {
          break
        }
        remainder = substr(remainder, matched_at + length(expected[current]))
        current++
      }
    }
    END { exit !(current > count) }
  ' "$path"; then
    echo "$path must contain the required sequence in order: $*" >&2
    exit 1
  fi
}

require_branch_return() {
  local path="$1"
  local predicate="$2"

  if ! python3 - "$path" "$predicate" <<'PY'
import re
import sys
from pathlib import Path


RETURN_STATEMENT_RE = re.compile(
    r"(?<![A-Za-z0-9_$])return(?![A-Za-z0-9_$])\s*;"
)


def mask_non_code(source: str) -> str:
    # This lightweight scanner does not parse JavaScript regex literals. Braces
    # inside regex literals can therefore affect branch-depth tracking.
    masked = list(source)
    state = "code"
    escaped = False
    block_comment = False
    syntax_depth = 0
    template_resume_depths: list[int] = []
    index = 0

    while index < len(source):
        char = source[index]
        next_char = source[index + 1] if index + 1 < len(source) else ""

        if block_comment:
            if char == "*" and next_char == "/":
                masked[index] = masked[index + 1] = " "
                block_comment = False
                index += 2
                continue
            if char != "\n":
                masked[index] = " "
            index += 1
            continue

        if state in {"single", "double"}:
            if char != "\n":
                masked[index] = " "
            if escaped:
                escaped = False
            elif char == "\\":
                escaped = True
            elif (state == "single" and char == "'") or (
                state == "double" and char == '"'
            ):
                state = "code"
            index += 1
            continue

        if state == "template":
            if char == "\\":
                masked[index] = " "
                if index + 1 < len(source):
                    if source[index + 1] != "\n":
                        masked[index + 1] = " "
                    index += 2
                    continue
            if char == "`":
                masked[index] = " "
                state = "code"
                index += 1
                continue
            if char == "$" and next_char == "{":
                masked[index] = " "
                template_resume_depths.append(syntax_depth)
                syntax_depth += 1
                index += 2
                state = "code"
                continue
            if char != "\n":
                masked[index] = " "
            index += 1
            continue

        if char == "/" and next_char == "/":
            while index < len(source) and source[index] != "\n":
                masked[index] = " "
                index += 1
            continue
        if char == "/" and next_char == "*":
            masked[index] = masked[index + 1] = " "
            block_comment = True
            index += 2
            continue
        if char == "'":
            masked[index] = " "
            state = "single"
        elif char == '"':
            masked[index] = " "
            state = "double"
        elif char == "`":
            masked[index] = " "
            state = "template"
        elif char == "{":
            syntax_depth += 1
        elif char == "}":
            syntax_depth -= 1
            if template_resume_depths and syntax_depth == template_resume_depths[-1]:
                template_resume_depths.pop()
                state = "template"
        index += 1

    return "".join(masked)


path = Path(sys.argv[1])
predicate = sys.argv[2]
# This helper intentionally anchors to the first predicate occurrence and accepts only a return
# directly inside that branch, not one nested in a child block.
source = path.read_text(encoding="utf-8")
predicate_index = source.find(predicate)
if predicate_index < 0:
    raise SystemExit(1)

masked = mask_non_code(source[predicate_index:])
branch_open = masked.find("{")
if branch_open < 0:
    raise SystemExit(1)

depth = 0
found_return = False
for index in range(branch_open, len(masked)):
    char = masked[index]
    if char == "{":
        depth += 1
    elif char == "}":
        depth -= 1
        if depth == 0:
            raise SystemExit(0 if found_return else 1)
    elif depth == 1 and RETURN_STATEMENT_RE.match(masked, index):
        found_return = True

raise SystemExit(1)
PY
  then
    echo "$path must return within the branch containing: $predicate" >&2
    exit 1
  fi
}

required_condition="github.event.action != 'edited' || github.event.changes.base.ref != null"
ci_path="$ROOT_DIR/.github/workflows/ci.yml"
runtime_images_path="$ROOT_DIR/.github/workflows/runtime-images.yml"
pr_image_publisher_path="$ROOT_DIR/.github/workflows/publish-pr-runtime-images.yml"
preview_path="$ROOT_DIR/.github/workflows/preview.yml"
trusted_preview_path="$ROOT_DIR/.github/workflows/hosted-identity-request.yml"
preview_reconciler_path="$ROOT_DIR/.github/workflows/preview-reconciler.yml"
preview_comment_publisher_path="$ROOT_DIR/dev-tools/hosted/preview/publish-preview-comment.js"
preview_comment_test_path="$ROOT_DIR/dev-tools/tests/publish-preview-comment.test.cjs"

node --test "$preview_comment_test_path" "$ROOT_DIR/dev-tools/tests/runtime-smoke-event-contract.test.cjs"

security_path="$ROOT_DIR/.github/workflows/security.yml"

for path in "$ci_path" "$security_path"; do
  require_contains "$path" 'types: [opened, synchronize, reopened, edited]'
done

# Ordinary required gates must cover stacked feature-base PRs without widening
# trusted push publication or changing substantive/metadata event handling.
python3 - "$ROOT_DIR" <<'PYTHON'
import sys
from pathlib import Path

import yaml

root = Path(sys.argv[1])
for filename in ("ci.yml", "security.yml", "license-scan.yml", "codeql.yml"):
    workflow = yaml.load(
        (root / ".github/workflows" / filename).read_text(encoding="utf-8"),
        Loader=yaml.BaseLoader,
    )
    events = workflow["on"]
    pr = events["pull_request"]
    if set(pr) != {"types"}:
        raise SystemExit(f"{filename} PR triggers must not filter base branches or paths")
    if set(pr["types"]) != {"opened", "synchronize", "reopened", "edited"}:
        raise SystemExit(f"{filename} must cover opens, new commits, reopenings, and base/metadata edits")
    expected_push = ["main", "develop"]
    if events["push"] != {"branches": expected_push}:
        raise SystemExit(f"{filename} must retain its trusted push scope")
    expected_events = {"push", "pull_request", "workflow_dispatch"}
    if filename == "codeql.yml":
        expected_events.add("schedule")
        if events["schedule"] != [{"cron": "0 0 * * *"}]:
            raise SystemExit("CodeQL must retain its nightly full-analysis schedule")
        compute = next(step for step in workflow["jobs"]["changes"]["steps"] if step.get("id") == "compute")["with"]["script"]
        if ('const javaAllowed = context.payload.pull_request.base?.ref === "develop";' not in compute
                or "const runJava = javaAllowed && files.some(" not in compute
                or "const fallback = javaAllowed" not in compute):
            raise SystemExit("CodeQL must analyse Java only on PRs into develop, including the incomplete file-list fallback")
        if workflow["jobs"]["codeql-gate"]["if"] != "${{ always() && github.event_name == 'pull_request' }}":
            raise SystemExit("CodeQL Gate must cover every PR base and remain PR-only")
    if set(events) != expected_events:
        raise SystemExit(f"{filename} must retain exactly its supported events")
    if filename == "ci.yml":
        dispatch = events["workflow_dispatch"]
        if not isinstance(dispatch, dict) or set(dispatch) != {"inputs"}:
            raise SystemExit("ci.yml manual dispatch must define only its Flyway parent input")
        inputs = dispatch["inputs"]
        if not isinstance(inputs, dict) or set(inputs) != {"flyway_base_sha"}:
            raise SystemExit("ci.yml manual dispatch must require exactly flyway_base_sha")
        base_input = inputs["flyway_base_sha"]
        if (
            not isinstance(base_input, dict)
            or set(base_input) != {"description", "required", "type"}
            or base_input["required"] != "true"
            or base_input["type"] != "string"
            or "full immutable commit sha" not in base_input["description"].lower()
        ):
            raise SystemExit("ci.yml flyway_base_sha must be a required string describing the immutable parent SHA")
    elif events["workflow_dispatch"] not in ("", {}):
        raise SystemExit(f"{filename} must retain an empty manual dispatch")
PYTHON

# Every CI event must fetch its exact immutable Flyway parent with shallow history.
python3 - "$ci_path" <<'PYTHON'
import os
import subprocess
import sys
import tempfile
from pathlib import Path

import yaml

workflow = yaml.load(Path(sys.argv[1]).read_text(encoding="utf-8"), Loader=yaml.BaseLoader)
job = workflow["jobs"]["flyway-migration-sanity-checks"]
steps = job["steps"]
fetch_steps = [step for step in steps if step.get("name") == "Fetch exact Flyway parent"]
if len(fetch_steps) != 1:
    raise SystemExit("CI must have exactly one exact Flyway parent fetch step")
fetch = fetch_steps[0]
if "if" in fetch:
    raise SystemExit("Flyway parent fetching must cover every event")
expected_base = (
    "${{ github.event_name == 'workflow_dispatch' && inputs.flyway_base_sha "
    "|| github.event_name == 'pull_request' && github.event.pull_request.base.sha "
    "|| github.event.before }}"
)
if fetch.get("env") != {"FLYWAY_BASE_SHA": expected_base, "FLYWAY_EVENT_NAME": "${{ github.event_name }}"}:
    raise SystemExit("Flyway fetch and checker must use the same immutable event parent")
checkout_steps = [step for step in steps if str(step.get("uses", "")).startswith("actions/checkout@")]
if len(checkout_steps) != 1 or "fetch-depth" in checkout_steps[0].get("with", {}):
    raise SystemExit("Flyway parent fetch must retain the default shallow checkout")
fetch_script = fetch.get("run", "")
for required in (
    '"$FLYWAY_EVENT_NAME" != "workflow_dispatch"',
    '"$FLYWAY_BASE_SHA" == "0000000000000000000000000000000000000000"',
    "^[[:xdigit:]]{40}$",
    'git cat-file -e "${FLYWAY_BASE_SHA}^{commit}"',
    'git fetch --no-tags --depth=1 origin "$FLYWAY_BASE_SHA"',
    'git rev-parse --verify "${FLYWAY_BASE_SHA}^{commit}"',
):
    if required not in fetch_script:
        raise SystemExit(f"Flyway parent fetch must validate and resolve the exact SHA: missing {required}")

check_steps = [step for step in steps if step.get("name") == "🧪 Check Flyway Migration Versions"]
if len(check_steps) != 1:
    raise SystemExit("CI must have exactly one Flyway version check step")
gradle_prefix = "bash ./dev-tools/validation/run-gradle-with-dependency-recovery.sh --runner ./gradlew -- "
if check_steps[0].get("run") != gradle_prefix + "checkFlywayVersions":
    raise SystemExit("CI must run the Flyway Gradle check")
grpc_steps = [step for step in steps if step.get("name") == "🧪 Check gRPC Transport Configuration"]
if len(grpc_steps) != 1 or grpc_steps[0].get("run") != gradle_prefix + "checkGrpcTransportConfig checkGrpcPublicMethods":
    raise SystemExit("CI must run both gRPC Gradle checks")
if grpc_steps[0].get("if") != "${{ !cancelled() && steps.sanity-python.outcome == 'success' }}":
    raise SystemExit("gRPC validation must still run after Flyway failure when shared setup succeeds")
expected_base = (
    "${{ github.event_name == 'workflow_dispatch' && inputs.flyway_base_sha "
    "|| github.event_name == 'pull_request' && github.event.pull_request.base.sha "
    "|| github.event.before }}"
)
if check_steps[0].get("env", {}).get("FIREMUD_FLYWAY_BASE_REF") != expected_base:
    raise SystemExit("Flyway version check must preserve dispatch, PR-base, and push-before parent selection")
helm_steps = workflow["jobs"]["helm-render-validation"]["steps"]
helm_lint = [step for step in helm_steps if step.get("name") == "🧪 Lint tracked Helm charts"]
if len(helm_lint) != 1 or helm_lint[0].get("run") != "bash ./dev-tools/validation/validate-helm.sh lint":
    raise SystemExit("Combined Helm validation must retain chart lint")
if helm_lint[0].get("if") != "${{ !cancelled() && steps.helm-python.outcome == 'success' }}":
    raise SystemExit("Chart lint must still run after render failure when shared setup succeeds")
helm_render_commands = {
    step.get("run") for step in helm_steps
    if step.get("name") in {"🧪 Validate rendered Helm manifests", "🧪 Validate hosted Telnet TLS contract"}
}
if helm_render_commands != {
    "bash ./dev-tools/validation/validate-helm.sh render",
    "bash ./dev-tools/tests/hosted-telnet-tls-contract.sh",
}:
    raise SystemExit("Combined Helm validation must retain schema and Telnet TLS checks")

# Exercise the actual YAML fetch script against a shallow checkout, rather than
# relying only on static command spelling or the checkout action's defaults.
checker = Path(sys.argv[1]).resolve().parents[2] / "dev-tools/validation/check-flyway-versions.py"
with tempfile.TemporaryDirectory(prefix="firemud-flyway-shallow-") as temporary:
    fixture = Path(temporary) / "source"
    fixture.mkdir()
    def git_at(directory, *arguments):
        return subprocess.run(["git", *arguments], cwd=directory, check=True,
                              capture_output=True, text=True).stdout.strip()
    git_at(fixture, "init", "-q")
    migration = fixture / "services/example-service/src/main/resources/db/migration"
    migration.mkdir(parents=True)
    (fixture / "services/example-service/build.gradle.kts").write_text("dependencies {}\n")
    (migration / "V1__base.sql").write_text("-- base fixture\n")
    git_at(fixture, "add", ".")
    git_at(fixture, "-c", "user.name=Flyway fixture", "-c", "user.email=fixture@example.invalid",
           "commit", "-qm", "base")
    parent = git_at(fixture, "rev-parse", "HEAD")
    (migration / "V2__forward.sql").write_text("-- forward fixture\n")
    git_at(fixture, "add", ".")
    git_at(fixture, "-c", "user.name=Flyway fixture", "-c", "user.email=fixture@example.invalid",
           "commit", "-qm", "forward")
    child = git_at(fixture, "rev-parse", "HEAD")
    checkout = Path(temporary) / "checkout"
    subprocess.run(["git", "clone", "--depth=1", fixture.as_uri(), str(checkout)],
                   check=True, capture_output=True, text=True)
    if git_at(checkout, "rev-parse", "HEAD") != child:
        raise SystemExit("shallow fixture selected the wrong immutable child")
    environment = dict(os.environ)
    for name in ("GITHUB_EVENT_PATH", "GITHUB_EVENT_NAME", "FIREMUD_FLYWAY_BASE_REF"):
        environment.pop(name, None)
    command = [sys.executable, str(checker), "--root", str(checkout), "--base-ref", parent]
    missing = subprocess.run(command, env=environment, capture_output=True, text=True)
    if missing.returncode == 0 or "immutable receiving parent commit is unavailable" not in missing.stderr:
        raise SystemExit(f"shallow checkout did not demonstrate missing parent: {missing.stdout} {missing.stderr}")
    for event_name in ("pull_request", "push", "workflow_dispatch"):
        checkout = Path(temporary) / f"checkout-{event_name}"
        subprocess.run(["git", "clone", "--depth=1", fixture.as_uri(), str(checkout)],
                       check=True, capture_output=True, text=True)
        if git_at(checkout, "rev-parse", "HEAD") != child:
            raise SystemExit(f"shallow fixture selected the wrong immutable child for {event_name}")
        unavailable = subprocess.run(["git", "cat-file", "-e", f"{parent}^{{commit}}"],
                                     cwd=checkout, capture_output=True, text=True)
        if unavailable.returncode == 0:
            raise SystemExit(f"immutable parent was already available before the {event_name} fetch")
        event_command = [sys.executable, str(checker), "--root", str(checkout), "--base-ref", parent]
        environment.update(FLYWAY_BASE_SHA=parent, FLYWAY_EVENT_NAME=event_name)
        fetched = subprocess.run(["bash", "-euo", "pipefail", "-c", fetch_script], cwd=checkout,
                                 env=environment, capture_output=True, text=True)
        if fetched.returncode or git_at(checkout, "rev-parse", parent + "^{commit}") != parent:
            raise SystemExit(f"exact parent fetch failed for {event_name}: {fetched.stderr}")
        available = subprocess.run(event_command, env=environment, capture_output=True, text=True)
        if available.returncode:
            raise SystemExit(f"checker rejected exact fetched parent for {event_name}: {available.stdout} {available.stderr}")
        fetched_command = event_command
    available = subprocess.run(fetched_command, env=environment, capture_output=True, text=True)
    if available.returncode:
        raise SystemExit(f"checker rejected exact fetched parent: {available.stdout} {available.stderr}")
    environment.update(FLYWAY_BASE_SHA="0" * 40, FLYWAY_EVENT_NAME="push")
    sentinel = subprocess.run(["bash", "-euo", "pipefail", "-c", fetch_script], cwd=checkout,
                              env=environment, capture_output=True, text=True)
    if sentinel.returncode:
        raise SystemExit("new-branch sentinel must skip exact fetching")
    environment["FLYWAY_EVENT_NAME"] = "workflow_dispatch"
    sentinel = subprocess.run(["bash", "-euo", "pipefail", "-c", fetch_script], cwd=checkout,
                              env=environment, capture_output=True, text=True)
    if sentinel.returncode == 0:
        raise SystemExit("manual dispatch must reject the zero parent sentinel")
    print("Shallow Flyway parent refusal, exact immutable fetch and event sentinel proof passed")

PYTHON

# Optional native-PR comments cannot delay cancellation or require fork/bot write tokens.
python3 - "$ROOT_DIR" <<'PYTHON'
from pathlib import Path
import sys
import yaml

root = Path(sys.argv[1])
expected = "${{ !cancelled() && github.event_name == 'pull_request' && github.event.pull_request.head.repo.full_name == github.repository && github.actor != 'dependabot[bot]' && (github.event.action != 'edited' || github.event.changes.base.ref != null) }}"
for filename, jobs in {
    "security.yml": ("security-summary",),
}.items():
    workflow = yaml.load((root / ".github/workflows" / filename).read_text(), Loader=yaml.BaseLoader)
    for job in jobs:
        condition = workflow["jobs"][job]["if"]
        if condition != expected:
            raise SystemExit(f"{filename}/{job} must retain the cancellation, trust and substantive-event condition")
        def eligible(cancelled=False, event="pull_request", head_repo="example/repo", actor="contributor", action="synchronize", base_ref=None):
            expression = condition[3:-3].replace("!cancelled()", str(not cancelled))
            values = {
                "github.event.pull_request.head.repo.full_name": head_repo,
                "github.event.changes.base.ref": base_ref,
                "github.event_name": event,
                "github.repository": "example/repo",
                "github.actor": actor,
                "github.event.action": action,
            }
            for key, value in values.items():
                expression = expression.replace(key, repr(value))
            return eval(expression.replace("&&", "and").replace("||", "or").replace("null", "None"), {"__builtins__": {}})
        # Upstream failure is deliberately absent from this status predicate.
        if not eligible() or not eligible(action="edited", base_ref="develop"):
            raise SystemExit(f"{job} must report ordinary results and base retargets")
        for arguments in ({"cancelled": True}, {"head_repo": "fork/repo"}, {"actor": "dependabot[bot]"}, {"action": "edited"}, {"event": "push"}):
            if eligible(**arguments):
                raise SystemExit(f"{job} permits an ineligible comment mutation: {arguments}")
PYTHON

# Metadata-only edits get distinct optional summary contexts; substantive events
# retain each summary's canonical name.
# shellcheck disable=SC2016 # Assert literal GitHub expression syntax.
assert_job_contains security.yml security-summary "name: \${{ github.event.action == 'edited' && github.event.changes.base.ref == null && 'PR Metadata Edit (Security Summary)' || 'Security Summary' }}"
# A metadata-only edit must retain the required gate name. Its preservation
# action verifies prior proof before reporting success for the unchanged tuple.

for job in \
  changes \
  buf-check \
  docker-lint \
  shellcheck \
  python-script-validation \
  dev-tool-contract-checks \
  yaml-lint \
  metrics-cardinality-check \
  flyway-migration-sanity-checks \
  workflow-lint \
  helm-render-validation \
  docs-check \
  frontend-checks \
  build-and-test \
  build-and-test-account \
  build-and-test-game-session \
  build-and-test-world; do
  assert_job_condition ci.yml "$job" "$required_condition"
done

assert_job_condition runtime-images.yml changes '${{ github.event_name != '\''pull_request'\'' || (!(github.event.action == '\''edited'\'' && github.event.changes.base.ref == null) && !(github.event.action == '\''labeled'\'' && !(((github.event.label.name == '\''preview:priority'\'' && !(github.event.pull_request.base.ref == '\''main'\'' || github.event.pull_request.base.ref == '\''develop'\'')) || (github.event.label.name == '\''run-smoke'\'' && github.event.pull_request.base.ref == '\''develop'\'')) && github.event.pull_request.head.repo.full_name == github.repository && github.event.pull_request.base.repo.full_name == github.repository))) }}'

# Protected bases retain the required Smoke Gate. Stacked/label-only runs have
# an optional context; verified in-flight duplicates use the follower name.
python3 - "$runtime_images_path" <<'PYTHON'
import sys
from pathlib import Path
import yaml

runtime = yaml.load(Path(sys.argv[1]).read_text(), Loader=yaml.BaseLoader)
assert set(runtime["on"]["pull_request"]) == {"types"}
assert "branches" not in runtime["on"]["workflow_run"]
gate = runtime["jobs"]["smoke-gate"]
assert gate["name"] == "${{ github.run_attempt == '1' && needs.changes.result == 'success' && needs.image-meta.result == 'success' && needs.image-meta.outputs.smoke_owner != '' && 'Smoke duplicate follower' || needs.changes.outputs.run_smoke_full == 'held' && 'Smoke waiting for review close' || ((github.event.action != 'labeled' && github.event.pull_request.base.ref == 'main') || (github.event.pull_request.base.ref == 'develop' && needs.changes.result != 'skipped')) && 'Smoke Gate' || 'Optional stacked Smoke' }}"
assert gate["if"] == "${{ always() && github.event_name == 'pull_request' }}"
assert set(gate["needs"]) == {"changes", "image-meta", "pr-local-smoke", "pr-controller-smoke"}
assert "needs.changes.outputs.run_smoke_full == 'true'" in runtime["jobs"]["image-meta"]["if"]
assert "github.rest.repos.createDispatchEvent" not in str(gate)
PYTHON

# Reproduce the metadata-edit sequence structurally: the edit has its own
# concurrency namespace, all runtime construction jobs remain skipped, and no
# dispatch-capable step exists in Smoke Gate. The original event tuple remains
# valid for merge gating while trusted image publication and preview continue
# to require current-base provenance.
python3 - "$runtime_images_path" <<'PY'
from pathlib import Path
import re
import sys

import yaml

runtime_path = Path(sys.argv[1])
runtime = yaml.load(runtime_path.read_text(encoding="utf-8"), Loader=yaml.BaseLoader)

runtime_jobs = runtime["jobs"]
metadata_guard = "github.event.action != 'edited' || github.event.changes.base.ref != null"
for job_name in ("image-meta", "pr-smoke-images", "pr-local-smoke", "pr-controller-smoke"):
    condition = runtime_jobs[job_name].get("if", "")
    if metadata_guard not in condition:
        raise SystemExit(f"{job_name} can run for a metadata-only edited event")

concurrency_group = runtime["concurrency"]["group"]
if "&& format('metadata-{0}', github.run_id) || 'required'" not in concurrency_group:
    raise SystemExit("metadata-only runtime events can cancel substantive runtime builds")

dispatch_condition = runtime_jobs["dispatch-pr-base-refreshes"].get("if", "")
if "github.event_name == 'workflow_run'" not in dispatch_condition:
    raise SystemExit("runtime refresh dispatch is not isolated from pull-request metadata events")

# Each PR run has its own workflow group; the PR build jobs cancel the older
# build per PR. Typed refreshes group by their exact tuple; a dispatch missing
# any tuple field gets a unique run namespace.
pull_request_selector = "format('pr-{0}-run-{1}', github.event.pull_request.number, github.run_id)"
if pull_request_selector not in concurrency_group:
    raise SystemExit("pull_request runtime concurrency must be per PR run")
for job_name in ("pr-smoke-images", "pr-local-smoke", "pr-controller-smoke"):
    # GitHub orders group cancellation by arrival, so a delayed older run could
    # cancel the current one: smoke jobs have no cancelling group, and a
    # superseded comparison skips smoke instead.
    if "concurrency" in runtime_jobs[job_name]:
        raise SystemExit(f"{job_name} must not join a cancelling concurrency group")
    if "needs.image-meta.outputs.head_current == 'true'" not in runtime_jobs[job_name]["if"]:
        raise SystemExit(f"{job_name} must skip a superseded PR comparison")
dispatch_fields = ("pr_number", "base_sha", "head_sha", "merge_sha")
for field in dispatch_fields:
    if f"github.event.client_payload.{field} != ''" not in concurrency_group:
        raise SystemExit(f"typed refresh runtime concurrency must require its {field} identity")
dispatch_selector = "format('pr-{0}-base-{1}-head-{2}-merge-{3}', github.event.client_payload.pr_number, github.event.client_payload.base_sha, github.event.client_payload.head_sha, github.event.client_payload.merge_sha)"
if dispatch_selector not in concurrency_group:
    raise SystemExit("typed refresh runtime concurrency must use its full payload tuple")
if "format('repository-dispatch-run-{0}', github.run_id)" not in concurrency_group:
    raise SystemExit("incomplete typed refresh identity must receive a unique run namespace")
if "github.sha" in concurrency_group.split("github.event_name == 'repository_dispatch'", 1)[-1].split("github.event_name == 'workflow_run'", 1)[0]:
    raise SystemExit("repository_dispatch concurrency must not use the default-branch github.sha")
# Execute the workflow-level selector before its dispatcher can classify a CI
# callback. GitHub rejects queue: max with a cancelling run, so the workflow group never cancels.
assert runtime["concurrency"]["cancel-in-progress"] == "false"
assert runtime["concurrency"]["queue"] == "max", "pending protected publications must not replace each other"

def callback_group(branch, source_id, source_attempt, source_event="pull_request", head="a" * 40):
    values = {
        "github.workflow": "Build Runtime Images",
        "github.event_name": "workflow_run",
        "github.event.workflow_run.event": source_event,
        "github.event.workflow_run.id": source_id,
        "github.event.workflow_run.run_attempt": source_attempt,
        "github.event.workflow_run.head_branch": branch,
        "github.event.workflow_run.head_sha": head,
        "github.event.workflow_run.conclusion": "success",
        "github.ref": "refs/heads/develop",
        "github.run_id": 9000 + source_id,
    }

    def evaluate(match):
        expression = re.sub(r"github(?:\.[A-Za-z_][A-Za-z_0-9]*)+",
                            lambda variable: repr(values.get(variable.group(), "")), match.group(1))
        expression = expression.replace("&&", " and ").replace("||", " or ").replace("null", "None")
        return str(eval(expression, {"__builtins__": {}, "format": lambda pattern, *args: pattern.format(*args)}))

    return re.sub(r"\$\{\{(.*?)\}\}", evaluate, concurrency_group)

for branch in ("main", "develop", "feature/parent"):
    substantive = callback_group(branch, 7001, 1)
    metadata = callback_group(branch, 7002, 1)
    subsequent_attempt = callback_group(branch, 7001, 2)
    active = {}
    # With cancel-in-progress enabled, assigning the same group evicts its
    # earlier run. Interleave both callback orders to retain substantive work.
    for callbacks in (((substantive, "substantive"), (metadata, "metadata")),
                      ((metadata, "metadata"), (substantive, "substantive"))):
        active.clear()
        for group, kind in callbacks:
            active[group] = kind
        assert sorted(active.values()) == ["metadata", "substantive"], "metadata CI callback cancelled substantive runtime reconciliation"
    assert subsequent_attempt not in (substantive, metadata), "CI callback concurrency must bind the source attempt"
    assert callback_group(branch, 7001, 1) == substantive, "duplicate completion callbacks retain their exact source-attempt group"
    assert callback_group(branch, 7003, 1, "push") not in (substantive, metadata), "PR callback must not cancel branch publication"

# One protected commit serializes selection, smoke and publication across
# callbacks, reruns and both protected branches; another commit is separate.
for branch in ("main", "develop"):
    assert callback_group(branch, 7101, 1, "push") == callback_group(branch, 7102, 2, "push"), "protected push publication must serialize one commit"
    assert callback_group(branch, 7101, 1, "push") != callback_group(branch, 7102, 1, "push", "b" * 40), "a different protected commit needs a distinct group"
assert callback_group("main", 7101, 1, "push") == callback_group("develop", 7102, 1, "push"), "both protected branches must serialize the same commit"

PY

run_image_meta_exact_parent_fixture() {
  python3 - "$runtime_images_path" <<'PY'
import json
import subprocess
import sys
from pathlib import Path


workflow_path = Path(sys.argv[1])
workflow_source = workflow_path.read_text(encoding="utf-8")
predicate = (
    ".sha == $merge_sha and (.parents | type) == \"array\" and "
    "(.parents | length) == 2 and .parents[0].sha == $base_sha and "
    ".parents[1].sha == $head_sha"
)
if predicate not in workflow_source:
    raise SystemExit("runtime image metadata must retain the exact ordered-parent predicate")


def sha(prefix, fill):
    return prefix + fill * (40 - len(prefix))


stale_event_base = sha("d253", "a")
current_base = sha("7d995", "b")
head = sha("731", "c")
merge = sha("156", "d")
merge_commit = {
    "sha": merge,
    "parents": [{"sha": current_base}, {"sha": head}],
}


def image_meta_output(event_name, base_sha):
    completed = subprocess.run(
        [
            "jq",
            "-e",
            "--arg",
            "base_sha",
            base_sha,
            "--arg",
            "head_sha",
            head,
            "--arg",
            "merge_sha",
            merge,
            predicate,
        ],
        input=json.dumps(merge_commit),
        text=True,
        capture_output=True,
        check=False,
    )
    if completed.returncode != 0:
        return None
    return {
        "event": event_name,
        "base_sha": base_sha,
        "head_sha": head,
        "merge_sha": merge,
    }


if image_meta_output("pull_request", stale_event_base) is not None:
    raise SystemExit("stale ordinary PR tuple must not produce runtime metadata")
refresh_output = image_meta_output("repository_dispatch", current_base)
if refresh_output is None or refresh_output["event"] != "repository_dispatch":
    raise SystemExit("valid typed refresh tuple must produce runtime metadata")
if refresh_output["base_sha"] != current_base or refresh_output["head_sha"] != head or refresh_output["merge_sha"] != merge:
    raise SystemExit("typed refresh metadata did not preserve the exact current tuple")

PY
}

run_image_meta_exact_parent_fixture

# Execute the dispatcher's production GitHub Script body with mocked GitHub APIs.
# This keeps deduplication behavior tests bound to the code deployed by the
# workflow instead of a second implementation of its matching rules.
node - "$runtime_images_path" <<'NODE'
const assert = require("node:assert/strict");
const { spawnSync } = require("node:child_process");
const workflowPath = process.argv[2];
const extraction = spawnSync("python3", ["-c", String.raw`
import sys
import yaml
from pathlib import Path

workflow = yaml.load(Path(sys.argv[1]).read_text(encoding="utf-8"), Loader=yaml.BaseLoader)
steps = workflow["jobs"]["dispatch-pr-base-refreshes"]["steps"]
step = next(step for step in steps if step.get("name") == "Dispatch exact PR runtime refreshes and preview reconciles")
sys.stdout.write(step["with"]["script"])
`, workflowPath], { encoding: "utf8" });
assert.equal(extraction.status, 0, extraction.stderr);
const dispatcherScript = extraction.stdout;
const AsyncFunction = Object.getPrototypeOf(async function () {}).constructor;

const sha = (letter) => letter.repeat(40);
const repository = "owner/repo";
const baseSha = sha("b");
const createdAt = "2026-01-01T00:00:00Z";
const tupleFor = (number, headLetter, mergeLetter, base = baseSha) => ({
  prNumber: String(number),
  baseRef: "develop",
  baseSha: base,
  headSha: sha(headLetter),
  mergeSha: sha(mergeLetter),
});
const titleFor = (tuple) =>
  `Build Runtime Images pr-${tuple.prNumber} base-${tuple.baseSha} head-${tuple.headSha} merge-${tuple.mergeSha} mode-required`;
const producer = (tuple, event, status, conclusion = null, overrides = {}) => ({
  id: Number(tuple.prNumber) * 100 + (event === "pull_request" ? 1 : 2),
  name: "Build Runtime Images",
  path: ".github/workflows/runtime-images.yml",
  event,
  display_title: titleFor(tuple),
  repository: { full_name: repository },
  head_repository: { full_name: repository },
  head_sha: event === "pull_request" ? tuple.headSha : baseSha,
  pull_requests: event === "pull_request"
    ? [{ number: Number(tuple.prNumber), head: { sha: tuple.headSha } }]
    : [],
  status,
  conclusion,
  created_at: "2026-01-01T00:00:00Z",
  ...overrides,
});
const runsDescending = (event, firstCreatedAt) => Array.from({ length: 100 }, (_, index) => ({
  id: 30000 + index,
  event,
  display_title: `historical unrelated run ${index}`,
  path: ".github/workflows/runtime-images.yml",
  name: "Build Runtime Images",
  repository: { full_name: repository },
  head_repository: { full_name: repository },
  created_at: new Date(Date.parse(firstCreatedAt) - index * 1000).toISOString(),
}));
const assertCompleteRefinementPreservesEligibleInitialRuns = (initialRuns, cutoff, refinedRuns, label) => {
  const createdFloor = Date.parse(cutoff);
  const eligibleIds = initialRuns
    .filter((run) => typeof run?.created_at === "string" && Number.isFinite(Date.parse(run.created_at))
      && Date.parse(run.created_at) >= createdFloor)
    .map((run) => `${run.event}:${run.id}`);
  const refinedIds = new Set(refinedRuns.map((run) => `${run.event}:${run.id}`));
  assert(eligibleIds.every((id) => refinedIds.has(id)),
    `${label} must retain every returned initial run at or after its refinement cutoff`);
};

async function runDispatcher({
  tuples, inventories = {}, apiFailure = null, sourceTuples = [], callback = {},
  branchHeads = {}, branchErrors = {}, pullOverrides = {}, mergeParents = {}, ciEvidence = {},
}) {
  const dispatches = [];
  const errors = [];
  const infos = [];
  const warnings = [];
  const inventoryCalls = [];
  const eventInventoryCalls = new Map();
  const currentBaseSha = tuples[0]?.baseSha ?? baseSha;
  const allTuples = [...tuples, ...sourceTuples];
  const tupleByNumber = new Map(allTuples.map((tuple) => [tuple.prNumber, tuple]));
  const pullRequestFor = (tuple) => ({
    number: Number(tuple.prNumber),
    state: "open",
    base: { ref: tuple.baseRef, repo: { full_name: repository } },
    head: { sha: tuple.headSha, ref: tuple.headRef ?? "feature/ci", repo: { full_name: repository } },
    user: { login: tuple.author ?? "maintainer" },
    labels: Object.hasOwn(tuple, "labels") ? tuple.labels : [],
    mergeable: true,
    mergeable_state: "clean",
    merge_commit_sha: tuple.mergeSha,
    changed_files: 1,
    created_at: createdAt,
  });
  const ciRun = {
    id: 7001, run_attempt: 1, workflow_id: 700,
    name: "CI — Validation", path: ".github/workflows/ci.yml",
    repository: { full_name: repository }, head_repository: { full_name: repository },
    head_branch: "develop", head_sha: currentBaseSha, status: "completed", conclusion: "success", event: "push",
    display_title: `CI — Validation pr-${sourceTuples[0]?.prNumber ?? "101"} base-${sourceTuples[0]?.baseSha ?? baseSha} head-${callback.head_sha ?? currentBaseSha}`,
    ...callback,
  };
  const ciGate = {
    id: 8001, run_id: ciRun.id, run_attempt: ciRun.run_attempt, head_sha: ciRun.head_sha,
    workflow_name: "CI — Validation", name: "Validation Gate", status: "completed", conclusion: "success",
    check_run_url: `https://api.github.com/repos/${repository}/check-runs/8001`,
    steps: [
      { name: "Preserve successful required gate on metadata-only edit", status: "completed", conclusion: "skipped" },
      { name: "Enforce validation success", status: "completed", conclusion: "success" },
    ],
    ...(ciEvidence.gate ?? {}),
  };
  let ciRunReads = 0;
  const ciJobRequests = [];
  const pullListRequests = [];
  const refRequests = [];
  const core = {
    info: (message) => infos.push(message),
    warning: (message) => warnings.push(message),
    error: (message) => errors.push(message),
    setFailed: (message) => errors.push(message),
  };
  const github = {
    rest: {
      git: {
        getRef: async ({ ref }) => {
          refRequests.push(ref);
          if (branchErrors[ref]) throw Object.assign(new Error("fixture branch lookup failed"), { status: branchErrors[ref] });
          return { data: { object: {
            sha: branchHeads[ref] ?? allTuples.find((tuple) => `heads/${tuple.baseRef}` === ref)?.baseSha ??
              callback.head_sha ?? currentBaseSha,
          } } };
        },
      },
      pulls: {
        list: async (request) => {
          pullListRequests.push(request);
          return { data: (request.head ? sourceTuples : tuples)
            .filter((tuple) => request.head || tuple.baseRef === request.base)
            .map(pullRequestFor) };
        },
        get: async ({ pull_number }) => ({ data: {
          ...pullRequestFor(tupleByNumber.get(String(pull_number))),
          ...(pullOverrides[String(pull_number)] ?? {}),
        } }),
        listFiles: async () => ({ data: [{ filename: "services/example/src/Main.java" }] }),
      },
      repos: {
        getCommit: async ({ ref }) => {
          const tuple = allTuples.find((candidate) => candidate.mergeSha === ref);
          return { data: { sha: ref, parents: (mergeParents[ref] ?? [tuple.baseSha, tuple.headSha])
            .map((parent) => ({ sha: parent })) } };
        },
        createDispatchEvent: async (request) => { dispatches.push(request); },
      },
      actions: {
        getWorkflow: async () => ({ data: {
          id: ciRun.workflow_id, path: ".github/workflows/ci.yml", name: "CI — Validation", ...(ciEvidence.workflow ?? {}),
        } }),
        getWorkflowRun: async () => {
          ciRunReads += 1;
          return { data: { ...ciRun, ...(ciEvidence.run ?? {}), ...(ciRunReads > 1 ? ciEvidence.latest ?? {} : {}) } };
        },
        listWorkflowRuns: async (request) => {
          inventoryCalls.push(request);
          if (apiFailure === request.event) throw new Error("fixture API unavailable");
          const callNumber = (eventInventoryCalls.get(request.event) ?? 0) + 1;
          eventInventoryCalls.set(request.event, callNumber);
          const inventory = inventories[request.event] ?? [];
          if (!Array.isArray(inventory) && inventory.malformed) {
            return { data: { malformed: true } };
          }
          const refinement = callNumber > 1 && !Array.isArray(inventory) && Array.isArray(inventory.refined);
          const runs = Array.isArray(inventory)
            ? inventory
            : refinement ? inventory.refined : inventory.initial ?? inventory.runs ?? [];
          const createdMatch = /^(.+)\.\.\*$/.exec(request.created ?? "");
          const createdFloor = createdMatch ? Date.parse(createdMatch[1]) : Number.NaN;
          const filteredRuns = Number.isFinite(createdFloor)
            ? runs.filter((run) => {
              const runCreatedAt = run?.created_at;
              const validTimestamp = typeof runCreatedAt === "string"
                && /^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d{1,3})?Z$/.test(runCreatedAt)
                && Number.isFinite(Date.parse(runCreatedAt));
              return !validTimestamp || Date.parse(runCreatedAt) >= createdFloor;
            })
            : runs;
          const filteredTotalCount = Array.isArray(inventory)
            ? filteredRuns.length
            : refinement
              ? inventory.refinedTotalCount ?? filteredRuns.length
              : inventory.initialTotalCount ?? inventory.total_count ?? filteredRuns.length;
          return { data: { total_count: filteredTotalCount, workflow_runs: filteredRuns.slice((request.page - 1) * 100, request.page * 100) } };
        },
      },
    },
    paginate: async (endpoint, request, map) => {
      if (typeof endpoint === "string") {
        assert.equal(endpoint, "GET /repos/{owner}/{repo}/actions/runs/{run_id}/attempts/{attempt_number}/jobs");
        ciJobRequests.push(request);
        return ciEvidence.jobs ?? [ciGate];
      }
      return map(await endpoint(request));
    },
  };
  const context = {
    repo: { owner: "owner", repo: "repo" },
    payload: {
      repository: { full_name: repository, default_branch: "develop" },
      workflow_run: ciRun,
    },
  };
  const originalDateNow = Date.now;
  const originalSetTimeout = global.setTimeout;
  global.setTimeout = (resolve) => { resolve(); };
  Date.now = () => Date.parse("2026-01-08T00:00:00Z");
  try {
    await new AsyncFunction("github", "context", "core", dispatcherScript)(github, context, core);
  } finally {
    Date.now = originalDateNow;
    global.setTimeout = originalSetTimeout;
  }
  return { dispatches, errors, infos, warnings, inventoryCalls, ciJobRequests, pullListRequests, refRequests };
}

(async () => {
  const tuple = tupleFor(101, "a", "c");
  const runtimeDispatches = (result) => result.dispatches.filter((item) => item.event_type === "pr-runtime-base-refresh");
  const previewDispatches = (result) => result.dispatches.filter((item) => item.event_type === "preview-deploy");
  const source = { ...tuple, headRef: "feature/parent" };
  // Stacked PRs need no Smoke unless preview:priority asks for a preview, so
  // the feature-base child carries the label to keep its refresh path.
  const plainChild = { ...tupleFor(102, "d", "e", source.headSha), baseRef: source.headRef };
  const child = { ...plainChild, labels: [{ name: "preview:priority" }] };
  const prCallback = { event: "pull_request", head_branch: source.headRef, head_sha: source.headSha };
  const plain = await runDispatcher({ tuples: [plainChild], sourceTuples: [source], callback: prCallback });
  assert.deepEqual(runtimeDispatches(plain).map((item) => item.client_payload.pr_number),
    [source.prNumber], "a stacked child without preview:priority needs no Smoke refresh");
  assert.equal(previewDispatches(plain).length, 1, "ordinary feature child has no preview eligibility");
  const reconcile = await runDispatcher({ tuples: [child], sourceTuples: [source], callback: prCallback });
  assert.deepEqual(runtimeDispatches(reconcile).map((item) => item.client_payload.pr_number).sort(),
    [source.prNumber, child.prNumber].sort(), "parent PR CI completion must refresh its own exact tuple and dependent feature-base child");
  for (const candidate of [source, child]) {
    const payload = runtimeDispatches(reconcile).find((item) => item.client_payload.pr_number === candidate.prNumber).client_payload;
    assert.deepEqual(payload, {
      pr_number: candidate.prNumber, base_ref: candidate.baseRef, base_sha: candidate.baseSha,
      head_sha: candidate.headSha, merge_sha: candidate.mergeSha,
    }, "CI callback may dispatch only the independently verified exact source or dependent tuple");
  }
  assert.deepEqual(reconcile.ciJobRequests, [{ owner: "owner", repo: "repo", run_id: 7001, attempt_number: 1, per_page: 100 }],
    "PR callbacks require exact current native CI attempt jobs");
  for (const branch of ["main", "develop", "feature/parent"]) {
    const branchSource = { ...source, headRef: branch, baseRef: branch === "develop" ? "main" : "develop" };
    const dependent = { ...child, baseRef: branch };
    const branchPr = await runDispatcher({
      tuples: [dependent], sourceTuples: [branchSource],
      callback: { ...prCallback, head_branch: branch },
    });
    const protectedHead = ["main", "develop"].includes(branch);
    assert.deepEqual(runtimeDispatches(branchPr).map((item) => item.client_payload.pr_number).sort(),
      (protectedHead ? [branchSource.prNumber] : [branchSource.prNumber, dependent.prNumber]).sort(),
      `${branch} PR callback must preserve source reconciliation and delegate protected dependent fan-out to push`);
    assert.equal(branchPr.pullListRequests.filter((request) => request.base === branch).length, protectedHead ? 0 : 1,
      `${branch} PR callback must skip dependent enumeration only for protected heads`);
    assert.equal(branchPr.pullListRequests.filter((request) => request.head === `owner:${branch}`).length, 1,
      `${branch} PR callback must retain exact source discovery`);
    if (protectedHead) {
      const branchPush = await runDispatcher({
        tuples: [dependent], sourceTuples: [branchSource],
        callback: { event: "push", head_branch: branch, head_sha: branchSource.headSha },
      });
      assert.deepEqual(runtimeDispatches(branchPush).map((item) => item.client_payload.pr_number), [dependent.prNumber],
        `${branch} push callback exclusively owns dependent fan-out`);
      assert.equal(branchPush.pullListRequests.filter((request) => request.base === branch).length, 1);
      assert.equal(branchPush.pullListRequests.filter((request) => request.head).length, 0,
        "protected push callback must not duplicate PR source reconciliation");
    }
  }
  for (const baseRef of ["feature/topic+fix", "feature/@/parent", "feature/世界", "feature/#fragment", "feature/%encoded", "feature/$(literal)"]) {
    const refSource = { ...source, baseRef, headRef: `${baseRef}/child`, labels: [{ name: "preview:priority" }] };
    const refChild = { ...child, baseRef: refSource.headRef };
    const refCallback = { ...prCallback, head_branch: refSource.headRef };
    const args = { tuples: [refChild], sourceTuples: [refSource], callback: refCallback };
    const accepted = await runDispatcher(args);
    assert.deepEqual(runtimeDispatches(accepted).map((item) => item.client_payload.pr_number).sort(),
      [refSource.prNumber, refChild.prNumber].sort(), `${baseRef} must support source and child refresh`);
    assert(accepted.refRequests.includes(`heads/${refSource.headRef}`));
    assert(accepted.refRequests.includes(`heads/${baseRef}`), "source base must use authenticated exact ref proof");
    assert.equal(runtimeDispatches(accepted).find((item) => item.client_payload.pr_number === refSource.prNumber)
      .client_payload.base_ref, baseRef, "valid source base ref must reach typed dispatch unchanged");
    const stale = await runDispatcher({ ...args, branchHeads: { [`heads/${refSource.headRef}`]: sha("f") } });
    assert.equal(stale.dispatches.length, 0, "valid ref syntax cannot bypass current callback branch SHA");
    const missing = await runDispatcher({ ...args, branchErrors: { [`heads/${refSource.headRef}`]: 404 } });
    assert.equal(missing.dispatches.length, 0, "missing callback branch cannot supply refresh proof");
    const staleBase = await runDispatcher({ ...args, branchHeads: { [`heads/${baseRef}`]: sha("f") } });
    assert.deepEqual(runtimeDispatches(staleBase).map((item) => item.client_payload.pr_number), [refChild.prNumber],
      "valid source base ref still requires immutable merge parents matching its current SHA");
    await assert.rejects(runDispatcher({ ...args, branchErrors: { [`heads/${baseRef}`]: 404 } }),
      /fixture branch lookup failed/, "missing source base must fail closed before dispatch");
  }
  const emptyBranch = await runDispatcher({ tuples: [child], callback: { ...prCallback, head_branch: "" } });
  assert.equal(emptyBranch.dispatches.length, 0);
  assert.equal(emptyBranch.refRequests.length, 0, "empty callback branch must be rejected before ref lookup");
  const preservationStep = { name: "Preserve successful required gate on metadata-only edit", status: "completed", conclusion: "skipped" };
  const enforcementStep = { name: "Enforce validation success", status: "completed", conclusion: "success" };
  for (const [label, ciEvidence] of [
    ["metadata preservation executed", { gate: { steps: [{ ...preservationStep, conclusion: "success" }, { ...enforcementStep, conclusion: "skipped" }] } }],
    ["failed metadata preservation", { gate: { steps: [{ ...preservationStep, conclusion: "failure" }, { ...enforcementStep, conclusion: "skipped" }] } }],
    ["missing preservation", { gate: { steps: [enforcementStep] } }],
    ["ambiguous preservation", { gate: { steps: [preservationStep, preservationStep, enforcementStep] } }],
    ["skipped enforcement", { gate: { steps: [preservationStep, { ...enforcementStep, conclusion: "skipped" }] } }],
    ["old native attempt job", { gate: { run_attempt: 2 } }],
    ["wrong native job run", { gate: { run_id: 7002 } }],
    ["wrong native job head", { gate: { head_sha: sha("f") } }],
    ["wrong native job workflow", { gate: { workflow_name: "Other Workflow" } }],
    ["wrong native check repository", { gate: { check_run_url: "https://api.github.com/repos/outsider/repo/check-runs/8001" } }],
    ["missing native gate", { jobs: [] }],
    ["superseded initial attempt", { run: { run_attempt: 2 } }],
    ["attempt superseded after jobs", { latest: { run_attempt: 2 } }],
    ["wrong source repository", { run: { repository: { full_name: "outsider/repo" } } }],
    ["wrong source workflow path", { run: { path: ".github/workflows/other.yml" } }],
    ["wrong source workflow ID", { workflow: { id: 999 } }],
    ["wrong source head", { run: { head_sha: sha("f") } }],
    ["wrong source title", { run: { display_title: "unattributed" } }],
  ]) {
    const excluded = await runDispatcher({ tuples: [child], sourceTuples: [source], callback: prCallback, ciEvidence });
    assert.equal(excluded.dispatches.length, 0, `${label} must exclude source and child runtime/preview reconciliation`);
  }
  const failedSubstantive = await runDispatcher({
    tuples: [child], sourceTuples: [source], callback: { ...prCallback, conclusion: "failure" },
    ciEvidence: { gate: { conclusion: "failure", steps: [preservationStep, { ...enforcementStep, conclusion: "failure" }] } },
  });
  assert.equal(runtimeDispatches(failedSubstantive).length, 2,
    "failed substantive CI remains a reconcile signal requiring each source/child's independent runtime smoke");
  const staleCallback = await runDispatcher({
    tuples: [child], sourceTuples: [source], callback: prCallback,
    branchHeads: { [`heads/${source.headRef}`]: sha("f") },
  });
  assert.equal(staleCallback.dispatches.length, 0, "superseded parent CI callback must not reconcile any tuple");
  const deletedCallbackBranch = await runDispatcher({
    tuples: [child], sourceTuples: [source], callback: prCallback,
    branchErrors: { [`heads/${source.headRef}`]: 404 },
  });
  assert.equal(deletedCallbackBranch.dispatches.length, 0, "deleted callback branch is an obsolete signal without refresh dispatch");
  await assert.rejects(runDispatcher({
    tuples: [child], sourceTuples: [source], callback: prCallback,
    branchErrors: { [`heads/${source.headRef}`]: 503 },
  }), /fixture branch lookup failed/, "other branch API failures must remain visible errors");
  const retargeted = await runDispatcher({
    tuples: [child], sourceTuples: [source], callback: prCallback,
    pullOverrides: { [source.prNumber]: { base: { ref: "feature/retargeted", repo: { full_name: repository } } } },
  });
  assert.deepEqual(runtimeDispatches(retargeted).map((item) => item.client_payload.pr_number), [child.prNumber],
    "source retarget during resolution must not dispatch an old-base source tuple");
  const advancedSource = await runDispatcher({
    tuples: [child], sourceTuples: [source], callback: prCallback,
    pullOverrides: { [source.prNumber]: { head: { sha: sha("f"), ref: source.headRef, repo: { full_name: repository } } } },
  });
  assert.deepEqual(runtimeDispatches(advancedSource).map((item) => item.client_payload.pr_number), [child.prNumber],
    "source completion must never assume its head remains current");
  const wrongSourceParents = await runDispatcher({
    tuples: [child], sourceTuples: [source], callback: prCallback,
    mergeParents: { [source.mergeSha]: [sha("f"), source.headSha] },
  });
  assert.deepEqual(runtimeDispatches(wrongSourceParents).map((item) => item.client_payload.pr_number), [child.prNumber],
    "a current-looking source merge SHA needs immutable exact ordered parents");
  for (const [labels, author, expectedPreviews] of [
    [[], "maintainer", 0],
    [[{ name: "preview:priority" }], "maintainer", 1],
    [[{ name: "preview:priority" }], "renovate[bot]", 0],
    [null, "maintainer", 0],
  ]) {
    const feature = { ...child, labels, author };
    // Use the dependent path alone to isolate preview admission from source reconciliation.
    const featureResult = await runDispatcher({ tuples: [feature], callback: prCallback });
    assert.equal(runtimeDispatches(featureResult).length, labels?.length ? 1 : 0,
      "a stacked PR refreshes its Smoke artifacts only under preview:priority, whoever the author");
    assert.equal(previewDispatches(featureResult).length, expectedPreviews, "preview reconciliation retains canonical priority/bot/label policy");
  }
  // Duplicate refreshes queue behind each other in the receiver's group (they
  // are serialized, not dropped); each skips its build once pr-merge tags exist.
  process.stdout.write("runtime refresh dispatch fixtures passed\n");
})().catch((error) => {
  process.stderr.write(`${error.stack || error}\n`);
  process.exitCode = 1;
});
NODE

require_contains "$runtime_images_path" 'types: [opened, synchronize, reopened, edited, labeled]'
require_contains "$runtime_images_path" 'types: [pr-runtime-base-refresh]'
require_contains "$runtime_images_path" 'repository_dispatch:'
require_contains "$runtime_images_path" "&& format('metadata-{0}', github.run_id) || 'required' }}"
require_contains "$runtime_images_path" '  cancel-in-progress: false'
require_contains "$runtime_images_path" 'run-name: Build Runtime Images '
require_contains "$runtime_images_path" "format('pr-{0}"
require_contains "$runtime_images_path" 'github.event.pull_request.base.sha'
require_contains "$runtime_images_path" 'github.event.pull_request.head.sha'
require_contains "$runtime_images_path" 'github.event.client_payload.base_sha'
require_contains "$runtime_images_path" 'github.event.client_payload.head_sha'
require_contains "$runtime_images_path" 'github.event.client_payload.merge_sha'
require_contains "$runtime_images_path" 'github.sha'
require_contains "$runtime_images_path" 'mode-{4}'
require_contains "$runtime_images_path" 'Runtime PR refresh must run from the repository default branch.'
require_contains "$runtime_images_path" 'Runtime PR refresh base SHA is not the current ${BASE_REF} branch ref.'
require_contains "$runtime_images_path" 'Runtime PR refresh payload is stale, conflicted, fork-owned, closed, or has an invalid merge tuple.'
require_contains "$runtime_images_path" 'Runtime PR refresh merge commit does not have the exact current base/head parents.'
require_contains "$runtime_images_path" 'PR test merge is not yet eligible for the event head and base branch ancestry.'
require_contains "$runtime_images_path" 'GH_TOKEN: ${{ github.token }}'
require_contains "$runtime_images_path" "format('trusted-branch branch-{0} sha-{1}'"
require_contains "$runtime_images_path" "format('base-refresh-only branch-{0} sha-{1} ci-{2}'"
require_contains "$runtime_images_path" '### PR runtime images and applicable full-stack smoke'
require_contains "$runtime_images_path" 'built the PR merge commit and runs full-stack smoke when required by change scope'
assert_job_contains runtime-images.yml dispatch-pr-base-refreshes 'github.event.workflow_run.event == '\''push'\'''
assert_job_contains runtime-images.yml dispatch-pr-base-refreshes 'github.event.workflow_run.status == '\''completed'\'''
assert_job_contains runtime-images.yml dispatch-pr-base-refreshes 'github.event.workflow_run.head_repository.full_name == github.repository'
assert_job_contains runtime-images.yml dispatch-pr-base-refreshes 'contents: write'
assert_job_contains runtime-images.yml dispatch-pr-base-refreshes 'github.rest.git.getRef'
assert_job_contains runtime-images.yml dispatch-pr-base-refreshes 'github.rest.pulls.list'
assert_job_contains runtime-images.yml dispatch-pr-base-refreshes 'github.rest.repos.getCommit'
assert_job_contains runtime-images.yml dispatch-pr-base-refreshes 'actions: read'
assert_job_contains runtime-images.yml dispatch-pr-base-refreshes 'currentBaseRef !== baseBranch'
assert_job_contains runtime-images.yml dispatch-pr-base-refreshes 'parents.length !== 2'
assert_job_contains runtime-images.yml dispatch-pr-base-refreshes 'parents[0] !== baseSha'
assert_job_excludes runtime-images.yml dispatch-pr-base-refreshes '.base.sha'
assert_job_contains runtime-images.yml dispatch-pr-base-refreshes 'pr_number: tuple.prNumber'
assert_job_contains runtime-images.yml dispatch-pr-base-refreshes 'base_sha: tuple.baseSha'
assert_job_contains runtime-images.yml dispatch-pr-base-refreshes 'head_sha: tuple.headSha'
assert_job_contains runtime-images.yml dispatch-pr-base-refreshes 'merge_sha: tuple.mergeSha'
assert_job_contains runtime-images.yml dispatch-pr-base-refreshes 'action: "deploy"'
assert_job_contains runtime-images.yml dispatch-pr-base-refreshes 'preview_domain: "preview.firedevops.net"'
assert_job_contains runtime-images.yml dispatch-pr-base-refreshes '".github/actions/load-workflow-tool-versions/"'
assert_job_excludes runtime-images.yml dispatch-pr-base-refreshes 'packages: write'
assert_job_excludes runtime-images.yml dispatch-pr-base-refreshes 'environment:'
assert_job_excludes runtime-images.yml dispatch-pr-base-refreshes 'secrets.'
assert_job_contains runtime-images.yml pr-local-smoke 'github.event_name == '\''repository_dispatch'\'''
assert_job_contains runtime-images.yml pr-local-smoke 'BASE_SHA="${{ needs.image-meta.outputs.base_sha }}"'
assert_job_contains runtime-images.yml pr-local-smoke 'MERGE_SHA="${{ needs.image-meta.outputs.merge_sha }}"'
assert_job_contains runtime-images.yml pr-controller-smoke 'github.event_name == '\''repository_dispatch'\'''
if grep -Eq '^concurrency:' "$preview_path"; then
  echo "Preview workflow must not cancel an active lifecycle from workflow-level concurrency" >&2
  exit 1
fi
assert_job_contains preview.yml preview-plan "group: preview-readonly-plan-\${{ github.event_name == 'pull_request' && github.event.pull_request.number || github.event.client_payload.pr_number || github.ref }}"
assert_job_contains preview.yml preview-plan 'cancel-in-progress: true'
assert_job_excludes preview.yml preview-plan 'Publish preview lifecycle state'
assert_job_excludes preview.yml preview-plan 'firemud-preview-summary'
assert_job_excludes preview.yml preview-plan 'publish-preview-comment.js'
assert_job_excludes preview.yml preview-plan 'write-preview-summary.sh'
if grep -Eq '^  preview-(deploy|destroy):' "$preview_path"; then
  echo "Preview source workflow must not contain privileged deploy or destroy jobs" >&2
  exit 1
fi
for forbidden in \
  'self-hosted' \
  'environment: pr-preview' \
  'secrets.' \
  'issues: write' \
  'pull-requests: write' \
  'packages: write' \
  'kubectl ' \
  'helm upgrade'; do
  if grep -Fq -- "$forbidden" "$preview_path"; then
    echo "Preview source workflow must not contain privileged source-side content: $forbidden" >&2
    exit 1
  fi
done
require_contains "$preview_path" 'run-name: ${{ github.event_name == '
require_contains "$preview_path" "format('Preview dispatch pr-{0}-base-{1}-head-{2}-merge-{3}', github.event.client_payload.pr_number, github.event.client_payload.base_sha || 'unknown', github.event.client_payload.head_sha, github.event.client_payload.merge_sha || 'unknown')"
require_contains "$preview_path" 'contents: read'
require_contains "$preview_path" 'pull-requests: read'
require_contains "$preview_path" '  pull_request:'
require_contains "$preview_path" 'types: [preview-deploy, preview-destroy]'
require_contains "$preview_path" '      - opened'
require_contains "$preview_path" '      - synchronize'
require_contains "$preview_path" '      - reopened'
require_contains "$preview_path" '      - labeled'
require_contains "$preview_path" '      - unlabeled'
require_contains "$preview_path" '      - edited'
require_contains "$preview_path" 'CLIENT_HEAD_SHA: ${{ github.event.client_payload.head_sha }}'
require_contains "$preview_path" 'CLIENT_BASE_REF: ${{ github.event.client_payload.base_ref }}'
require_contains "$preview_path" 'CLIENT_BASE_SHA: ${{ github.event.client_payload.base_sha }}'
require_contains "$preview_path" 'CLIENT_MERGE_SHA: ${{ github.event.client_payload.merge_sha }}'
require_contains "$preview_path" 'CLIENT_IMAGE_TAG: ${{ github.event.client_payload.image_tag }}'
require_contains "$preview_path" 'CLIENT_PREVIEW_DOMAIN: ${{ github.event.client_payload.preview_domain }}'
if grep -Fq 'workflow_dispatch:' "$preview_path"; then
  echo "Preview source workflow must not expose a branch-selectable workflow_dispatch trigger" >&2
  exit 1
fi
if grep -Eq '^      - closed$' "$preview_path"; then
  echo "Preview source workflow must leave close cleanup to the trusted workflow" >&2
  exit 1
fi
require_contains "$preview_path" 'Check out trusted default branch for preview plan'
require_contains "$preview_path" 'ref: ${{ github.event.repository.default_branch }}'
require_contains "$preview_path" "github.event_name == 'pull_request'"
require_contains "$preview_path" "github.event_name == 'repository_dispatch'"
require_contains "$preview_path" 'github.event.pull_request.head.repo.full_name == github.repository'
require_contains "$preview_path" 'github.event.pull_request.base.repo.full_name == github.repository'
if grep -Fq 'github.event.pull_request.merge_commit_sha' "$preview_path"; then
  echo "Preview source must resolve a fresh REST test merge, not trust the event payload" >&2
  exit 1
fi
require_contains "$preview_path" 'MERGE_RETRY_LIMIT=5'
require_contains "$preview_path" 'Preview merge computation unavailable'
require_contains "$preview_path" 'Stale preview head SHA'
require_contains "$preview_path" '"$CURRENT_BASE_REF" != main && "$CURRENT_BASE_REF" != develop'
require_contains "$preview_path" 'Stale preview dispatch tuple'
require_contains "$preview_path" 'Stale preview image identity'
require_contains "$preview_path" 'Incomplete preview dispatch tuple'
require_contains "$preview_path" '-n "$PLANNED_IMAGE_TAG" ]]; then'

# Execute the preview plan's refresh predicate with the documented minimal
# repository_dispatch payload. A live stacked base must refresh its exact
# merge image even when the dispatch carries no planned tuple.
python3 - "$preview_path" <<'PY'
import shlex
import subprocess
import sys
from pathlib import Path


workflow_path = Path(sys.argv[1])
workflow = workflow_path.read_text(encoding="utf-8")
predicate_start = workflow.index(
    '            if [[ "$EVENT_NAME" == pull_request && "$CURRENT_BASE_REF" != main && "$CURRENT_BASE_REF" != develop ]] ||'
)
predicate_end = workflow.index(
    '\n            if [[ "$ACTION" != deploy ]]; then',
    predicate_start,
)
predicate = workflow[predicate_start:predicate_end]


def refresh_required(event_name, current_base_ref, planned_base_sha="", planned_image_tag=""):
    script = "\n".join(
        [
            "set -euo pipefail",
            f"EVENT_NAME={shlex.quote(event_name)}",
            f"CURRENT_BASE_REF={shlex.quote(current_base_ref)}",
            f"PLANNED_BASE_SHA={shlex.quote(planned_base_sha)}",
            f"PLANNED_IMAGE_TAG={shlex.quote(planned_image_tag)}",
            "BASE_REFRESH_REQUIRED=false",
            predicate,
            'printf \'%s\\n\' "$BASE_REFRESH_REQUIRED"',
        ]
    )
    completed = subprocess.run(
        ["bash", "-c", script],
        text=True,
        capture_output=True,
        check=False,
    )
    if completed.returncode != 0:
        raise SystemExit(
            f"preview refresh predicate failed: {completed.stderr.strip()}"
        )
    return completed.stdout.strip()


if refresh_required("repository_dispatch", "feature/parent") != "true":
    raise SystemExit(
        "minimal repository_dispatch payload must refresh a live stacked base image"
    )
if refresh_required("repository_dispatch", "develop") != "false":
    raise SystemExit("ordinary develop previews must continue reusing base images")
if refresh_required("pull_request", "feature/parent") != "true":
    raise SystemExit("a native PR run on a stacked base must refresh its merge images")
if refresh_required("pull_request", "develop") != "false":
    raise SystemExit("a native PR run on develop must not request a refresh")
if refresh_required(
    "repository_dispatch", "develop", "a" * 40, "base-image"
) != "true":
    raise SystemExit("planned image refresh must remain enabled for ordinary bases")
PY

assert_job_contains preview.yml preview-plan 'resolve-preview-image-tag.sh'
assert_job_contains preview.yml preview-plan 'Expected the tested PR merge tag or immutable base SHA.'
assert_job_contains preview.yml preview-plan '"$MERGE_SHA" "$PR_NUMBER" "$BASE_SHA"'
assert_job_contains preview.yml preview-plan 'pr-merge-${MERGE_SHA}'
require_contains "$ROOT_DIR/dev-tools/hosted/preview/resolve-preview-image-tag.sh" 'expected_file_count'
require_contains "$ROOT_DIR/dev-tools/hosted/preview/resolve-preview-image-tag.sh" 'current_merge_sha'
require_contains "$ROOT_DIR/dev-tools/hosted/preview/resolve-preview-image-tag.sh" 'refusing to select base images'
assert_job_contains preview.yml preview-plan 'preview.firedevops.net'
assert_job_contains preview.yml preview-render 'runs-on: ubuntu-latest'
assert_job_contains preview.yml preview-render "needs.preview-plan.outputs.action == 'deploy'"
assert_job_contains preview.yml preview-render 'ref: refs/pull/${{ needs.preview-plan.outputs.pr_number }}/merge'
assert_job_contains preview.yml preview-render 'fetch-depth: 2'
assert_job_contains preview.yml preview-render 'expected_merge_parents="$MERGE_SHA $BASE_SHA $HEAD_SHA"'
assert_job_contains preview.yml preview-render 'The checked-out merge ref is not the planned two-parent merge'
assert_job_contains preview.yml preview-render 'forbidden = {'
assert_job_contains preview.yml preview-render 'render contains forbidden object not in explicit exclusion allowlist'
assert_job_contains preview.yml preview-render 'validate-preview-artifact.py'
assert_job_contains preview.yml preview-render 'sanitize "$filtered" "$sanitized"'
for binding in manifestSha256 repository sourceRunId prNumber baseSha headSha mergeSha imageTag hostname; do
  assert_job_contains preview.yml preview-render "$binding"
done
assert_job_contains preview.yml preview-render 'if $event == "repository_dispatch" then {action:$action}'
assert_job_contains preview.yml preview-render 'name: preview-render-pr-${{ needs.preview-plan.outputs.pr_number }}-${{ needs.preview-plan.outputs.head_sha }}'
assert_job_contains preview.yml preview-destroy-intent 'runs-on: ubuntu-latest'
assert_job_contains preview.yml preview-destroy-intent "github.event_name == 'repository_dispatch'"
assert_job_contains preview.yml preview-destroy-intent "needs.preview-plan.outputs.action == 'destroy'"
assert_job_contains preview.yml preview-destroy-intent '--arg event repository_dispatch'
assert_job_contains preview.yml preview-destroy-intent 'schemaVersion:1,event:$event,action:$action'
assert_job_contains preview.yml preview-destroy-intent 'name: preview-intent-pr-${{ needs.preview-plan.outputs.pr_number }}-${{ needs.preview-plan.outputs.head_sha }}'
assert_job_excludes preview.yml preview-destroy-intent "github.event_name == 'pull_request'"

# The trusted default-branch workflow owns all runtime and identity mutations.
require_contains "$trusted_preview_path" "github.event.workflow_run.head_repository.full_name == github.repository"
require_contains "$trusted_preview_path" "github.event.workflow_run.event == 'pull_request' || github.event.workflow_run.event == 'repository_dispatch'"
require_contains "$trusted_preview_path" "github.event_name == 'pull_request_target' && github.event.action == 'closed'"
require_contains "$trusted_preview_path" 'require_source_field head-branch "$DEFAULT_BRANCH"'
require_contains "$trusted_preview_path" 'preview-(render|intent)-pr-'
require_contains "$trusted_preview_path" 'preview-${ARTIFACT_KIND}-pr-${PR_NUMBER}-${EXPECTED_HEAD_SHA}'
require_contains "$trusted_preview_path" 'metadata_event="$(jq -r'
require_contains "$trusted_preview_path" 'metadata_action="$(jq -r'
require_contains "$trusted_preview_path" 'validate-preview-intent.py'
require_contains "$trusted_preview_path" 'repository="$(jq -r'
require_contains "$trusted_preview_path" '[[ "$repository" == "$GITHUB_REPOSITORY" ]]'
require_contains "$trusted_preview_path" 'base_ref="$(jq -r'
require_contains "$trusted_preview_path" 'Ignoring lifecycle event without the current pull-request test-merge SHA.'
require_contains "$trusted_preview_path" 'expected_merge_image_tag="pr-merge-${merge_sha}"'
require_contains "$trusted_preview_path" 'labels_json="$(jq -c'
require_contains "$trusted_preview_path" 'preview-eligibility.py'
require_contains "$trusted_preview_path" '[[ "$current_head_sha" == "$EXPECTED_HEAD_SHA" ]] || emit_no_action'
require_contains "$trusted_preview_path" 'revalidate-preview-source-binding.sh'
require_contains "$ROOT_DIR/dev-tools/hosted/preview/revalidate-preview-source-binding.sh" 'Preview source binding changed'
require_contains "$trusted_preview_path" 'CLEANUP_STATE=open'
require_contains "$trusted_preview_path" 'RETIRE_IDENTITY=true'
require_contains "$trusted_preview_path" "needs.validate-target.outputs.cleanup_state == 'open'"
require_contains "$trusted_preview_path" '--open-cleanup "$PR_NUMBER" "$EXPECTED_HEAD_SHA"'
require_contains "$trusted_preview_path" '--cleanup "$PR_NUMBER" "$EXPECTED_HEAD_SHA"'
require_contains "$trusted_preview_path" "needs.validate-target.outputs.retire_identity == 'true'"
for job in prepare-runtime deploy-runtime destroy-runtime retire-identity; do
  assert_job_contains hosted-identity-request.yml "$job" 'runs-on:'
  assert_job_contains hosted-identity-request.yml "$job" 'runs-on: ubuntu-latest'
  assert_job_contains hosted-identity-request.yml "$job" 'environment: trusted-hosted-cluster'
done
require_contains "$preview_reconciler_path" 'actions/runs?branch=${DEFAULT_BRANCH}&status=${active_status}&per_page=100'
require_contains "$preview_reconciler_path" 'gh api --paginate --slurp'
require_contains "$preview_reconciler_path" '.display_title == $run_name'
require_contains "$preview_reconciler_path" '"Preview dispatch pr-${pr_number}-base-${base_sha}-head-${head_sha}-merge-${merge_sha}"'
require_contains "$preview_reconciler_path" '"repos/${GITHUB_REPOSITORY}/dispatches"'
require_contains "$preview_reconciler_path" '-f event_type=preview-deploy'
require_contains "$preview_reconciler_path" 'client_payload[head_sha]=${head_sha}'
require_contains "$preview_reconciler_path" 'client_payload[base_ref]=${pr_base_ref}'
require_contains "$preview_reconciler_path" 'client_payload[base_sha]=${base_sha}'
require_contains "$preview_reconciler_path" 'client_payload[merge_sha]=${merge_sha}'
require_contains "$preview_reconciler_path" 'client_payload[image_tag]=${image_tag}'
require_contains "$preview_reconciler_path" 'client_payload[action]=deploy'
require_contains "$preview_reconciler_path" 'dispatch_candidates() {'
require_contains "$preview_reconciler_path" 'candidate_rows="$('
require_contains "$preview_reconciler_path" 'dispatch_candidates <<<"$candidate_rows"'
if python3 - "$preview_reconciler_path" <<'PY'
import re
import sys
from pathlib import Path

workflow = Path(sys.argv[1]).read_text(encoding="utf-8")
if any(re.search(r"\|\s*(?:IFS=[^;]+\s+)?while\b", line) for line in workflow.splitlines()):
    raise SystemExit("preview reconciler must not pipe candidate rows directly into while")
PY
then
  :
else
  echo "Preview reconciler candidate processing must keep dispatch state in the current shell" >&2
  exit 1
fi

if grep -Fq 'desired_image_tag=' "$preview_reconciler_path"; then
  echo "Preview reconciler must not retain an unused desired image tag" >&2
  exit 1
fi
require_contains "$preview_reconciler_path" 'resolve-preview-image-tag.sh'
for annotation in \
  'firemud.dev/last-preview-base-sha' \
  'firemud.dev/last-preview-head-sha' \
  'firemud.dev/last-preview-merge-sha' \
  'firemud.dev/last-preview-image-tag' \
  'firemud.dev/requested-preview-base-sha' \
  'firemud.dev/requested-preview-head-sha' \
  'firemud.dev/requested-preview-merge-sha' \
  'firemud.dev/requested-preview-image-tag'; do
  require_contains "$preview_reconciler_path" "$annotation"
done
require_contains "$preview_reconciler_path" 'mergeable_state'
require_contains "$ROOT_DIR/dev-tools/hosted/preview/revalidate-preview-source-binding.sh" '.mergeable == true'
if grep -Fq 'actions/workflows/preview.yml/dispatches' "$preview_reconciler_path" ||
  grep -Fq 'inputs[ref]=' "$preview_reconciler_path"; then
  echo "Preview reconciler must use typed repository_dispatch from the default branch" >&2
  exit 1
fi
for duplicate in \
  'const isBotAuthored' \
  'const isWorkflowComment' \
  'const isLegacyWorkflowComment' \
  'const commentTimestamp' \
  'const deleteCommentIfPresent'; do
  if grep -Fq "$duplicate" "$preview_path"; then
    echo "Preview workflow must keep shared comment logic in the canonical publisher: $duplicate" >&2
    exit 1
  fi
done
for helper in \
  'function commentTimestamp' \
  'const isBotAuthored' \
  'const isWorkflowComment' \
  'const isLegacyWorkflowComment' \
  'const existing = previewComments.reduce' \
  'async function deleteCommentIfPresent' \
  'markerPolicy === "preserve-reclaimed"' \
  'statePolicy = "manual-any"' \
  'module.exports = { publishPreviewComment };'; do
  require_contains "$preview_comment_publisher_path" "$helper"
done
if grep -Fq 'Clear previous preview summary comments' "$preview_path"; then
  echo "Preview workflow must update the canonical summary instead of clearing it" >&2
  exit 1
fi
require_contains "$trusted_preview_path" 'mode: "deploying"'
require_contains "$trusted_preview_path" 'mode: "success"'
require_contains "$trusted_preview_path" 'mode: "removed"'
for mode in deploying target unavailable success cleanup removed reclaimed failure; do
  require_contains "$ROOT_DIR/dev-tools/hosted/preview/write-preview-summary.sh" "  $mode)"
done
require_contains "$ROOT_DIR/dev-tools/hosted/preview/write-preview-summary.sh" '## ✅ Preview Removed'
require_contains "$ROOT_DIR/dev-tools/hosted/preview/write-preview-summary.sh" '- Web: pending'
require_contains "$ROOT_DIR/dev-tools/hosted/preview/write-preview-summary.sh" '- TCP: pending'
for job in image-meta pr-smoke-images pr-local-smoke; do
  assert_job_condition runtime-images.yml "$job" "$required_condition"
done
assert_job_contains runtime-images.yml pr-local-smoke 'timeout-minutes: 60'

for job in build-base-image build-runtime-images smoke-full; do
  assert_job_contains runtime-images.yml "$job" "github.event_name != 'pull_request'"
done

assert_job_contains runtime-images.yml pr-smoke-images 'build-local-smoke-images.sh'
# The transports test the one built set instead of building their own.
assert_job_excludes runtime-images.yml pr-local-smoke 'build-local-smoke-images.sh'
for job in pr-smoke-images pr-local-smoke; do
  assert_job_contains runtime-images.yml "$job" 'actions/upload-artifact@'
  for forbidden in 'packages: write' 'docker/login-action@' 'push: true' 'type=registry,ref='; do
    assert_job_excludes runtime-images.yml "$job" "$forbidden"
  done
done

require_contains "$pr_image_publisher_path" 'workflow_run:'
require_exact_line "$pr_image_publisher_path" 'permissions: {}'
# shellcheck disable=SC2016 # This assertion intentionally matches a literal GitHub expression.
require_contains "$pr_image_publisher_path" "run-name: Publish PR Runtime Images \${{ github.event.workflow_run.display_title || format('source-run-{0}', github.event.client_payload.source_run_id) }}"
require_contains "$pr_image_publisher_path" "github.event.workflow_run.event == 'pull_request'"
require_contains "$pr_image_publisher_path" "github.event.workflow_run.conclusion == 'success'"
require_contains "$pr_image_publisher_path" 'github.event.workflow_run.head_repository.full_name == github.repository'
require_contains "$pr_image_publisher_path" 'TITLE_PATTERN = re.compile('
require_contains "$pr_image_publisher_path" 'mode-required$'
require_contains "$pr_image_publisher_path" 'actions: read'
require_contains "$pr_image_publisher_path" 'packages: write'
require_contains "$pr_image_publisher_path" '### Trusted PR runtime image publication'
require_contains "$pr_image_publisher_path" 'GitHub displays this run in the default-branch context'
require_contains "$pr_image_publisher_path" 'markdown_code(os.environ['
require_contains "$pr_image_publisher_path" 'from html import escape'
require_contains "$pr_image_publisher_path" '<code>{markdown_code(os.environ['
assert_job_contains publish-pr-runtime-images.yml publish 'contents: read'
# shellcheck disable=SC2016 # These are literal GitHub expression and shell source contracts.
require_contains "$pr_image_publisher_path" 'pr-runtime-images-{image_tag}'
# shellcheck disable=SC2016 # This assertion intentionally matches the unevaluated publisher script.
require_contains "$pr_image_publisher_path" 'docker push "$image"'
# shellcheck disable=SC2016 # These assertions intentionally match unevaluated publisher shell.
require_contains "$pr_image_publisher_path" 'docker manifest inspect "$image"'
require_contains "$pr_image_publisher_path" 'Fixed image tag already exists with the validated source image ID; preserving first publication'
require_contains "$pr_image_publisher_path" 'max_push_attempts=3'
# shellcheck disable=SC2016 # These assertions intentionally match unevaluated publisher shell.
require_contains "$pr_image_publisher_path" 'backoff_seconds=$((5 * 2 ** (push_attempt - 1)))'
# shellcheck disable=SC2016 # This assertion intentionally matches unevaluated publisher shell.
require_contains "$pr_image_publisher_path" 'sleep "$backoff_seconds"'
assert_publish_checkout_configuration "$pr_image_publisher_path"

python3 - "$pr_image_publisher_path" <<'PY'
import os
import re
import sys
import tempfile
import textwrap
from pathlib import Path

if len(sys.argv) != 2:
    raise SystemExit("trusted PR image publisher contract requires one workflow path")
workflow_text = Path(sys.argv[1]).read_text(encoding="utf-8")
matches = list(re.finditer(r"python3 - <<'PY'\n(?P<script>.*?)\n          PY", workflow_text, re.DOTALL))
if len(matches) != 2:
    raise SystemExit("trusted PR image publisher summary script was not found")

script = textwrap.dedent(matches[1].group("script"))
with tempfile.NamedTemporaryFile(mode="r+", encoding="utf-8") as summary_file:
    test_environment = {
        "GITHUB_STEP_SUMMARY": summary_file.name,
        "SOURCE_RUN_ID": "123",
        "SOURCE_RUN_URL": "https://github.example/runs/123",
        "SOURCE_RUN_TITLE": "build `title` <script>&\nnext",
        "SOURCE_HEAD_BRANCH": "feature/`branch` <b>&",
        "SOURCE_HEAD_SHA": "abc123",
        "HEAD_SHA": "abc123",
        "MERGE_SHA": "def456",
        "IMAGE_TAG": "pr-merge-def456",
    }
    previous_environment = os.environ.copy()
    try:
        os.environ.update(test_environment)
        exec(compile(script, "publish-pr-runtime-images-summary", "exec"), {})
    finally:
        os.environ.clear()
        os.environ.update(previous_environment)
    summary_file.seek(0)
    summary = summary_file.read()

if "<code>build `title` &lt;script&gt;&amp; next</code>" not in summary:
    raise SystemExit("trusted PR image publisher did not escape the run title")
if "<code>feature/`branch` &lt;b&gt;&amp;</code>" not in summary:
    raise SystemExit("trusted PR image publisher did not escape the head branch")
if "<script>" in summary:
    raise SystemExit("trusted PR image publisher emitted unescaped HTML")
PY


contract_fixture_dir="$(mktemp -d)"
trap 'rm -rf "$contract_fixture_dir"' EXIT
cat >"$contract_fixture_dir/publisher-checkout-other-job.yml" <<'EOF'
jobs:
  publish:
    steps:
      - uses: actions/checkout@fixture
        with:
          ref: ${{ github.event.repository.default_branch }}
          persist-credentials: false
  other:
    steps:
      - uses: actions/checkout@fixture
EOF
if (assert_publish_checkout_configuration \
  "$contract_fixture_dir/publisher-checkout-other-job.yml" \
  ) 2>"$contract_fixture_dir/publisher-checkout-other-job.error"; then
  echo "assert_publish_checkout_configuration must reject checkout steps in another job" >&2
  exit 1
fi
require_contains "$contract_fixture_dir/publisher-checkout-other-job.error" \
  'workflow must contain exactly one actions/checkout step'
cat >"$contract_fixture_dir/publisher-checkout-only-other-job.yml" <<'EOF'
jobs:
  other:
    steps:
      - uses: actions/checkout@fixture
EOF
if (assert_publish_checkout_configuration \
  "$contract_fixture_dir/publisher-checkout-only-other-job.yml" \
  ) 2>"$contract_fixture_dir/publisher-checkout-only-other-job.error"; then
  echo "assert_publish_checkout_configuration must require the checkout in the publish job" >&2
  exit 1
fi
require_contains "$contract_fixture_dir/publisher-checkout-only-other-job.error" \
  'the workflow checkout must belong to the publish job'
cat >"$contract_fixture_dir/publisher-checkout-wrong-ref.yml" <<'EOF'
jobs:
  publish:
    steps:
      - uses: actions/checkout@fixture
        with:
          ref: refs/heads/main
          persist-credentials: false
EOF
if (assert_publish_checkout_configuration \
  "$contract_fixture_dir/publisher-checkout-wrong-ref.yml" \
  ) 2>"$contract_fixture_dir/publisher-checkout-wrong-ref.error"; then
  echo "assert_publish_checkout_configuration must reject a non-default checkout ref" >&2
  exit 1
fi
require_contains "$contract_fixture_dir/publisher-checkout-wrong-ref.error" \
  'publish checkout must use the repository default branch'
cat >"$contract_fixture_dir/publisher-checkout-string-persist-credentials.yml" <<'EOF'
jobs:
  publish:
    steps:
      - uses: actions/checkout@fixture
        with:
          ref: ${{ github.event.repository.default_branch }}
          persist-credentials: 'false'
EOF
if (assert_publish_checkout_configuration \
  "$contract_fixture_dir/publisher-checkout-string-persist-credentials.yml" \
  ) 2>"$contract_fixture_dir/publisher-checkout-string-persist-credentials.error"; then
  echo "assert_publish_checkout_configuration must reject string false persisted credentials" >&2
  exit 1
fi
require_contains "$contract_fixture_dir/publisher-checkout-string-persist-credentials.error" \
  'publish checkout must disable persisted credentials with boolean false'
for unexpected_key in repository submodules fetch-depth; do
  cat >"$contract_fixture_dir/publisher-checkout-$unexpected_key.yml" <<EOF
jobs:
  publish:
    steps:
      - uses: actions/checkout@fixture
        with:
          ref: \${{ github.event.repository.default_branch }}
          persist-credentials: false
          $unexpected_key: fixture
EOF
  if (assert_publish_checkout_configuration \
    "$contract_fixture_dir/publisher-checkout-$unexpected_key.yml" \
    ) 2>"$contract_fixture_dir/publisher-checkout-$unexpected_key.error"; then
    echo "assert_publish_checkout_configuration must reject $unexpected_key" >&2
    exit 1
  fi
  require_contains "$contract_fixture_dir/publisher-checkout-$unexpected_key.error" \
    'publish checkout must define exactly ref and persist-credentials'
done
cat >"$contract_fixture_dir/ordered-sequence.txt" <<'EOF'
prefix first second suffix
third
EOF
require_ordered_sequence "$contract_fixture_dir/ordered-sequence.txt" first second third
if (require_ordered_sequence "$contract_fixture_dir/ordered-sequence.txt" second first) 2>/dev/null; then
  echo "require_ordered_sequence must preserve within-line ordering" >&2
  exit 1
fi
cat >"$contract_fixture_dir/branch-return.js" <<'EOF'
if (
  examplePredicate ||
  otherPredicate
) {
  const quoted = "{";
  const message = `template text } {
    ${JSON.stringify({ nested: "}" })}
  `;
  return;
}
EOF
require_branch_return "$contract_fixture_dir/branch-return.js" 'examplePredicate ||'
cat >"$contract_fixture_dir/branch-non-return.js" <<'EOF'
if (examplePredicate) {
  notreturn;
}
EOF
if (require_branch_return "$contract_fixture_dir/branch-non-return.js" examplePredicate) 2>/dev/null; then
  echo "require_branch_return must match return as a complete token" >&2
  exit 1
fi

assert_job_excludes runtime-images.yml smoke-full 'pull-requests: write'
if (assert_job_excludes runtime-images.yml missing-job 'pull-requests: write') 2>/dev/null; then
  echo "assert_job_excludes must fail when the requested job is absent" >&2
  exit 1
fi


echo "PR retarget workflow contract checks passed"
