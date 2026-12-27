#!/usr/bin/env bash
# Behaviour test: a playtest release names exact, matching images and its pointer never moves back.
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
PUBLISH="$ROOT_DIR/dev-tools/hosted/playtest/publish-release.sh"
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
mkdir -p "$work/bin" "$work/repo"

cat >"$work/bin/docker" <<'SH'
#!/usr/bin/env bash
set -euo pipefail
[[ "$1" == buildx ]] || exit 90
case "$2" in
  build)
    while (($#)); do
      case "$1" in --metadata-file) meta="$2" ;; --tag) tag="$2" ;; --label) label="$2" ;; esac
      last="$1"; shift
    done
    [[ "$label" == "net.firedevops.firemud.play.source=$HEAD_SHA" && "$tag" == *":$HEAD_SHA" ]] || exit 91
    printf '{"containerimage.digest":"sha256:%s"}' "$(printf '%s' "$tag" | sha256sum | cut -d' ' -f1)" >"$meta"
    [[ "$tag" != *playable-release* ]] || cp "$last/release.json" "$last/web-client" "$FAKE_OUT/"
    ;;
  imagetools)
    if [[ "$3" == create ]]; then printf '%s\n' "${*: -1}" >"$FAKE_OUT/pointer"; exit 0; fi
    if [[ "$4" == *:develop ]]; then
      [[ -n "${FAKE_POINTER:-}" ]] || { echo "${FAKE_POINTER_ERROR:-ERROR: not found}" >&2; exit 1; }
      printf '{"config":{"Labels":{"net.firedevops.firemud.play.source":"%s"}}}\n' "$FAKE_POINTER"
    else
      printf '{"linux/amd64":{"config":{"Labels":{"net.firedevops.firemud.play.source":"%s"}}}}\n' "$FAKE_SERVICE_SOURCE"
    fi
    ;;
  *) exit 92 ;;
esac
SH
chmod +x "$work/bin/docker"

cd "$work/repo"
git init -q
commit() { git -c user.name=t -c user.email=t@example.invalid -c commit.gpgsign=false commit -q --allow-empty -m "$1"; git rev-parse HEAD; }
older="$(commit older)"; middle="$(commit middle)"; newer="$(commit newer)"
git checkout -q "$middle"

digest="sha256:$(printf 'a%.0s' {1..64})"
RUNTIME_DIGESTS="$(jq -nc --arg d "$digest" '["account-service","automation-scripting-service","entity-management-service","game-design-service","game-logic-service","game-session-service","logging-admin-service","social-groups-service","spring-cloud-gateway","tcp-proxy-service","world-management-service"] | map({(.): $d}) | add')"
export RUNTIME_DIGESTS HEAD_SHA="$middle" FAKE_OUT="$work/out" FAKE_SERVICE_SOURCE="$middle"
run() { GITHUB_OUTPUT="$FAKE_OUT/output" PATH="$work/bin:$PATH" bash "$PUBLISH" "$1" >>"$work/log" 2>&1; }
images() { rm -rf "$FAKE_OUT"; mkdir "$FAKE_OUT"; : >"$work/log"; run images; }
publish() { images && RELEASE_DIGEST="$(cut -d= -f2 "$FAKE_OUT/output")" run current; }
die() { echo "$1" >&2; cat "$work/log" >&2; exit 1; }

images || die "the images must publish"
[[ ! -e "$FAKE_OUT/pointer" ]] || die "an unsigned release must not become current"
if RELEASE_DIGEST='' run current; then die "a release without a digest must not become current"; fi
publish || die "the first release must publish"
[[ -f "$FAKE_OUT/pointer" ]] || die "the first release must become current"
[[ "digest=$(cut -d@ -f2 "$FAKE_OUT/pointer")" == "$(cat "$FAKE_OUT/output")" ]] || die "the current release must be the one to sign"
jq -e --arg commit "$middle" --arg digest "$digest" '
  .schema == "firemud-playable-release/v1" and .commit == $commit and (.images | length) == 11
  and .images["account-service"] == "ghcr.io/benhook1013/account-service@" + $digest
  and (.images | has("account-jwt-materializer") and has("firemud-game-session-migration-driver"))
  and (.images | has("logging-admin-service") or has("firemud-web-client") | not)
  and all(.images[]; test("@sha256:[0-9a-f]{64}$"))' "$FAKE_OUT/release.json" >/dev/null || die "wrong release file"
grep -qE '^ghcr\.io/benhook1013/firemud-web-client@sha256:[0-9a-f]{64}$' "$FAKE_OUT/web-client" || die "wrong page image"

FAKE_POINTER="$older" publish || die "a newer release must publish"
[[ -f "$FAKE_OUT/pointer" ]] || die "a newer release must become current"
FAKE_POINTER="$newer" publish || die "an older run must end quietly"
[[ ! -e "$FAKE_OUT/pointer" ]] || die "an older run must not replace a newer release"
if FAKE_POINTER_ERROR='ERROR: 503' publish; then die "an unreadable pointer must stop the run"; fi
[[ ! -e "$FAKE_OUT/pointer" ]] || die "an unreadable pointer must not be replaced"
if FAKE_SERVICE_SOURCE="$older" publish; then die "an image from another commit must be refused"; fi
[[ ! -e "$FAKE_OUT/release.json" ]] || die "a mixed release must not be published"

echo "Playtest release contract passed"
