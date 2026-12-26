#!/usr/bin/env bash
# Publish the images only the playtest needs, then one small image that holds release.json: the
# exact digest of everything a playtest server installs for one develop commit.
# Runs after the service images of that commit passed Smoke. Needs a full-history checkout of it.
set -euo pipefail

registry=ghcr.io/benhook1013
label=net.firedevops.firemud.play.source
playable=(
  account-service automation-scripting-service entity-management-service game-design-service
  game-logic-service game-session-service spring-cloud-gateway tcp-proxy-service world-management-service
)

fail() { echo "publish-release: $*" >&2; exit 1; }

[[ "${HEAD_SHA:-}" =~ ^[0-9a-f]{40}$ ]] || fail "HEAD_SHA must be a full commit"
[[ "$(git rev-parse HEAD)" == "$HEAD_SHA" ]] || fail "the checkout is not at HEAD_SHA"
[[ -n "${RUNTIME_DIGESTS:-}" ]] || fail "RUNTIME_DIGESTS is missing"

work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
images='{}'

add() {
  local name="$1" reference="$2"
  [[ "$reference" =~ ^ghcr\.io/benhook1013/[a-z0-9-]+@sha256:[0-9a-f]{64}$ ]] || fail "no exact digest for $name"
  images="$(jq -c --arg name "$name" --arg reference "$reference" '. + {($name): $reference}' <<<"$images")"
}

build() {
  local name="$1" dockerfile="$2" context="$3"
  docker buildx build --push --provenance=false --sbom=false --label "$label=$HEAD_SHA" \
    --metadata-file "$work/$name.json" --file "$dockerfile" --tag "$registry/$name:$HEAD_SHA" "$context"
  add "$name" "$registry/$name@$(jq -er '."containerimage.digest"' "$work/$name.json")"
}

for service in "${playable[@]}"; do
  digest="$(jq -er --arg service "$service" '.[$service]' <<<"$RUNTIME_DIGESTS")" || fail "no digest for $service"
  source="$(docker buildx imagetools inspect "$registry/$service@$digest" --format '{{json .Image}}' |
    jq -r --arg label "$label" '(.config // .["linux/amd64"].config).Labels[$label] // empty')"
  [[ "$source" == "$HEAD_SHA" ]] || fail "$service was not built from $HEAD_SHA"
  add "$service" "$registry/$service@$digest"
done
build account-jwt-materializer k8s/account-jwt-materializer/Dockerfile .
build firemud-game-session-migration-driver k8s/game-session-migration-driver/Dockerfile .
installer_images="$images"
build firemud-web-client web-client/Dockerfile .
# The install tool accepts only its own images, so the web page's image travels beside its file.
jq -er '."firemud-web-client"' <<<"$images" >"$work/web-client"

jq -n --arg commit "$HEAD_SHA" --argjson images "$installer_images" \
  '{schema: "firemud-playable-release/v1", commit: $commit, images: $images}' >"$work/release.json"
printf 'FROM scratch\nCOPY release.json web-client /\n' >"$work/Dockerfile"
build firemud-playable-release "$work/Dockerfile" "$work"
published="$(jq -er '."firemud-playable-release"' <<<"$images")"

# Runs can finish out of order, so the pointer only moves forward.
pointer="$registry/firemud-playable-release:develop"
if current="$(docker buildx imagetools inspect "$pointer" --format '{{json .Image}}' 2>"$work/error")"; then
  current="$(jq -r --arg label "$label" '(.config // .["linux/amd64"].config).Labels[$label] // empty' <<<"$current")"
  [[ "$current" =~ ^[0-9a-f]{40}$ ]] || fail "the current release does not say which commit it is"
  git cat-file -e "$current^{commit}" || fail "the current release's commit is not in this history"
  if ! git merge-base --is-ancestor "$current" "$HEAD_SHA"; then
    echo "publish-release: $current is already newer than $HEAD_SHA; leaving it in place"
    exit 0
  fi
elif ! grep -qiE 'not found|manifest unknown' "$work/error"; then
  cat "$work/error" >&2
  fail "cannot read the current release"
fi
docker buildx imagetools create --prefer-index=false --tag "$pointer" "$published"
echo "publish-release: $pointer is now $HEAD_SHA"
# The workflow signs this digest, and the server refuses a release without that signature.
echo "digest=${published#*@}" >>"${GITHUB_OUTPUT:?}"
