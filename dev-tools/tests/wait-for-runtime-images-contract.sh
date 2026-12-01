#!/usr/bin/env bash
# Behaviour test: the runtime image wait polls GHCR through the shared registry
# helper until every tag exists or the timeout passes.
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
[[ -z "${CURL_LOG:-}" ]] || printf '%s\n' "$url" >>"$CURL_LOG"
bearer=""
for arg in "$@"; do [[ "$arg" != "Authorization: Bearer "* ]] || bearer="${arg#Authorization: Bearer }"; done
case "$url" in
  https://ghcr.io/token)
    # Each exchange can issue a fresh bearer when FAKE_TOKEN_COUNTER is set.
    if [[ -n "${FAKE_TOKEN_COUNTER:-}" ]]; then
      count=$(( $(cat "$FAKE_TOKEN_COUNTER" 2>/dev/null || echo 0) + 1 ))
      printf '%s' "$count" >"$FAKE_TOKEN_COUNTER"
      printf '{"token":"fake-%s"}\n' "$count"
    else
      printf '{"token":"fake"}\n'
    fi
    ;;
  */tags/list*) repo="${url#https://ghcr.io/v2/}"; printf '{"name":"%s","tags":[]}\n' "${repo%/tags/list*}" ;;
  */manifests/*)
    service="${url#https://ghcr.io/v2/benhook1013/}"
    service="${service%%/*}"
    # Every lookup must ask for the exact merge tag.
    [[ -z "${FAKE_EXPECT_TAG:-}" || "${url##*/manifests/}" == "$FAKE_EXPECT_TAG" ]] || exit 7
    if [[ -n "${FAKE_LATE_SERVICE:-}" && "$service" == "$FAKE_LATE_SERVICE" && ! -e "$FAKE_LATE_MARKER" ]]; then
      # Record the bearer the late answer rejected.
      printf '%s' "$bearer" >"$FAKE_LATE_MARKER"
      printf '%s' "${FAKE_LATE_STATUS:-404}"
    elif [[ "${FAKE_LATE_STATUS:-}" == 401 && "$service" == "${FAKE_LATE_SERVICE:-}" && "$bearer" == "$(cat "$FAKE_LATE_MARKER")" ]]; then
      printf 401
    elif [[ -n "${FAKE_PRESENT_SERVICES:-}" ]]; then
      if [[ " $FAKE_PRESENT_SERVICES " == *" $service "* ]]; then printf 200; else printf 404; fi
    else
      printf '%s' "${FAKE_MANIFEST_STATUS:?}"
    fi
    ;;
  *) exit 7 ;;
esac
SH
# The wait and the refresh check read only GHCR; gh must never be needed.
cat >"$work/bin/gh" <<'SH'
#!/usr/bin/env bash
echo "unexpected gh call: $*" >&2
exit 9
SH
chmod +x "$work/bin/curl" "$work/bin/gh"

merge="$(printf 'a%.0s' {1..40})"
base="$(printf 'b%.0s' {1..40})"
head="$(printf 'c%.0s' {1..40})"
export FAKE_EXPECT_TAG="pr-merge-${merge}"
run_wait() {
  PATH="$work/bin:$PATH" GH_TOKEN=x GITHUB_REPOSITORY=benhook1013/FireMUD \
    GHCR_USERNAME=u GHCR_TOKEN=t HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=0 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
    bash "$WAIT" "$merge" "$base" "$head" >"$work/out" 2>&1
}
fail() { echo "FAIL: $*" >&2; cat "$work/out" >&2; exit 1; }

FAKE_MANIFEST_STATUS=200 run_wait || fail "existing images must pass"
grep -Fq "pr-merge-${merge} exist" "$work/out" || fail "missing success message"

# One rule: wait until every tag exists or the timeout passes.
if FAKE_MANIFEST_STATUS=404 run_wait; then fail "missing images must time out"; fi
grep -Fq "Timed out" "$work/out" || fail "missing timeout reason"

if FAKE_MANIFEST_STATUS=401 run_wait; then fail "auth errors must not pass"; fi
grep -Fq "GHCR lookup failed" "$work/out" || fail "auth error must not be read as absence"
grep -Fq "Timed out" "$work/out" || fail "auth error must keep polling to the deadline"

# Every required image counts, including backup-verifier for a PR merge.
all_services="account-service automation-scripting-service entity-management-service game-design-service game-logic-service game-session-service logging-admin-service social-groups-service spring-cloud-gateway tcp-proxy-service world-management-service backup-verifier"
FAKE_PRESENT_SERVICES="$all_services" run_wait || fail "a complete PR set must pass"
for absent in world-management-service backup-verifier; do
  if FAKE_PRESENT_SERVICES="${all_services/$absent/}" run_wait; then fail "a set missing $absent must not pass"; fi
done

# A missing image is looked up again on a later poll until it appears.
if ! FAKE_MANIFEST_STATUS=200 FAKE_LATE_SERVICE=world-management-service FAKE_LATE_MARKER="$work/late" \
  PATH="$work/bin:$PATH" GH_TOKEN=x GITHUB_REPOSITORY=benhook1013/FireMUD GHCR_USERNAME=u GHCR_TOKEN=t \
  HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=30 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 timeout 20 \
  bash "$WAIT" "$merge" "$base" "$head" >"$work/out" 2>&1; then
  fail "a set completed on a later poll must pass"
fi
[[ -e "$work/late" ]] || fail "the late image was never looked up"

# A rejected registry token is retried with a fresh exchange on a later poll.
rm -f "$work/late"
if ! FAKE_MANIFEST_STATUS=200 FAKE_LATE_SERVICE=account-service FAKE_LATE_STATUS=401 FAKE_LATE_MARKER="$work/late" \
  FAKE_TOKEN_COUNTER="$work/token-count" \
  PATH="$work/bin:$PATH" GH_TOKEN=x GITHUB_REPOSITORY=benhook1013/FireMUD GHCR_USERNAME=u GHCR_TOKEN=t \
  HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=30 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 timeout 20 \
  bash "$WAIT" "$merge" "$base" "$head" >"$work/out" 2>&1; then
  fail "a wait must recover after one rejected token"
fi
grep -Fq "GHCR lookup failed; retrying." "$work/out" || fail "the rejected token must be retried"
[[ "$(cat "$work/token-count")" -ge 2 ]] || fail "a rejected bearer must be replaced by a fresh exchange"

# The one-SHA develop wait reads the plain SHA tag for the 11 services only.
run_develop_wait() {
  PATH="$work/bin:$PATH" GH_TOKEN=x GITHUB_REPOSITORY=benhook1013/FireMUD FAKE_EXPECT_TAG="$base" \
    GHCR_USERNAME=u GHCR_TOKEN=t HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=0 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
    bash "$WAIT" "$base" >"$work/out" 2>&1
}
FAKE_PRESENT_SERVICES="${all_services% backup-verifier}" run_develop_wait || fail "a develop set without backup-verifier must pass"
grep -Fq "All runtime images for ${base} exist" "$work/out" || fail "missing develop success message"
if FAKE_PRESENT_SERVICES="${all_services/world-management-service/}" run_develop_wait; then
  fail "a develop set missing a service must not pass"
fi

# Missing credentials fail at once instead of polling to the timeout.
if PATH="$work/bin:$PATH" GH_TOKEN=x GITHUB_REPOSITORY=benhook1013/FireMUD GHCR_USERNAME='' GHCR_TOKEN='' \
  PREVIEW_GHCR_USERNAME='' PREVIEW_GHCR_TOKEN='' timeout 10 bash "$WAIT" "$merge" "$base" "$head" >"$work/out" 2>&1; then
  fail "missing credentials must fail"
fi
grep -Fq "GHCR_USERNAME and GHCR_TOKEN" "$work/out" || fail "missing credential diagnostic"

# Mutable aliases such as develop are refused before any registry request.
: >"$work/curl-calls"
if FAKE_MANIFEST_STATUS=200 CURL_LOG="$work/curl-calls" PATH="$work/bin:$PATH" GH_TOKEN=x \
  GITHUB_REPOSITORY=benhook1013/FireMUD GHCR_USERNAME=u GHCR_TOKEN=t timeout 10 bash "$WAIT" develop "$base" "$head" >"$work/out" 2>&1; then
  fail "a mutable tag must be refused"
fi
grep -Fq "arguments must be 40-character hexadecimal SHAs" "$work/out" || fail "missing argument diagnostic"
[[ ! -s "$work/curl-calls" ]] || fail "argument validation must precede registry access"

# A typed refresh builds only when no pr-merge tag exists. Run the real
# runtime-images step against the shared registry helper.
python3 - "$ROOT_DIR/.github/workflows/runtime-images.yml" >"$work/published-step.sh" <<'PY'
import sys
import yaml
workflow = yaml.safe_load(open(sys.argv[1], encoding="utf-8"))
step, = (step for step in workflow["jobs"]["image-meta"]["steps"] if step.get("id") == "published")
print(step["run"])
PY
run_published() {
  : >"$work/output"
  (cd "$ROOT_DIR" && PATH="$work/bin:$PATH" GHCR_USERNAME=u GHCR_TOKEN=t MERGE_SHA="$merge" \
    GITHUB_OUTPUT="$work/output" bash "$work/published-step.sh") >"$work/out" 2>&1
}
FAKE_PRESENT_SERVICES=none-present run_published || fail "absent tag set must build"
grep -Fxq skip_build=false "$work/output" || fail "absent tag set must build"
FAKE_PRESENT_SERVICES="$all_services" run_published || fail "complete tag set must skip cleanly"
grep -Fxq skip_build=true "$work/output" || fail "complete tag set must skip the build"
grep -Fq "already exist; skipping the rebuild" "$work/out" || fail "complete tag set must report completion"
if grep -Fq "Partial PR runtime publication" "$work/out"; then fail "a complete tag set is not partial"; fi
for present in "${all_services% backup-verifier}" "account-service tcp-proxy-service"; do
  FAKE_PRESENT_SERVICES="$present" run_published || fail "a partial set must not fail the refresh"
  grep -Fxq skip_build=true "$work/output" || fail "a rebuild cannot complete a partial set"
  grep -Fq "Partial PR runtime publication" "$work/out" || fail "missing partial-set warning"
done

echo "wait-for-runtime-images contract passed"
