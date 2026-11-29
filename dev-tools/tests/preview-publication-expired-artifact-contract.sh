#!/usr/bin/env bash
set -euo pipefail

root="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/../.." && pwd)"
source_file="${1:-$root/dev-tools/hosted/shared/wait-for-runtime-images.sh}"
tmp="$(mktemp -d)"
trap 'rm -rf -- "$tmp"' EXIT

# Extract only the lookup from the fixed source; never start the deployment waiter.
sed -n '/^read_exact_run_artifact() {/,/^}/p' "$source_file" >"$tmp/lookup"
[[ -s "$tmp/lookup" ]]
# shellcheck source=/dev/null
source "$tmp/lookup"
export GITHUB_REPOSITORY=example/FireMUD
run=10
expected_artifact_name="pr-runtime-images-pr-merge-$(printf '%040d' 0)-attempt-1"

fetch_alternate_run_metadata() {
  [[ "$1" == 30 && "$2" == "repos/$GITHUB_REPOSITORY/actions/runs/$run/artifacts?name=$expected_artifact_name&per_page=100" ]] || return 1
  case "$artifact_state" in
    missing) printf '%s' '{"total_count":0,"artifacts":[]}' ;;
    incomplete) printf '%s' '{"total_count":1,"artifacts":[]}' ;;
    unreadable) return 1 ;;
    present|expired)
      local expired=false
      [[ "$artifact_state" != expired ]] || expired=true
      jq -cn --arg name "$expected_artifact_name" --argjson run "$run" --argjson expired "$expired" '
        {total_count:1,artifacts:[{id:4,name:$name,expired:$expired,
          workflow_run:{id:$run},digest:("sha256:"+("a"*64))}]}'
      ;;
    mismatched)
      jq -cn --arg name "$expected_artifact_name" --argjson run "$((run + 1))" '
        {total_count:1,artifacts:[{id:4,name:$name,expired:false,
          workflow_run:{id:$run},digest:("sha256:"+("a"*64))}]}'
      ;;
  esac
}

artifact_state=present
read_exact_run_artifact 30 "$run" "$expected_artifact_name" >"$tmp/active" 2>"$tmp/active.err"
jq -e '.id == 4 and .digest == ("sha256:"+("a"*64))' "$tmp/active" >/dev/null
[[ ! -s "$tmp/active.err" ]]

artifact_state=expired
expired_status=0
read_exact_run_artifact 30 "$run" "$expected_artifact_name" || expired_status=$?
test "$expired_status" -eq 1
read_exact_run_artifact 30 "$run" "$expected_artifact_name" true |
  jq -e '.id == 4 and .digest == ("sha256:"+("a"*64))' >/dev/null

artifact_state=missing
missing_status=0
read_exact_run_artifact 30 "$run" "$expected_artifact_name" || missing_status=$?
test "$missing_status" -eq 1
read_exact_run_artifact 30 "$run" "$expected_artifact_name" true |
  jq -e '. == {id:null,digest:null}' >/dev/null

artifact_state=unreadable
unreadable_status=0
read_exact_run_artifact 30 "$run" "$expected_artifact_name" true || unreadable_status=$?
test "$unreadable_status" -eq 2

artifact_state=incomplete
incomplete_status=0
read_exact_run_artifact 30 "$run" "$expected_artifact_name" true >"$tmp/incomplete" || incomplete_status=$?
test "$incomplete_status" -eq 2
[[ ! -s "$tmp/incomplete" ]]

artifact_state=mismatched
mismatched_status=0
read_exact_run_artifact 30 "$run" "$expected_artifact_name" >"$tmp/mismatched" || mismatched_status=$?
test "$mismatched_status" -eq 1
[[ ! -s "$tmp/mismatched" ]]
