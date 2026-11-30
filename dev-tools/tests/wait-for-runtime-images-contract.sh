#!/usr/bin/env bash
# Behaviour test: the runtime image wait polls GHCR through the shared registry
# helper and stops early when the newest exact producer run failed.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
WAIT="$ROOT_DIR/dev-tools/hosted/shared/wait-for-runtime-images.sh"
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
mkdir -p "$work/bin"

# FAKE_MANIFEST_STATUS: HTTP status for every manifest HEAD (200, 404 or 401).
cat >"$work/bin/curl" <<'SH'
#!/usr/bin/env bash
url="${*: -1}"
case "$url" in
  https://ghcr.io/token) printf '{"token":"fake"}\n' ;;
  */tags/list*) repo="${url#https://ghcr.io/v2/}"; printf '{"name":"%s","tags":[]}\n' "${repo%/tags/list*}" ;;
  */manifests/*)
    service="${url#https://ghcr.io/v2/benhook1013/}"
    service="${service%%/*}"
    if [[ -n "${FAKE_PRESENT_SERVICES:-}" ]]; then
      if [[ " $FAKE_PRESENT_SERVICES " == *" $service "* ]]; then printf 200; else printf 404; fi
    else
      printf '%s' "${FAKE_MANIFEST_STATUS:?}"
    fi
    ;;
  *) exit 7 ;;
esac
SH
# FAKE_PRODUCER / FAKE_NATIVE_PRODUCER: "status conclusion" of the exact typed
# refresh and native PR runs (the native one is newer). FAKE_ACTIVE_PUBLISHER and
# FAKE_ACTIVE_NATIVE make the active-run inventories report a matching run.
cat >"$work/bin/gh" <<'SH'
#!/usr/bin/env bash
tuple="base-$(printf 'b%.0s' {1..40}) head-$(printf 'c%.0s' {1..40}) merge-$(printf 'a%.0s' {1..40}) mode-required"
case "$*" in
  *publish-pr-runtime-images.yml/runs*)
    if [[ -n "${FAKE_ACTIVE_PUBLISHER:-}" ]]; then printf '["Publish PR Runtime Images source-run-1"]\n'; else printf '[]\n'; fi
    exit 0 ;;
  *runtime-images.yml/runs*status=*)
    if [[ -n "${FAKE_ACTIVE_NATIVE:-}" ]]; then printf '["Build Runtime Images pr-7 %s"]\n' "$tuple"; else printf '[]\n'; fi
    exit 0 ;;
  *runtime-images.yml/runs*event=pull_request*) spec="${FAKE_NATIVE_PRODUCER:-}"; created=2026-11-30T00:05:00Z ;;
  *runtime-images.yml/runs*) spec="${FAKE_PRODUCER:-}"; created=2026-11-30T00:00:00Z ;;
  *) exit 0 ;;
esac
[[ -n "$spec" ]] || exit 0
read -r status conclusion <<<"$spec"
title="Build Runtime Images pr-7 $tuple"
[[ -z "${FAKE_PRODUCER_TITLE:-}" ]] || title="$FAKE_PRODUCER_TITLE"
printf '{"display_title":"%s","created_at":"%s","status":"%s","conclusion":"%s"}\n' "$title" "$created" "$status" "$conclusion"
SH
chmod +x "$work/bin/curl" "$work/bin/gh"

merge="$(printf 'a%.0s' {1..40})"
base="$(printf 'b%.0s' {1..40})"
head="$(printf 'c%.0s' {1..40})"
run_wait() {
  PATH="$work/bin:$PATH" GH_TOKEN=x GITHUB_REPOSITORY=benhook1013/FireMUD \
    GHCR_USERNAME=u GHCR_TOKEN=t HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=0 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
    bash "$WAIT" "$merge" "$base" "$head" >"$work/out" 2>&1
}
fail() { echo "FAIL: $*" >&2; cat "$work/out" >&2; exit 1; }

FAKE_MANIFEST_STATUS=200 FAKE_PRODUCER="" run_wait || fail "existing images must pass"
grep -Fq "pr-merge-${merge} exist" "$work/out" || fail "missing success message"

if FAKE_MANIFEST_STATUS=404 FAKE_PRODUCER="completed failure" run_wait; then fail "failed producer must stop the wait"; fi
grep -Fq "ended failure" "$work/out" || fail "missing fail-fast reason"

if FAKE_MANIFEST_STATUS=404 FAKE_PRODUCER="in_progress none" run_wait; then fail "missing images must time out"; fi
grep -Fq "Timed out" "$work/out" || fail "missing timeout reason"

# Both queries count: a newer native run still building outranks an older failed refresh.
if FAKE_MANIFEST_STATUS=404 FAKE_PRODUCER="completed failure" FAKE_NATIVE_PRODUCER="in_progress none" run_wait; then
  fail "missing images must not pass"
fi
grep -Fq "Timed out" "$work/out" || fail "a newer active native run must keep the wait going"

# An active publisher can still finish the set, so a failed producer does not end the wait.
if FAKE_MANIFEST_STATUS=404 FAKE_PRODUCER="completed failure" FAKE_ACTIVE_PUBLISHER=1 run_wait; then
  fail "missing images must not pass"
fi
grep -Fq "Timed out" "$work/out" || fail "an active publisher must keep the wait going"

# dev-demo may pass an explicit tag; only the registry decides.
FAKE_MANIFEST_STATUS=200 PATH="$work/bin:$PATH" GH_TOKEN=x GITHUB_REPOSITORY=benhook1013/FireMUD \
  GHCR_USERNAME=u GHCR_TOKEN=t bash "$WAIT" develop >"$work/out" 2>&1 || fail "an explicit tag must be accepted"

if FAKE_MANIFEST_STATUS=401 FAKE_PRODUCER="completed failure" run_wait; then fail "auth errors must not pass"; fi
grep -Fq "GHCR lookup failed" "$work/out" || fail "auth error must not be read as absence"
grep -Fq "Timed out" "$work/out" || fail "auth error must keep polling to the deadline"
if grep -Fq "ended failure" "$work/out"; then fail "auth error must not trigger the missing-tag exit"; fi

# dev-demo waits for develop: a main build of the same commit does not count.
sha="$(printf 'e%.0s' {1..40})"
if FAKE_MANIFEST_STATUS=404 FAKE_PRODUCER="completed failure" \
  FAKE_PRODUCER_TITLE="Build Runtime Images trusted-branch branch-main sha-$sha" \
  PATH="$work/bin:$PATH" GH_TOKEN=x GITHUB_REPOSITORY=benhook1013/FireMUD GHCR_USERNAME=u GHCR_TOKEN=t \
  HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=0 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 bash "$WAIT" "$sha" >"$work/out" 2>&1; then
  fail "missing develop images must not pass"
fi
grep -Fq "Timed out" "$work/out" || fail "a main failure must not end a develop wait"

if PATH="$work/bin:$PATH" GH_TOKEN=x GITHUB_REPOSITORY=r bash "$WAIT" "not/a-tag" >"$work/out" 2>&1; then
  fail "invalid arguments must be refused"
fi

# A typed refresh skips a complete tag set and holds on a partial one. Run the
# real runtime-images step against the shared registry helper.
python3 - "$ROOT_DIR/.github/workflows/runtime-images.yml" >"$work/published-step.sh" <<'PY'
import sys
import yaml
workflow = yaml.safe_load(open(sys.argv[1], encoding="utf-8"))
step, = (step for step in workflow["jobs"]["image-meta"]["steps"] if step.get("id") == "published")
print(step["run"])
PY
run_published() {
  : >"$work/output"
  (cd "$ROOT_DIR" && PATH="$work/bin:$PATH" GHCR_USERNAME=u GHCR_TOKEN=t MERGE_SHA="$merge" BASE_SHA="$base" HEAD_SHA="$head" \
    GH_TOKEN=x GITHUB_REPOSITORY=benhook1013/FireMUD PR_PUBLICATION_SETTLE_SECONDS=0 \
    GITHUB_OUTPUT="$work/output" bash "$work/published-step.sh") >"$work/out" 2>&1
}
all_services="account-service automation-scripting-service entity-management-service game-design-service game-logic-service game-session-service logging-admin-service social-groups-service spring-cloud-gateway tcp-proxy-service world-management-service backup-verifier"
FAKE_PRESENT_SERVICES="${all_services% backup-verifier}" run_published && fail "a set missing backup-verifier is partial"
grep -Fq "Partial PR runtime publication" "$work/out" || fail "missing backup-verifier must reach the manual hold"
[[ ! -s "$work/output" ]] || fail "a set missing backup-verifier must not report a state"
FAKE_PRESENT_SERVICES="$all_services" run_published || fail "complete tag set must skip cleanly"
grep -Fxq skip_build=true "$work/output" || fail "complete tag set must skip the build"
FAKE_PRESENT_SERVICES=none-present run_published || fail "absent tag set must build"
grep -Fxq skip_build=false "$work/output" || fail "absent tag set must not skip"
FAKE_ACTIVE_NATIVE=1 FAKE_PRESENT_SERVICES=none-present run_published || fail "an active PR build must skip cleanly"
grep -Fxq skip_build=true "$work/output" || fail "an active PR build of the same merge must skip the refresh build"
FAKE_ACTIVE_PUBLISHER=1 PR_PUBLICATION_SETTLE_MAX_SECONDS=0 FAKE_PRESENT_SERVICES="account-service" run_published &&
  fail "the settle budget bounds waiting on an active publisher"
if FAKE_PRESENT_SERVICES="account-service tcp-proxy-service" run_published; then
  fail "a partial tag set must fail as a manual hold"
fi
grep -Fq "Partial PR runtime publication" "$work/out" || fail "missing manual-hold diagnostic"
[[ ! -s "$work/output" ]] || fail "a partial tag set must not report a publication state"

echo "wait-for-runtime-images contract passed"
