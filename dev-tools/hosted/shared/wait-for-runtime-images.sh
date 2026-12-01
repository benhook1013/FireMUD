#!/usr/bin/env bash
# Wait until every runtime image tag exists in GHCR, or the timeout passes.
# Published tags are write-once, so existence is the only proof; producer runs
# are not tracked, because a newer build or a rerun can still publish the set.
set -euo pipefail

if [[ $# -ne 1 && $# -ne 3 ]]; then
  echo "usage: $0 <develop_sha> | $0 <merge_sha> <base_sha> <head_sha>" >&2
  exit 1
fi
for value in "$@"; do
  if [[ ! "$value" =~ ^[0-9a-fA-F]{40}$ ]]; then
    echo "arguments must be 40-character hexadecimal SHAs" >&2
    exit 1
  fi
done

if [[ -z "${GH_TOKEN:-}" || -z "${GITHUB_REPOSITORY:-}" ]]; then
  echo "GH_TOKEN and GITHUB_REPOSITORY are required" >&2
  exit 1
fi

export GHCR_USERNAME="${GHCR_USERNAME:-${PREVIEW_GHCR_USERNAME:-}}"
export GHCR_TOKEN="${GHCR_TOKEN:-${PREVIEW_GHCR_TOKEN:-}}"
# Missing credentials cannot succeed on a retry.
if [[ -z "$GHCR_USERNAME" || -z "$GHCR_TOKEN" ]]; then
  echo "GHCR_USERNAME and GHCR_TOKEN (or PREVIEW_GHCR_*) are required" >&2
  exit 1
fi

# shellcheck source=dev-tools/hosted/shared/protected-runtime-image-registry.sh
source "$(dirname -- "${BASH_SOURCE[0]}")/protected-runtime-image-registry.sh"
if [[ $# -eq 1 ]]; then
  # dev-demo waits for the protected develop build's immutable SHA tags.
  image_tag="${1,,}"
  images=("${services[@]}")
else
  # The PR publisher pushes backup-verifier after the services.
  image_tag="pr-merge-${1,,}"
  images=("${services[@]}" backup-verifier)
fi

timeout_seconds="${HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS:-${PREVIEW_IMAGE_WAIT_TIMEOUT_SECONDS:-1800}}"
sleep_seconds="${HOSTED_IMAGE_WAIT_SLEEP_SECONDS:-${PREVIEW_IMAGE_WAIT_SLEEP_SECONDS:-10}}"
deadline=$((SECONDS + timeout_seconds))

# Returns 0 when every tag exists, 1 when one is absent, 2 when GHCR is unreadable.
all_images_exist() {
  local image state
  for image in "${images[@]}"; do
    registry_manifest_state "ghcr.io/benhook1013/${image}:${image_tag}" state || return 2
    [[ "$state" == existing ]] || return 1
  done
}

while :; do
  status=0
  all_images_exist || status=$?
  if (( status == 0 )); then
    echo "All runtime images for ${image_tag} exist in GHCR."
    exit 0
  fi
  (( status == 1 )) || echo "GHCR lookup failed; retrying." >&2
  remaining=$((deadline - SECONDS))
  if (( remaining <= 0 )); then
    echo "::error title=Runtime images unavailable::Timed out after ${timeout_seconds}s waiting for ${image_tag} in GHCR." >&2
    exit 1
  fi
  sleep "$(( sleep_seconds < remaining ? sleep_seconds : remaining ))"
done
