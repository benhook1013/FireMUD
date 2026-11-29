#!/usr/bin/env bash
set -euo pipefail

if [[ $# -ne 6 && $# -ne 8 ]]; then
  echo "usage: $0 <target_namespace> <max_active> <target_pr_number> <target_head_sha> <target_base_sha> <target_merge_sha> [<source_run_id> <source_run_attempt>]" >&2
  exit 1
fi

target_namespace="$1"
max_active="$2"
target_pr_number="$3"
target_head_sha="$4"
target_base_sha="$5"
target_merge_sha="$6"
source_attempt=()
if [[ $# -eq 8 ]]; then
  if ! [[ "$7" =~ ^[1-9][0-9]*$ && "$8" =~ ^[1-9][0-9]*$ ]]; then
    echo "source run ID and attempt must be positive integers" >&2
    exit 1
  fi
  source_attempt=("$7" "$8")
fi
priority_label="preview:priority"
script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
eligibility_script="${PREVIEW_ELIGIBILITY_SCRIPT:-${script_dir}/preview-eligibility.py}"
revalidate_deploy_script="${PREVIEW_REVALIDATE_DEPLOY_SCRIPT:-${script_dir}/revalidate-preview-deploy.sh}"
revalidate_source_binding_script="${PREVIEW_REVALIDATE_SOURCE_BINDING_SCRIPT:-${script_dir}/revalidate-preview-source-binding.sh}"
delete_script="${PREVIEW_DELETE_SCRIPT:-${script_dir}/../shared/delete-hosted-namespace.sh}"
publish_reclaimed_script="${PREVIEW_RECLAIMED_PUBLISH_SCRIPT:-${script_dir}/publish-preview-reclaimed.sh}"
publish_attempts="${PREVIEW_RECLAIM_PUBLISH_ATTEMPTS:-3}"
publish_retry_delay_seconds="${PREVIEW_RECLAIM_PUBLISH_RETRY_DELAY_SECONDS:-2}"
readonly capacity_unavailable_exit_status=75

if ! [[ "$max_active" =~ ^[12]$ ]]; then
  echo "max_active must be exactly 1 or 2, got: $max_active" >&2
  exit 1
fi
for sha_name in target_head_sha target_base_sha target_merge_sha; do
  sha_value="${!sha_name}"
  if ! [[ "$sha_value" =~ ^[0-9a-f]{40}$ ]]; then
    echo "${sha_name} must be exactly 40 lowercase hexadecimal characters" >&2
    exit 1
  fi
done
if ! [[ "$publish_attempts" =~ ^[1-9][0-9]*$ ]]; then
  echo "PREVIEW_RECLAIM_PUBLISH_ATTEMPTS must be a positive integer" >&2
  exit 1
fi
if ! [[ "$publish_retry_delay_seconds" =~ ^[0-9]+$ ]]; then
  echo "PREVIEW_RECLAIM_PUBLISH_RETRY_DELAY_SECONDS must be a non-negative integer" >&2
  exit 1
fi
if ! [[ "$target_pr_number" =~ ^[1-9][0-9]*$ ]] || [[ "$target_namespace" != "pr-${target_pr_number}" ]]; then
  echo "target namespace and PR number do not match: ${target_namespace}, ${target_pr_number}" >&2
  exit 1
fi
if [[ -z "${GITHUB_REPOSITORY:-}" || -z "${GH_TOKEN:-}" ]]; then
  echo "GITHUB_REPOSITORY and GH_TOKEN are required" >&2
  exit 1
fi

emit_output() {
  local name="$1"
  local value="$2"
  if [[ -n "${GITHUB_OUTPUT:-}" ]]; then
    printf '%s=%s\n' "$name" "$value" >> "$GITHUB_OUTPUT"
  fi
}

capacity_unavailable() {
  emit_output allocation_status unavailable
  echo "$1" >&2
  exit "$capacity_unavailable_exit_status"
}

revalidate_source_attempt() {
  local stage="$1"
  if (( ${#source_attempt[@]} )); then
    bash "$revalidate_source_binding_script" --run-attempt "${source_attempt[@]}" "$stage"
  fi
}

revalidate_target() {
  local stage="$1"

  bash "$revalidate_deploy_script" "$target_pr_number" "$target_head_sha" || return 1
  bash "$revalidate_source_binding_script" \
    "$target_pr_number" "$target_head_sha" "$target_base_sha" "$target_merge_sha" "$stage" || return 1
  revalidate_source_attempt "$stage"
}

inspect_labels() {
  local labels_json="$1"
  local inspection
  local labels_valid
  local is_priority

  inspection="$(python3 "$eligibility_script" --inspect-labels --labels-json "$labels_json")" || return 1
  labels_valid="$(sed -n 's/^labels_valid=//p' <<<"$inspection")"
  is_priority="$(sed -n 's/^priority=//p' <<<"$inspection")"
  if [[ "$labels_valid" != true && "$labels_valid" != false ]] ||
    [[ "$is_priority" != true && "$is_priority" != false ]]; then
    return 1
  fi
  printf '%s\t%s\n' "$labels_valid" "$is_priority"
}

get_pr_state() {
  local pr_number="$1"
  local raw_metadata
  local pr_state
  local head_sha
  local labels_base64
  local labels_json
  local inspection
  local labels_valid
  local is_priority
  local extra

  raw_metadata="$(gh api "repos/${GITHUB_REPOSITORY}/pulls/${pr_number}" \
    --jq '[.state, .head.sha, (.labels | tojson | @base64)] | @tsv')" || return 1
  if [[ "$raw_metadata" == *$'\n'* || "$raw_metadata" == *$'\r'* ]]; then
    return 1
  fi
  IFS=$'\t' read -r pr_state head_sha labels_base64 extra <<<"$raw_metadata"
  if [[ -n "${extra:-}" || -z "$pr_state" || -z "$head_sha" || -z "$labels_base64" ]]; then
    return 1
  fi
  labels_json="$(printf '%s' "$labels_base64" | base64 --decode 2>/dev/null)" || return 1
  inspection="$(inspect_labels "$labels_json")" || return 1
  IFS=$'\t' read -r labels_valid is_priority <<<"$inspection"
  printf '%s\t%s\t%s\t%s\n' \
    "$pr_state" "$head_sha" "$is_priority" \
    "$([[ "$labels_valid" == true ]] && printf valid || printf invalid)"
}

find_unsatisfied_priority_pr() {
  local max_open_pr_candidates=1000
  local open_pr_rows
  local priority_candidates
  local candidate_row
  local pr_number
  local head_sha
  local extra
  local namespace
  local namespace_owner
  local namespace_tuple
  local candidate_base_sha
  local candidate_head_sha
  local candidate_merge_sha
  local candidate_image_tag
  local namespace_base
  local namespace_head
  local namespace_merge
  local namespace_image
  local page
  local page_rows
  local open_pr_page_size=100
  local max_open_pr_pages
  local overflow_page
  local overflow_row
  local open_pr_jq='.[] | [
          (.number // ""),
          (.head.sha // ""),
          (.head.repo.full_name // ""),
          (.user.login // ""),
          (.base.ref // ""),
          (.state // ""),
          ((.labels // null) | tojson | @base64)
        ] | @tsv'

  open_pr_rows=""
  if (( max_open_pr_candidates <= 0 || open_pr_page_size <= 0 )); then
    echo "Open pull request pagination bounds must be positive" >&2
    return 1
  fi
  if (( max_open_pr_candidates % open_pr_page_size != 0 )); then
    echo "Open pull request candidate limit must be divisible by the page size" >&2
    return 1
  fi
  max_open_pr_pages=$((max_open_pr_candidates / open_pr_page_size))
  overflow_page=$((max_open_pr_pages + 1))
  for ((page = 1; page <= max_open_pr_pages; page++)); do
    if ! page_rows="$(gh api \
      "repos/${GITHUB_REPOSITORY}/pulls?state=open&per_page=${open_pr_page_size}&page=${page}" \
      --jq "$open_pr_jq")"; then
      echo "Unable to query open pull requests for priority evaluation" >&2
      return 1
    fi
    if [[ -z "$page_rows" ]]; then
      break
    fi
    if ! awk -F '\t' -v expected_repository="$GITHUB_REPOSITORY" '
      NF != 7 { invalid = 1; next }
      $3 == expected_repository &&
        ($1 == "" || $2 == "" || $4 == "" || $5 == "" || $6 == "" || $7 == "") {
          invalid = 1
        }
      END { exit invalid }
    ' <<<"$page_rows"; then
      echo "Open pull request metadata is missing required identity fields" >&2
      return 1
    fi
    open_pr_rows+="$page_rows"$'\n'
    if (( $(grep -c . <<<"$page_rows") < open_pr_page_size )); then
      break
    fi
  done
  if (( page > max_open_pr_pages )); then
    if ! overflow_row="$(gh api \
      "repos/${GITHUB_REPOSITORY}/pulls?state=open&per_page=${open_pr_page_size}&page=${overflow_page}" \
      --jq "$open_pr_jq")"; then
      echo "Unable to query open pull requests for priority evaluation" >&2
      return 1
    fi
    if [[ -n "$overflow_row" ]]; then
      echo "Unable to evaluate open pull requests for priority intent: candidate limit exceeded" >&2
      return 1
    fi
  fi
  if ! priority_candidates="$(
    printf '%s' "$open_pr_rows" | python3 "$eligibility_script" \
      --batch-deploy-candidates \
      --expected-repository "$GITHUB_REPOSITORY"
  )"; then
    echo "Unable to evaluate preview eligibility for open pull requests" >&2
    return 1
  fi
  while IFS= read -r candidate_row; do
    if [[ -z "$candidate_row" ]]; then
      continue
    fi
    IFS=$'\t' read -r pr_number head_sha extra <<<"$candidate_row"
    if ! [[ "$pr_number" =~ ^[1-9][0-9]*$ ]] ||
      [[ -z "$head_sha" || -n "${extra:-}" || "$candidate_row" != "${pr_number}"$'\t'"${head_sha}" ]]; then
      echo "Invalid batched preview eligibility result" >&2
      return 1
    fi
    namespace="pr-${pr_number}"
    if ! namespace_tuple="$(kubectl get namespace "$namespace" --ignore-not-found \
      -o jsonpath='{.metadata.labels.firemud\.dev/pr-number}{"\t"}{.metadata.annotations.firemud\.dev/last-preview-base-sha}{"\t"}{.metadata.annotations.firemud\.dev/last-preview-head-sha}{"\t"}{.metadata.annotations.firemud\.dev/last-preview-merge-sha}{"\t"}{.metadata.annotations.firemud\.dev/last-preview-image-tag}')"; then
      echo "Unable to revalidate priority candidate namespace ${namespace}; refusing priority evaluation" >&2
      return 1
    fi
    IFS=$'\t' read -r namespace_owner namespace_base namespace_head namespace_merge namespace_image <<<"$namespace_tuple"
    if ! candidate_metadata_json="$(gh api "repos/${GITHUB_REPOSITORY}/pulls/${pr_number}")"; then
      echo "Unable to revalidate priority candidate PR #${pr_number}; refusing priority evaluation" >&2
      return 1
    fi
    if ! candidate_live_metadata="$(get_pr_state "$pr_number")"; then
      echo "Unable to revalidate priority candidate state for PR #${pr_number}; refusing priority evaluation" >&2
      return 1
    fi
    IFS=$'\t' read -r candidate_live_state candidate_live_head candidate_live_priority candidate_live_labels_valid <<<"$candidate_live_metadata"
    if [[ "$candidate_live_labels_valid" != valid ]]; then
      echo "Unable to revalidate priority candidate labels for PR #${pr_number}; refusing priority evaluation" >&2
      return 1
    fi
    case "$candidate_live_state" in
      closed)
        # A candidate that closed after the open-PR snapshot no longer blocks
        # ordinary allocation, even if its old snapshot carried the priority label.
        continue
        ;;
      open)
        if [[ "$candidate_live_priority" != true ]]; then
          # Likewise, a live removal of preview:priority releases the slot.
          continue
        fi
        ;;
      *)
        echo "Unable to revalidate priority candidate state for PR #${pr_number}; refusing priority evaluation" >&2
        return 1
        ;;
    esac
    candidate_base_ref="$(jq -r '.base.ref // empty' <<<"$candidate_metadata_json")"
    candidate_base_repository="$(jq -r '.base.repo.full_name // empty' <<<"$candidate_metadata_json")"
    candidate_head_repository="$(jq -r '.head.repo.full_name // empty' <<<"$candidate_metadata_json")"
    candidate_head_sha="$(jq -r '.head.sha // empty' <<<"$candidate_metadata_json")"
    candidate_merge_sha="$(jq -r '.merge_commit_sha // empty' <<<"$candidate_metadata_json")"
    candidate_mergeable="$(jq -r 'if (.mergeable | type) == "boolean" then (.mergeable | tostring) else "invalid" end' <<<"$candidate_metadata_json")"
    candidate_mergeable_state="$(jq -r 'if (.mergeable_state | type) == "string" then .mergeable_state else "invalid" end' <<<"$candidate_metadata_json")"
    candidate_metadata_state="$(jq -r '.state // empty' <<<"$candidate_metadata_json")"
    if [[ "$candidate_base_repository" != "$GITHUB_REPOSITORY" ||
      "$candidate_head_repository" != "$GITHUB_REPOSITORY" ||
      "$candidate_metadata_state" != "$candidate_live_state" ||
      "$candidate_live_head" != "$head_sha" ||
      "$candidate_head_sha" != "$head_sha" ||
      "$candidate_mergeable" == invalid ||
      "$candidate_mergeable_state" == invalid ||
      "$candidate_mergeable_state" == unknown ||
      -z "$candidate_mergeable_state" ||
      ! "$candidate_base_ref" =~ ^[A-Za-z0-9._/-]+$ ||
      ! "$candidate_merge_sha" =~ ^[0-9a-fA-F]{40}$ ]]; then
      printf '%s\n' "$pr_number"
      return
    fi
    if [[ "$candidate_mergeable" == false ||
      "$candidate_mergeable_state" == dirty ||
      "$candidate_mergeable_state" == conflicting ]]; then
      # A confirmed conflict means this priority candidate cannot deploy and
      # must not reserve an ordinary preview slot.
      continue
    fi
    if ! candidate_base_sha="$(gh api "repos/${GITHUB_REPOSITORY}/git/ref/heads/${candidate_base_ref}" --jq '.object.sha')" ||
      ! [[ "$candidate_base_sha" =~ ^[0-9a-fA-F]{40}$ ]]; then
      printf '%s\n' "$pr_number"
      return
    fi
    candidate_merge_sha="${candidate_merge_sha,,}"
    candidate_base_sha="${candidate_base_sha,,}"
    if ! candidate_image_tag="$(bash "${script_dir}/resolve-preview-image-tag.sh" \
      "$candidate_merge_sha" "$pr_number" "$candidate_base_sha")"; then
      printf '%s\n' "$pr_number"
      return
    fi
    if [[ "$namespace_owner" != "$pr_number" ||
      "$namespace_base" != "$candidate_base_sha" ||
      "$namespace_head" != "$candidate_head_sha" ||
      "$namespace_merge" != "$candidate_merge_sha" ||
      "$namespace_image" != "$candidate_image_tag" ]]; then
      printf '%s\n' "$pr_number"
      return
    fi
  done <<<"$priority_candidates"
}

# Fail closed on the complete live PR contract before evaluating or mutating
# shared preview capacity. The workflow repeats this check immediately before
# Helm so both race-sensitive deploy boundaries stay protected.
if ! revalidate_target "before shared preview capacity evaluation"; then
  echo "Refusing capacity action because target deploy eligibility could not be revalidated" >&2
  exit 1
fi

if ! namespace_rows_output="$(
  kubectl get namespaces -l firemud.dev/preview=true \
    -o jsonpath='{range .items[*]}{.metadata.creationTimestamp}{"|"}{.metadata.name}{"|"}{.metadata.labels.firemud\.dev/pr-number}{"|"}{.metadata.annotations.firemud\.dev/preview-allocated-at}{"|"}{.metadata.annotations.firemud\.dev/last-preview-base-sha}{"|"}{.metadata.annotations.firemud\.dev/last-preview-head-sha}{"|"}{.metadata.annotations.firemud\.dev/last-preview-merge-sha}{"|"}{.metadata.annotations.firemud\.dev/last-preview-image-tag}{"\n"}{end}'
)"; then
  echo "Unable to list current preview namespaces; refusing capacity action" >&2
  exit 1
fi
mapfile -t namespace_rows < <(printf '%s\n' "$namespace_rows_output" | sed '/^$/d')

active_count=0
target_exists=false
target_allocation_timestamp=""
candidate_rows=()
for row in "${namespace_rows[@]}"; do
  IFS='|' read -r created_at namespace pr_number allocated_at field5 field6 field7 field8 <<<"$row"
  previous_base_sha="${field5:-}"
  previous_head_sha="${field6:-}"
  previous_merge_sha="${field7:-}"
  previous_image_tag="${field8:-}"
  allocation_timestamp="${allocated_at:-$created_at}"
  if [[ "$namespace" == "$target_namespace" ]]; then
    if [[ "$pr_number" != "$target_pr_number" ]]; then
      echo "Target namespace ${target_namespace} has unexpected PR ownership label ${pr_number}" >&2
      exit 1
    fi
    target_exists=true
    target_allocation_timestamp="$allocation_timestamp"
    continue
  fi
  active_count=$((active_count + 1))
  if ! [[ "$pr_number" =~ ^[1-9][0-9]*$ ]] || [[ "$namespace" != "pr-${pr_number}" ]]; then
    echo "Skipping ${namespace}: namespace and PR ownership label are not canonical" >&2
    continue
  fi
  candidate_rows+=("${allocation_timestamp}|${namespace}|${pr_number}|${previous_base_sha}|${previous_head_sha}|${previous_merge_sha}|${previous_image_tag}")
done

if [[ -z "$target_allocation_timestamp" ]]; then
  target_allocation_timestamp="$(date -u +%Y-%m-%dT%H:%M:%SZ)"
fi
emit_output allocation_timestamp "$target_allocation_timestamp"
emit_output reclaimed_pr ""

echo "Active preview namespaces excluding ${target_namespace}: ${active_count}"
echo "Configured preview capacity limit: ${max_active}"
if ! target_metadata="$(get_pr_state "$target_pr_number")"; then
  echo "Refusing capacity action for target PR #${target_pr_number}: current metadata is unavailable" >&2
  exit 1
fi
IFS=$'\t' read -r target_state current_target_head target_is_priority target_labels_valid <<<"$target_metadata"
if [[ "$target_labels_valid" != valid ]]; then
  echo "Refusing capacity action for target PR #${target_pr_number}: malformed label metadata" >&2
  exit 1
fi
if [[ "$target_state" != "open" || "$current_target_head" != "$target_head_sha" ]]; then
  echo "Refusing capacity action for stale target PR #${target_pr_number}" >&2
  exit 1
fi
if [[ "$target_exists" == "true" ]]; then
  exit 0
fi
if [[ "$target_is_priority" != "true" ]]; then
  if ! unsatisfied_priority_pr="$(find_unsatisfied_priority_pr)"; then
    echo "Refusing ordinary allocation because priority intent could not be evaluated" >&2
    exit 1
  fi
  if [[ -n "$unsatisfied_priority_pr" ]]; then
    capacity_unavailable "Yielding ordinary PR #${target_pr_number}: priority PR #${unsatisfied_priority_pr} has no current preview"
  fi
fi
if (( active_count < max_active )); then
  exit 0
fi
if (( active_count > max_active )); then
  echo "Preview pool is over capacity (${active_count}/${max_active}); one reclaim cannot allocate ${target_namespace}" >&2
  exit 1
fi

if [[ "$target_is_priority" != "true" ]]; then
  capacity_unavailable "Preview capacity exhausted; PR #${target_pr_number} does not have ${priority_label}"
fi

sorted_candidates=()
if (( ${#candidate_rows[@]} > 0 )); then
  mapfile -t sorted_candidates < <(printf '%s\n' "${candidate_rows[@]}" | sort)
fi
selected=""
for row in "${sorted_candidates[@]}"; do
  IFS='|' read -r allocated_at namespace pr_number previous_base_sha previous_head_sha previous_merge_sha previous_image_tag <<<"$row"
  if ! candidate_metadata="$(get_pr_state "$pr_number" 2>/dev/null)"; then
    echo "Skipping ${namespace}: PR #${pr_number} metadata is unavailable"
    continue
  fi
  IFS=$'\t' read -r candidate_state _ candidate_is_priority candidate_labels_valid <<<"$candidate_metadata"
  if [[ "$candidate_labels_valid" != valid || "$candidate_state" != "open" || "$candidate_is_priority" == "true" ]]; then
    continue
  fi
  selected="$row"
  break
done

if [[ -z "$selected" ]]; then
  capacity_unavailable "Preview capacity exhausted; every reclaimable slot is priority-protected"
fi

IFS='|' read -r selected_allocated_at selected_namespace selected_pr selected_base selected_head selected_merge selected_image <<<"$selected"

preview_comment_rows="$(gh api --paginate "repos/${GITHUB_REPOSITORY}/issues/${selected_pr}/comments" \
  --jq '
    .[]
    | select(
        .user.login == "github-actions[bot]"
        and (
          ((.body // "") | contains("<!-- firemud-preview-summary -->"))
          or ((.body // "") | startswith("### Preview Summary"))
        )
      )
    | [
        (.id | tostring),
        (if ((.updated_at // "") | length) > 0 then .updated_at else (.created_at // "") end)
      ]
    | @tsv' \
  )"

sort_preview_comment_rows() {
  local comment_rows="$1"
  local comment_id
  local timestamp
  local parsed_timestamp

  while IFS=$'\t' read -r comment_id timestamp; do
    if [[ -z "$comment_id" ]]; then
      continue
    fi
    if [[ -n "$timestamp" ]]; then
      parsed_timestamp="$(date -u -d "$timestamp" +%s 2>/dev/null || printf '0')"
    else
      parsed_timestamp=0
    fi
    printf '%s\t%s\n' "$parsed_timestamp" "$comment_id"
  done <<< "$comment_rows" | LC_ALL=C sort -t $'\t' -k1,1n -k2,2n
}

sorted_preview_comment_rows="$(sort_preview_comment_rows "$preview_comment_rows")"
previous_comment_id="$(awk -F '\t' 'NF >= 2 { latest = $2 } END { print latest }' <<< "$sorted_preview_comment_rows")"
previous_summary=""
if [[ -n "$previous_comment_id" ]]; then
  previous_summary="$(gh api "repos/${GITHUB_REPOSITORY}/issues/comments/${previous_comment_id}" --jq '.body')"
fi

publish_reclaim_state() {
  local phase="$1"
  local attempt

  for ((attempt = 1; attempt <= publish_attempts; attempt++)); do
    if bash "$publish_reclaimed_script" \
      "$selected_pr" \
      "$target_pr_number" \
      "$selected_head" \
      "$selected_image" \
      "${selected_namespace}.preview.firedevops.net" \
      "$previous_summary" \
      "$phase"; then
      return 0
    fi
    if (( attempt < publish_attempts )); then
      echo "Retrying ${phase} preview status publication (${attempt}/${publish_attempts})" >&2
      sleep "$publish_retry_delay_seconds"
    fi
  done
  return 1
}

if ! revalidate_target "immediately before reclaim status publication"; then
  echo "Refusing reclaim because target deploy eligibility or source binding changed before reclaim status publication" >&2
  exit 1
fi
if ! publish_reclaim_state reclaiming; then
  echo "Refusing reclaim because the conservative victim status could not be published" >&2
  exit 1
fi

# Re-read both GitHub label states and Kubernetes ownership immediately before
# deletion. The job-level lifecycle lock prevents another managed preview
# deploy, proof, or cleanup from racing this destructive boundary.
revalidation_failure=""
if ! revalidate_target "immediately before victim deletion"; then
  revalidation_failure="target PR #${target_pr_number} complete deploy contract could not be revalidated"
elif target_metadata="$(get_pr_state "$target_pr_number")"; then
  IFS=$'\t' read -r target_state current_target_head target_is_priority target_labels_valid <<<"$target_metadata"
  if [[ "$target_labels_valid" != valid || "$target_state" != "open" || "$current_target_head" != "$target_head_sha" || "$target_is_priority" != "true" ]]; then
    revalidation_failure="target PR #${target_pr_number} is no longer the current priority target"
  fi
else
  revalidation_failure="target PR #${target_pr_number} state could not be revalidated"
fi

if candidate_metadata="$(get_pr_state "$selected_pr")"; then
  IFS=$'\t' read -r candidate_state _ candidate_is_priority candidate_labels_valid <<<"$candidate_metadata"
  if [[ -z "$revalidation_failure" && ( "$candidate_labels_valid" != valid || "$candidate_state" != "open" || "$candidate_is_priority" == "true" ) ]]; then
    revalidation_failure="candidate PR #${selected_pr} is no longer an ordinary open PR"
  fi
elif [[ -z "$revalidation_failure" ]]; then
  revalidation_failure="candidate PR #${selected_pr} state could not be revalidated"
fi

namespace_state_available=true
current_owner=""
current_created_at=""
current_allocated_at=""
current_base=""
current_head=""
current_merge=""
current_image=""
namespace_fields_sentinel='|firemud-preview-namespace-fields-v1'
if ! current_namespace_json="$(kubectl get namespace "$selected_namespace" -o json)"; then
  namespace_state_available=false
elif ! current_namespace_fields_encoded="$(jq -e -r '
  def field($value):
    if $value == null then ""
    elif ($value | type) == "string" then $value
    else error("namespace metadata field is not a string")
    end;
  if type != "object" or (.metadata | type) != "object" then
    error("namespace snapshot is not an object with metadata")
  elif ((.metadata.labels // {}) | type) != "object" or
    ((.metadata.annotations // {}) | type) != "object" then
    error("namespace metadata labels or annotations are not objects")
  else
    [
      field(.metadata.labels["firemud.dev/pr-number"]),
      field(.metadata.creationTimestamp),
      field(.metadata.annotations["firemud.dev/preview-allocated-at"]),
      field(.metadata.annotations["firemud.dev/last-preview-base-sha"]),
      field(.metadata.annotations["firemud.dev/last-preview-head-sha"]),
      field(.metadata.annotations["firemud.dev/last-preview-merge-sha"]),
      field(.metadata.annotations["firemud.dev/last-preview-image-tag"])
    ] as $fields
    | if any($fields[]; test("[|\u0000-\u001f\u007f]")) then
        error("namespace metadata contains an unsafe delimiter or control")
      else
        ($fields | map(@base64) | join("|")) + "|firemud-preview-namespace-fields-v1"
      end
  end
' <<<"$current_namespace_json")"; then
  namespace_state_available=false
else
  namespace_fields_payload="${current_namespace_fields_encoded%"$namespace_fields_sentinel"}"
  if [[ "$current_namespace_fields_encoded" != *"$namespace_fields_sentinel" ]]; then
    namespace_state_available=false
  else
    IFS='|' read -r owner_encoded created_encoded allocated_encoded base_encoded head_encoded merge_encoded image_encoded extra \
      <<<"$namespace_fields_payload"
    if [[ -n "${extra:-}" ]] ||
      ! [[ "$owner_encoded" =~ ^[A-Za-z0-9+/]*={0,2}$ ]] ||
      ! [[ "$created_encoded" =~ ^[A-Za-z0-9+/]*={0,2}$ ]] ||
      ! [[ "$allocated_encoded" =~ ^[A-Za-z0-9+/]*={0,2}$ ]] ||
      ! [[ "$base_encoded" =~ ^[A-Za-z0-9+/]*={0,2}$ ]] ||
      ! [[ "$head_encoded" =~ ^[A-Za-z0-9+/]*={0,2}$ ]] ||
      ! [[ "$merge_encoded" =~ ^[A-Za-z0-9+/]*={0,2}$ ]] ||
      ! [[ "$image_encoded" =~ ^[A-Za-z0-9+/]*={0,2}$ ]]; then
      namespace_state_available=false
    elif ! current_owner="$(printf '%s' "$owner_encoded" | base64 --decode 2>/dev/null)" ||
      ! current_created_at="$(printf '%s' "$created_encoded" | base64 --decode 2>/dev/null)" ||
      ! current_allocated_at="$(printf '%s' "$allocated_encoded" | base64 --decode 2>/dev/null)" ||
      ! current_base="$(printf '%s' "$base_encoded" | base64 --decode 2>/dev/null)" ||
      ! current_head="$(printf '%s' "$head_encoded" | base64 --decode 2>/dev/null)" ||
      ! current_merge="$(printf '%s' "$merge_encoded" | base64 --decode 2>/dev/null)" ||
      ! current_image="$(printf '%s' "$image_encoded" | base64 --decode 2>/dev/null)"; then
      namespace_state_available=false
    fi
  fi
fi
current_effective_allocated_at="${current_allocated_at:-$current_created_at}"
namespace_intact=false
if [[ "$namespace_state_available" == "true" &&
  "$current_owner" == "$selected_pr" &&
  "$current_effective_allocated_at" == "$selected_allocated_at" &&
  "$current_base" == "$selected_base" &&
  "$current_head" == "$selected_head" &&
  "$current_merge" == "$selected_merge" &&
  "$current_image" == "$selected_image" ]]; then
  namespace_intact=true
fi
if [[ -z "$revalidation_failure" && "$namespace_intact" != "true" ]]; then
  revalidation_failure="namespace ${selected_namespace} identity or allocation changed"
fi
if [[ -z "$revalidation_failure" ]] &&
  ! revalidate_source_attempt "after verifying the victim and immediately before deletion"; then
  revalidation_failure="target PR #${target_pr_number} source attempt could not be revalidated"
fi

if [[ -n "$revalidation_failure" ]]; then
  if [[ "$namespace_intact" == "true" ]]; then
    if ! publish_reclaim_state retained; then
      echo "Unable to publish retained status; conservative unavailable status remains" >&2
    fi
  elif ! publish_reclaim_state failure; then
    echo "Unable to publish failure status after namespace identity changed; preserving the conservative reclaiming status" >&2
  else
    echo "Namespace identity changed; durable failure status recorded" >&2
  fi
  echo "Refusing reclaim because ${revalidation_failure}" >&2
  exit 1
fi

echo "Reclaiming oldest ordinary preview ${selected_namespace} for priority PR #${target_pr_number}"
if ! bash "$delete_script" "$selected_namespace" "$selected_namespace"; then
  if ! publish_reclaim_state failure; then
    echo "Preview deletion failed and failure-state compensation failed; preserving the conservative reclaiming status" >&2
  else
    echo "Preview deletion failed; durable failure status recorded" >&2
  fi
  exit 1
fi
if ! publish_reclaim_state reclaimed; then
  if ! publish_reclaim_state failure; then
    echo "Final reclaimed status publication failed and failure-state repair failed; preserving the conservative reclaiming status" >&2
  else
    echo "Final reclaimed status publication failed; durable failure status recorded" >&2
  fi
  exit 1
fi

emit_output reclaimed_pr "$selected_pr"
emit_output reclaimed_namespace "$selected_namespace"
