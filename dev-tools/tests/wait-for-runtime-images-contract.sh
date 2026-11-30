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
# FAKE_PRODUCER: "status conclusion" of the newest exact run, or empty.
cat >"$work/bin/gh" <<'SH'
#!/usr/bin/env bash
[[ -n "${FAKE_PRODUCER:-}" && "$*" == *runtime-images.yml/runs* ]] || exit 0
read -r status conclusion <<<"$FAKE_PRODUCER"
title="Build Runtime Images pr-7 base-$(printf 'b%.0s' {1..40}) head-$(printf 'c%.0s' {1..40}) merge-$(printf 'a%.0s' {1..40}) mode-required"
[[ -z "${FAKE_PRODUCER_TITLE:-}" ]] || title="$FAKE_PRODUCER_TITLE"
printf '{"display_title":"%s","created_at":"2026-11-30T00:00:00Z","status":"%s","conclusion":"%s"}\n' "$title" "$status" "$conclusion"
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

if PATH="$work/bin:$PATH" GH_TOKEN=x GITHUB_REPOSITORY=r bash "$WAIT" not-a-sha >"$work/out" 2>&1; then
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
  (cd "$ROOT_DIR" && PATH="$work/bin:$PATH" GHCR_USERNAME=u GHCR_TOKEN=t MERGE_SHA="$merge" PR_PUBLICATION_SETTLE_SECONDS=0 \
    GITHUB_OUTPUT="$work/output" bash "$work/published-step.sh") >"$work/out" 2>&1
}
all_services="account-service automation-scripting-service entity-management-service game-design-service game-logic-service game-session-service logging-admin-service social-groups-service spring-cloud-gateway tcp-proxy-service world-management-service backup-verifier"
FAKE_PRESENT_SERVICES="${all_services% backup-verifier}" run_published && fail "a set missing backup-verifier is partial"
FAKE_PRESENT_SERVICES="$all_services" run_published || fail "complete tag set must skip cleanly"
grep -Fxq already_published=true "$work/output" || fail "complete tag set must mark already_published"
FAKE_PRESENT_SERVICES=none-present run_published || fail "absent tag set must build"
grep -Fxq already_published=false "$work/output" || fail "absent tag set must not skip"
if FAKE_PRESENT_SERVICES="account-service tcp-proxy-service" run_published; then
  fail "a partial tag set must fail as a manual hold"
fi
grep -Fq "Partial PR runtime publication" "$work/out" || fail "missing manual-hold diagnostic"
[[ ! -s "$work/output" ]] || fail "a partial tag set must not report a publication state"

echo "wait-for-runtime-images contract passed"
