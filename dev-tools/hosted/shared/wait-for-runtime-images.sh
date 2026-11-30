#!/usr/bin/env bash
# Wait until every runtime image tag exists in GHCR. Published tags are
# write-once, so existence is the proof; the producer run is read only to stop
# early when the newest exact build already failed.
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

for value in "$@"; do
  if [[ ! "$value" =~ ^[0-9a-fA-F]{40}$ ]]; then
    echo "arguments must be 40-character hexadecimal SHAs" >&2
    exit 1
  fi
done

if [[ $# -eq 1 ]]; then
  image_tag="${1,,}"
  # The one-SHA caller is dev-demo: only the develop branch build counts, never
  # a main build of the same commit.
  producer_query="event=workflow_run&head_sha=${image_tag}"
  producer_title=" branch-develop sha-${image_tag}"
else
  merge_sha="${1,,}"
  image_tag="pr-merge-${merge_sha}"
  # Typed refreshes run on the default branch, so match the exact tuple title.
  producer_query="event=repository_dispatch"
  producer_title=" base-${2,,} head-${3,,} merge-${merge_sha} mode-required"
  native_query="event=pull_request&head_sha=${3,,}"
fi

timeout_seconds="${HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS:-${PREVIEW_IMAGE_WAIT_TIMEOUT_SECONDS:-1800}}"
sleep_seconds="${HOSTED_IMAGE_WAIT_SLEEP_SECONDS:-${PREVIEW_IMAGE_WAIT_SLEEP_SECONDS:-10}}"
deadline=$((SECONDS + timeout_seconds))

# shellcheck source=dev-tools/hosted/shared/protected-runtime-image-registry.sh
source "$(dirname -- "${BASH_SOURCE[0]}")/protected-runtime-image-registry.sh"

all_images_exist() {
  local service state
  for service in "${services[@]}"; do
    registry_manifest_state "ghcr.io/benhook1013/${service}:${image_tag}" state || return 2
    [[ "$state" == existing ]] || return 1
  done
}

# Prints the newest exact producer run as "<status> <conclusion>", if any.
newest_producer() {
  local query runs
  # Either lookup failing makes the inventory inconclusive.
  runs="$(for query in "$producer_query" ${native_query:+"$native_query"}; do
    gh api "repos/${GITHUB_REPOSITORY}/actions/workflows/runtime-images.yml/runs?${query}&per_page=50" \
      --jq '.workflow_runs[]' || exit 1
  done)" || return 1
  jq -rs --arg title "$producer_title" '
    [.[] | select((.display_title | type) == "string" and (.display_title | endswith($title)))]
    | sort_by(.created_at) | last // empty | "\(.status) \(.conclusion // "none")"
  ' <<<"$runs"
}

while :; do
  if all_images_exist; then
    echo "All runtime images for ${image_tag} exist in GHCR."
    exit 0
  else
    status=$?
    if (( status == 2 )); then
      echo "GHCR lookup failed; retrying." >&2
    fi
  fi
  if producer="$(newest_producer)"; then
    case "$producer" in
      "completed failure" | "completed cancelled" | "completed timed_out" | "completed startup_failure")
        # The publisher can still be finishing a tag set from an older success,
        # so recheck. Only positively missing tags end the wait; an unavailable
        # registry keeps polling within the deadline.
        recheck=0
        all_images_exist || recheck=$?
        if (( recheck == 0 )); then
          echo "All runtime images for ${image_tag} exist in GHCR."
          exit 0
        elif (( recheck == 1 )); then
          echo "::error title=Runtime images unavailable::The newest runtime-images run for ${image_tag} ended ${producer#completed } and the images are not published." >&2
          exit 1
        fi
        echo "GHCR lookup failed; retrying." >&2
        ;;
    esac
  else
    echo "Unable to read runtime-images runs; continuing to poll GHCR." >&2
  fi
  if (( SECONDS >= deadline )); then
    echo "::error title=Runtime images unavailable::Timed out after ${timeout_seconds}s waiting for ${image_tag} in GHCR." >&2
    exit 1
  fi
  sleep "$sleep_seconds"
done
