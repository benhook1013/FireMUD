#!/usr/bin/env bash
# Optional operator-provided queue prefix. It is whitespace-separated argv,
# not shell syntax; nested commands must never acquire the outer queue again.
firemud_maybe_queue_heavy_job() {
  local ci="${CI:-}"
  if [[ -z "${HEAVY_JOB_RUNNER:-}" || "${ci,,}" == true || "$ci" == 1 ||
        -n "${FIREMUD_LOCAL_RESOURCE_SESSION_FD+x}" ]]; then
    return 0
  fi
  local -a runner=()
  IFS=$' \t\n' read -r -a runner <<< "${HEAVY_JOB_RUNNER//$'\n'/ }"
  (("${#runner[@]}" > 0)) || return 0
  runner[0]="$(type -P -- "${runner[0]}")" || return 0
  exec env -u HEAVY_JOB_RUNNER "${runner[@]}" "$@"
}
