#!/usr/bin/env bash
# Cancel the current PR run when this shard's Gradle check failed to compile.
# The compile-failure collector writes the manifest only for a failed
# compile*Java task, so a test or static-check failure never stops the run.
set -euo pipefail

manifest="${1:?usage: stop-run-on-compile-error.sh MANIFEST}"
if [[ ! -f "$manifest" || -L "$manifest" ]]; then
  echo "No compile failure here; the rest of the run continues."
  exit 0
fi
if [[ "${GITHUB_EVENT_NAME:-}" != pull_request ]]; then
  echo "Only PR runs are stopped early; this ${GITHUB_EVENT_NAME:-unknown} run continues."
  exit 0
fi
# Stop this shard's Gradle daemons before the token is used.
if [[ -x ./gradlew ]]; then
  timeout 30s ./gradlew --stop >/dev/null 2>&1 || true
fi
echo "::warning title=Compile error::This PR run was stopped early because a module failed to compile; fix the compile error and push again."
printf 'Stopped the rest of this run: a compile error fails it whatever the other jobs report.\n' >> "${GITHUB_STEP_SUMMARY:-/dev/null}"
timeout 30s gh api -X POST "repos/${GITHUB_REPOSITORY}/actions/runs/${GITHUB_RUN_ID}/cancel" >/dev/null
