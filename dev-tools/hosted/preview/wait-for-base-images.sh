#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 1 ]]; then
  echo "usage: $0 <base_sha>" >&2
  exit 1
fi

base_sha="$1"
if [[ ! "$base_sha" =~ ^[0-9A-Fa-f]{40}$ ]]; then
  echo "base image tag must be a 40-character commit SHA" >&2
  exit 1
fi

inventory_file="$(dirname -- "${BASH_SOURCE[0]}")/../shared/protected-runtime-image-registry.sh"
if [[ ! -r "$inventory_file" ]]; then
  echo "required runtime-image service inventory is missing: $inventory_file" >&2
  exit 1
fi

# The protected build matrix lists only missing images. Reuse the complete
# inventory that branch selection, digest pinning, and promotion use.
declare -a services=()
# shellcheck source=dev-tools/hosted/shared/protected-runtime-image-registry.sh
source "$inventory_file"
if ((${#services[@]} == 0)); then
  echo "required runtime-image service inventory is empty: $inventory_file" >&2
  exit 1
fi

declare -A seen_services=()
for service in "${services[@]}"; do
  if [[ ! "$service" =~ ^[a-z0-9][a-z0-9-]*$ ]]; then
    echo "invalid runtime-image service in $inventory_file: $service" >&2
    exit 1
  fi
  if [[ -n "${seen_services[$service]:-}" ]]; then
    echo "duplicate runtime-image service in $inventory_file: $service" >&2
    exit 1
  fi
  seen_services["$service"]=1
done

timeout_seconds="${HOSTED_BASE_IMAGE_WAIT_TIMEOUT_SECONDS:-${PREVIEW_BASE_IMAGE_WAIT_TIMEOUT_SECONDS:-1800}}"
sleep_seconds="${HOSTED_BASE_IMAGE_WAIT_SLEEP_SECONDS:-${PREVIEW_BASE_IMAGE_WAIT_SLEEP_SECONDS:-10}}"
registry_probe_timeout_seconds="${HOSTED_BASE_IMAGE_PROBE_TIMEOUT_SECONDS:-${PREVIEW_BASE_IMAGE_PROBE_TIMEOUT_SECONDS:-30}}"
if [[ ! "$timeout_seconds" =~ ^[0-9]+$ ]] || [[ ! "$sleep_seconds" =~ ^[0-9]+$ ]]; then
  echo "base-image wait timeout and sleep values must be non-negative integers" >&2
  exit 1
fi
if [[ ! "$registry_probe_timeout_seconds" =~ ^[0-9]+$ ]]; then
  echo "base-image registry probe timeout must be a positive integer" >&2
  exit 1
fi
timeout_seconds=$((10#$timeout_seconds))
sleep_seconds=$((10#$sleep_seconds))
registry_probe_timeout_seconds=$((10#$registry_probe_timeout_seconds))
if ((sleep_seconds == 0)); then
  echo "base-image wait sleep value must be a positive integer" >&2
  exit 1
fi
if ((registry_probe_timeout_seconds == 0)); then
  echo "base-image registry probe timeout must be a positive integer" >&2
  exit 1
fi

if ((timeout_seconds == 0)); then
  printf 'Timed out waiting for base runtime images for %s after 0s; missing services: %s\n' \
    "$base_sha" "${services[*]}" >&2
  exit 1
fi

start_epoch="${SECONDS}"
deadline=$((start_epoch + timeout_seconds))
while :; do
  missing_services=()
  sweep_completed=true
  for ((service_index = 0; service_index < ${#services[@]}; service_index++)); do
    service="${services[$service_index]}"
    image="ghcr.io/benhook1013/${service}:${base_sha}"
    remaining_seconds=$((deadline - SECONDS))
    if ((remaining_seconds <= 0)); then
      sweep_completed=false
      for ((remaining_index = service_index; remaining_index < ${#services[@]}; remaining_index++)); do
        missing_services+=("${services[$remaining_index]}")
      done
      break
    fi
    probe_timeout_seconds="$registry_probe_timeout_seconds"
    if ((probe_timeout_seconds > remaining_seconds)); then
      probe_timeout_seconds="$remaining_seconds"
    fi
    if ! timeout --signal=KILL "${probe_timeout_seconds}s" \
      docker manifest inspect "$image" >/dev/null 2>&1; then
      missing_services+=("$service")
    fi
  done

  if [[ "$sweep_completed" == true ]] && ((${#missing_services[@]} == 0)); then
    printf 'All %s base runtime images are available for %s after %ss.\n' \
      "${#services[@]}" "$base_sha" "$((SECONDS - start_epoch))"
    exit 0
  fi

  if ((SECONDS >= deadline)); then
    printf 'Timed out waiting for base runtime images for %s after %ss; missing services: %s\n' \
      "$base_sha" "$((SECONDS - start_epoch))" "${missing_services[*]}" >&2
    exit 1
  fi

  printf 'Waiting for base runtime images for %s after %ss; missing services: %s\n' \
    "$base_sha" "$((SECONDS - start_epoch))" "${missing_services[*]}"
  remaining_seconds=$((deadline - SECONDS))
  if ((remaining_seconds <= 0)); then
    printf 'Timed out waiting for base runtime images for %s after %ss; missing services: %s\n' \
      "$base_sha" "$((SECONDS - start_epoch))" "${missing_services[*]}" >&2
    exit 1
  fi
  sleep_duration="$sleep_seconds"
  if ((sleep_duration > remaining_seconds)); then
    sleep_duration="$remaining_seconds"
  fi
  sleep "$sleep_duration"
done
