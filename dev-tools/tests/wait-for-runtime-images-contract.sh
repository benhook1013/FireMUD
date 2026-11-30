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
  */manifests/*) printf '%s' "${FAKE_MANIFEST_STATUS:?}" ;;
  *) exit 7 ;;
esac
SH
# FAKE_PRODUCER: "status conclusion" of the newest exact run, or empty.
cat >"$work/bin/gh" <<'SH'
#!/usr/bin/env bash
[[ -n "${FAKE_PRODUCER:-}" && "$*" == *runtime-images.yml/runs* ]] || exit 0
read -r status conclusion <<<"$FAKE_PRODUCER"
printf '{"display_title":"Build Runtime Images secure-pr-artifact pr-7 base-%s head-%s merge-%s mode-required","created_at":"2026-11-30T00:00:00Z","status":"%s","conclusion":"%s"}\n' \
  "$(printf 'b%.0s' {1..40})" "$(printf 'c%.0s' {1..40})" "$(printf 'a%.0s' {1..40})" "$status" "$conclusion"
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

if PATH="$work/bin:$PATH" GH_TOKEN=x GITHUB_REPOSITORY=r bash "$WAIT" not-a-sha >"$work/out" 2>&1; then
  fail "invalid arguments must be refused"
fi

echo "wait-for-runtime-images contract passed"
