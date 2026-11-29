#!/usr/bin/env bash
set -euo pipefail
ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
# shellcheck source=/dev/null
source "$ROOT_DIR/dev-tools/hosted/preview/preview-proof-retry-record.shlib"
TEMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TEMP_DIR"' EXIT
cd "$TEMP_DIR"
export GITHUB_REPOSITORY=benhook1013/FireMUD
ns=pr-123
record=$(jq -cn --arg ns "$ns" '{base:("a"*40),count:1,head:("b"*40),image:"image1",merge:("c"*40),namespace:$ns,namespaceUid:"",nonce:"",repository:env.GITHUB_REPOSITORY}')
holder() {
 jq -cn --argjson filler "$1" '{apiVersion:"v1",kind:"ConfigMap",metadata:{namespace:"firemud-system",name:"firemud-preview-proof-retries",uid:"holder",resourceVersion:"rv-1"},data:{schemaVersion:"1","pr-789":("é"*$filler)}}'
}
kubectl() {
 printf '%s\n' "$*" >>kubectl-invocations
 local patch=
 while (( $# )); do
   if [[ $1 == --patch ]]; then patch=$2; shift; fi
   shift
 done
 jq -e --arg path "/data/$ns" 'length == 3 and .[2].path == $path' <<<"$patch" >/dev/null || return 1
 printf '%s\n' "$patch" >>calls
 jq -c --argjson patch "$patch" --arg ns "$ns" '
  .metadata.resourceVersion="rv-2"
  | if $patch[2].op=="remove" then del(.data[$ns])
    else .data[$ns]=$patch[2].value end' <<<"$snapshot"
}
: >calls
snapshot=$(holder 30)
write_preview_retry_entry "$snapshot" "$ns" "$record" > admitted
jq -e '.data["pr-123"] and .data["pr-789"]' admitted >/dev/null
jq -e --argjson snapshot "$snapshot" '
  .[:2] == [
    {op:"test",path:"/metadata/uid",value:$snapshot.metadata.uid},
    {op:"test",path:"/metadata/resourceVersion",value:$snapshot.metadata.resourceVersion}
  ]
' calls >/dev/null
snapshot=$(holder 524287)
before_overflow_invocations="$(wc -l <kubectl-invocations)"
if write_preview_retry_entry "$snapshot" "$ns" "$record" > blocked 2>diagnostic; then exit 1; fi
test "$(wc -l <calls)" = 1
test "$(wc -l <kubectl-invocations)" = "$before_overflow_invocations"
grep -F 'would exceed the Kubernetes 1 MiB data limit' diagnostic >/dev/null
record_bytes=$(jq -nr --argjson record "$record" '$record | tojson | utf8bytelength')
filler_bytes=$((1048576 - record_bytes - 1))
snapshot=$(holder 0 | jq -c --argjson bytes "$filler_bytes" --arg rec "$record" \
  '.data["pr-789"]=("a"*$bytes) | .data["pr-123"]=$rec')
test "$(jq -r '[.data[] | utf8bytelength] | add' <<<"$snapshot")" = 1048576
write_preview_retry_entry "$snapshot" "$ns" null > retired
printf '%s\n' "$snapshot" > before-retirement
jq -e --slurpfile before before-retirement '
  (.data["pr-123"] | not) and .data["pr-789"] == $before[0].data["pr-789"]
' retired >/dev/null
test "$(wc -l <calls)" = 2
# Account for decoded binary bytes in addition to UTF-8 stored values.
snapshot=$(holder 30 | jq -c '.binaryData={one:"YQ==",two:"YWI=",three:"YWJj"}')
test_snapshot="$snapshot"
preview_retry_holder_headroom "$test_snapshot" | jq -e '
 . == {usedBytes:67,hardLimitBytes:1048576,remainingBytes:1048509}' >/dev/null
read_fail=false
before_report_calls="$(wc -l <calls)"
before_report_invocations="$(wc -l <kubectl-invocations)"
# Used indirectly by report_preview_retry_holder_headroom from the sourced helper.
# shellcheck disable=SC2329
read_preview_retry_holder() {
  [[ "$read_fail" == false ]] || return 1
  printf '%s\n' "$test_snapshot"
}
ordinary_report=$(report_preview_retry_holder_headroom holder)
grep -F 'uses 67/1048576 stored-value bytes' <<<"$ordinary_report" >/dev/null
if grep -F 'Warning:' <<<"$ordinary_report" >/dev/null; then exit 1; fi

snapshot=$(holder 400000)
before_sha=$(jq -S -c . <<<"$snapshot" | sha256sum)
test_snapshot="$snapshot"
high_report=$(report_preview_retry_holder_headroom holder)
grep -F 'at least 75% used' <<<"$high_report" >/dev/null
after_sha=$(jq -S -c . <<<"$test_snapshot" | sha256sum)
test "$before_sha" = "$after_sha"

snapshot=$(holder 30 | jq -c '.binaryData={one:"not-base64"}')
test_snapshot="$snapshot"
unknown_report=$(report_preview_retry_holder_headroom holder)
grep -F 'headroom: unknown' <<<"$unknown_report" >/dev/null
read_fail=true
unknown_report=$(report_preview_retry_holder_headroom holder)
grep -F 'headroom: unknown' <<<"$unknown_report" >/dev/null
test "$(wc -l <calls)" = "$before_report_calls"
test "$(wc -l <kubectl-invocations)" = "$before_report_invocations"

# The old row is one byte shorter than the replacement. Include one decoded
# binary byte so the starting ConfigMap is exactly at the API limit.
old_record="$(jq -c '.count=1' <<<"$record")"
larger_record="$(jq -c '.image += "x"' <<<"$old_record")"
old_record_bytes="$(jq -nr --argjson record "$old_record" '$record | tojson | utf8bytelength')"
larger_record_bytes="$(jq -nr --argjson record "$larger_record" '$record | tojson | utf8bytelength')"
test "$larger_record_bytes" -eq "$((old_record_bytes + 1))"
filler_bytes=$((1048576 - 1 - 1 - old_record_bytes))
snapshot=$(holder 0 | jq -c --argjson bytes "$filler_bytes" --arg rec "$old_record" \
  '.data["pr-789"]=("a"*$bytes) | .data["pr-123"]=$rec')
test "$(jq -r '[.data[] | utf8bytelength] | add' <<<"$snapshot")" = 1048575
write_preview_retry_entry "$snapshot" "$ns" "$larger_record" > boundary
test "$(wc -l <calls)" = 3
jq -e --arg ns "$ns" --argjson record "$larger_record" '
  (.data[$ns] | fromjson) == $record
' boundary >/dev/null
jq -se --arg ns "$ns" --argjson record "$larger_record" '
  last[2] | .op == "add" and .path == ("/data/" + $ns) and (.value | fromjson) == $record
' calls >/dev/null
snapshot=$(holder 0 | jq -c --argjson bytes "$filler_bytes" --arg rec "$old_record" \
  '.data["pr-789"]=("a"*$bytes) | .data["pr-123"]=$rec | .binaryData={one:"YQ=="}')
test "$(jq -r '([.data[] | utf8bytelength] | add) + 1' <<<"$snapshot")" = 1048576
before_overflow_invocations="$(wc -l <kubectl-invocations)"
if write_preview_retry_entry "$snapshot" "$ns" "$larger_record" > blocked_binary 2>diagnostic_binary; then exit 1; fi
test ! -s blocked_binary
test "$(wc -l <calls)" = 3
test "$(wc -l <kubectl-invocations)" = "$before_overflow_invocations"
grep -F 'prospective stored values: 1048577 bytes' diagnostic_binary >/dev/null

# A malformed retained row makes the sweep incomplete, while a valid
# unmerged row stays eligible for future retirement without causing failure.
(
  merged_pr=124
  snapshot=$(holder 0 | jq -c --argjson row "$record" '
    .data = {schemaVersion:"1","pr-123":($row | tojson),
      "pr-124":($row | .namespace = "pr-124" | tojson)}
  ')
  printf '%s\n' "$snapshot" > sweep-holder
  first_refresh_mode=normal
  # The sourced retirement function invokes these fixture functions.
  # shellcheck disable=SC2329
  read_preview_retry_holder() {
    printf 'read\n' >> sweep-reads
    if [[ "$(wc -l < sweep-reads)" -eq 2 ]]; then
      case "$first_refresh_mode" in
        unavailable) return 1 ;;
        replaced)
          validate_preview_retry_holder "$(jq -c '.metadata.uid = "replacement"' sweep-holder)"
          return
          ;;
      esac
    fi
    validate_preview_retry_holder "$(cat sweep-holder)"
  }
  # shellcheck disable=SC2329
  timeout() {
    [[ "$1" == 10s && "$2" == gh && "$3" == api ]] || return 1
    local number="${4##*/}"
    [[ "$number" == 123 || "$number" == "$merged_pr" ]] || return 1
    jq -cn --argjson number "$number" --argjson merged "$merged_pr" --arg refresh "$first_refresh_mode" '
      {number:$number,state:"closed",merged:($number == $merged or $refresh != "normal"),
        head:{repo:{full_name:env.GITHUB_REPOSITORY}},base:{repo:{full_name:env.GITHUB_REPOSITORY}}}
    '
  }
  # shellcheck disable=SC2329
  kubectl() {
    [[ "$*" == 'get namespace pr-123 --ignore-not-found -o json --request-timeout=10s' ||
      "$*" == "get namespace pr-$merged_pr --ignore-not-found -o json --request-timeout=10s" ]]
  }
  # shellcheck disable=SC2329
  write_preview_retry_entry() {
    [[ "$2" == "pr-$merged_pr" && "$3" == null ]] || return 1
    jq -c --arg key "$2" 'del(.data[$key])' <<<"$1" > sweep-holder
    cat sweep-holder
  }
  retire_merged_preview_retry_entries > clean-sweep 2>&1
  grep -Fq "Retired the proof-retry record for merged PR #$merged_pr" clean-sweep
  printf '%s\n' "$snapshot" | jq -c '.data["pr-100"]="malformed"' > sweep-holder
  if retire_merged_preview_retry_entries > incomplete-sweep 2>&1; then
    echo "Malformed retained retry row did not make the sweep incomplete" >&2
    exit 1
  fi
  grep -Fq 'Unable to inspect preview proof-retry row pr-100' incomplete-sweep
  grep -Fq "Retired the proof-retry record for merged PR #$merged_pr" incomplete-sweep
  jq -e '.data["pr-100"] == "malformed" and .data["pr-123"] and (.data["pr-124"] | not)' sweep-holder >/dev/null

  for first_refresh_mode in unavailable replaced; do
    printf '%s\n' "$snapshot" > sweep-holder
    : > sweep-reads
    if retire_merged_preview_retry_entries > failed-refresh 2>&1; then
      echo "Retirement reported success after a $first_refresh_mode holder refresh" >&2
      exit 1
    fi
    if [[ "$first_refresh_mode" == unavailable ]]; then
      grep -Fq 'Unable to read the preview proof-retry holder for pr-123' failed-refresh
      grep -Fq "Retired the proof-retry record for merged PR #$merged_pr" failed-refresh
      jq -e '.data["pr-123"] and (.data["pr-124"] | not)' sweep-holder >/dev/null
    else
      test "$(cat sweep-holder)" = "$snapshot"
      test "$(wc -l < sweep-reads)" -eq 2
    fi
  done
)

echo "Read-only preview proof retry capacity checks passed"
