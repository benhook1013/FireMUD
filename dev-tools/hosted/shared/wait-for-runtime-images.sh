#!/usr/bin/env bash
# Wait until every runtime image tag exists in GHCR, or the timeout passes.
# Published tags are write-once, so existence is the only proof; producer runs
# are not tracked, because a newer build or a rerun can still publish the set.
set -euo pipefail

if [[ $# -ne 1 && $# -ne 3 ]]; then
  echo "usage: $0 <image_tag> | $0 <merge_sha> <base_sha> <head_sha>" >&2
  exit 1
fi

if [[ -z "${GH_TOKEN:-}" || -z "${GITHUB_REPOSITORY:-}" ]]; then
  echo "GH_TOKEN and GITHUB_REPOSITORY are required" >&2
  exit 1
fi

export GHCR_USERNAME="${GHCR_USERNAME:-${PREVIEW_GHCR_USERNAME:-}}"
export GHCR_TOKEN="${GHCR_TOKEN:-${PREVIEW_GHCR_TOKEN:-}}"

if [[ $# -eq 1 ]]; then
  # dev-demo passes a develop SHA, or an explicit tag such as develop.
  if [[ ! "$1" =~ ^[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}$ ]]; then
    echo "image tag must be a valid container tag" >&2
    exit 1
  fi
  image_tag="$1"
  [[ ! "$1" =~ ^[0-9a-fA-F]{40}$ ]] || image_tag="${1,,}"
else
  for value in "$@"; do
    if [[ ! "$value" =~ ^[0-9a-fA-F]{40}$ ]]; then
      echo "arguments must be 40-character hexadecimal SHAs" >&2
      exit 1
    fi
  done
  image_tag="pr-merge-${1,,}"
fi

timeout_seconds="${HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS:-${PREVIEW_IMAGE_WAIT_TIMEOUT_SECONDS:-1800}}"
sleep_seconds="${HOSTED_IMAGE_WAIT_SLEEP_SECONDS:-${PREVIEW_IMAGE_WAIT_SLEEP_SECONDS:-10}}"
deadline=$((SECONDS + timeout_seconds))

# shellcheck source=dev-tools/hosted/shared/protected-runtime-image-registry.sh
source "$(dirname -- "${BASH_SOURCE[0]}")/protected-runtime-image-registry.sh"

# Returns 0 when every tag exists, 1 when one is absent, 2 when GHCR is unreadable.
all_images_exist() {
  local service state
  for service in "${services[@]}"; do
    registry_manifest_state "ghcr.io/benhook1013/${service}:${image_tag}" state || return 2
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
