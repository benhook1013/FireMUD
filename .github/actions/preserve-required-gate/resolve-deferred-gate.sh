#!/usr/bin/env bash
set -euo pipefail

fail_closed() {
  echo "$*" >&2
  exit 1
}
resolution_phase="${1:-admit}"
case "${resolution_phase}" in
  preflight|admit|reconcile) ;;
  *) fail_closed "Unsupported resolver phase." ;;
esac
report_eligible() {
  if [[ "${resolution_phase}" == preflight ]]; then
    [[ -n "${GITHUB_OUTPUT:-}" ]] || fail_closed "Preflight requires GITHUB_OUTPUT."
    printf 'eligible=%s\n' "$1" >>"${GITHUB_OUTPUT}"
  elif [[ "$1" == false && -n "${GITHUB_OUTPUT:-}" ]]; then
    # Successful early no-ops also need an explicit empty confirmation.
    printf 'accepted_job_ids=[]\n' >>"${GITHUB_OUTPUT}"
  fi
}

[[ "${GITHUB_EVENT_NAME:-}" == workflow_run ]] || fail_closed "Resolver requires workflow_run context."
for required_variable in GH_TOKEN GITHUB_REPOSITORY GITHUB_EVENT_PATH GITHUB_RUN_ID; do
  [[ -n "${!required_variable:-}" ]] || fail_closed "Resolver is missing ${required_variable}."
done
[[ "${resolution_phase}" != admit || -n "${GITHUB_OUTPUT:-}" ]] ||
  fail_closed "Admission requires GITHUB_OUTPUT for acknowledged job IDs."
source_run_id="$(jq -er '.workflow_run.id | select(type == "number" and . > 0 and . == floor)' "${GITHUB_EVENT_PATH}")"
source_json="$(gh api --method GET "/repos/${GITHUB_REPOSITORY}/actions/runs/${source_run_id}")"
workflow_path="$(jq -er '.path | select(type == "string")' <<<"${source_json}")"
workflow_file="${workflow_path%%@*}"
case "${workflow_file}" in
  .github/workflows/ci.yml) workflow_name='CI — Validation'; gate_name='Validation Gate' ;;
  .github/workflows/security.yml) workflow_name='Security Gate'; gate_name='Security Gate' ;;
  .github/workflows/codeql.yml) workflow_name='CodeQL Analysis'; gate_name='CodeQL Gate' ;;
  .github/workflows/license-scan.yml) workflow_name='License Gate'; gate_name='License Gate' ;;
  .github/workflows/runtime-images.yml) workflow_name='Build Runtime Images'; gate_name='Smoke Gate' ;;
  *) fail_closed "Source does not own a supported required gate." ;;
esac
workflow_filename="${workflow_file##*/}"
workflow_json="$(gh api --method GET "/repos/${GITHUB_REPOSITORY}/actions/workflows/${workflow_filename}")"
workflow_id="$(jq -er --arg name "${workflow_name}" --arg path "${workflow_file}" '
  select(.name == $name and .path == $path)
  | .id | select(type == "number" and . > 0 and . == floor)' <<<"${workflow_json}")"
source_title="$(jq -er '.display_title' <<<"${source_json}")"
title_identity="$(jq -ern --arg title "${source_title}" --arg name "${workflow_name}" '
  $title | capture("^(?<name>.*) pr-(?<pr>[1-9][0-9]*) base-(?<base>[0-9A-Fa-f]{40}) head-(?<head>[0-9A-Fa-f]{40})( merge-[0-9A-Fa-f]{40} mode-(required|metadata))?$")
  | select(.name == $name) | [.pr, .base, .head] | @tsv')"
IFS=$'\t' read -r pr_number base_sha head_sha <<<"${title_identity}"
head_branch="$(jq -er '.head_branch | select(type == "string" and length > 0)' <<<"${source_json}")"
jq -e --argjson id "${source_run_id}" --argjson workflow_id "${workflow_id}" \
  --arg repository "${GITHUB_REPOSITORY}" --arg name "${workflow_name}" \
  --arg title "${source_title}" --arg path "${workflow_file}" --arg head "${head_sha}" '
  .id == $id and .workflow_id == $workflow_id and
  (.name == $name or ((.name // "") | sub(" merge-[0-9A-Fa-f]{40} mode-(required|metadata)$"; "")) == ($title | sub(" merge-[0-9A-Fa-f]{40} mode-(required|metadata)$"; ""))) and
  (.path == $path or (.path | startswith($path + "@") and length > ($path | length) + 1)) and
  .repository.full_name == $repository and .event == "pull_request" and
  .status == "completed" and .head_sha == $head' <<<"${source_json}" >/dev/null ||
  fail_closed "Source workflow identity is not attributable."
jq -e --argjson id "${source_run_id}" --argjson workflow_id "${workflow_id}" --arg head "${head_sha}" '
  .action == "completed" and .workflow_run.id == $id and
  .workflow_run.workflow_id == $workflow_id and .workflow_run.head_sha == $head
  and .workflow_run.event == "pull_request"' "${GITHUB_EVENT_PATH}" >/dev/null ||
  fail_closed "Completion event does not match the source workflow."

current_pr() {
  gh api --method GET "/repos/${GITHUB_REPOSITORY}/pulls/${pr_number}"
}
pr_is_current() {
  jq -e --arg repository "${GITHUB_REPOSITORY}" --arg head "${head_sha}" \
    --arg base "${base_sha}" --arg branch "${head_branch}" --argjson pr "${pr_number}" \
    --arg base_branch "${base_branch:-}" --arg head_repository "${head_repository:-}" '
    .number == $pr and .state == "open" and .base.repo.full_name == $repository and
    .base.sha == $base and .head.sha == $head and .head.ref == $branch and
    (.base.ref | type) == "string" and (.base.ref | length) > 0 and
    (.head.repo.full_name | type) == "string" and (.head.repo.full_name | length) > 0 and
    ($base_branch == "" or .base.ref == $base_branch) and
    ($head_repository == "" or .head.repo.full_name == $head_repository)' <<<"$1" >/dev/null
}
pr_json="$(current_pr)"
if ! pr_is_current "${pr_json}"; then
  echo "Source tuple is obsolete; no gate is rerun."
  report_eligible false
  exit 0
fi
head_repository="$(jq -er '.head.repo.full_name' <<<"${pr_json}")"
base_branch="$(jq -er '.base.ref' <<<"${pr_json}")"

# Resolver reruns retain their ID, and latest job snapshots can hide an older
# ambiguous admission. Neither the current nor historical resolver may rerun
# automatically; explicit recovery must establish a separate safe boundary.
resolver_path='.github/workflows/resolve-required-gates.yml'
resolver_json="$(gh api --method GET "/repos/${GITHUB_REPOSITORY}/actions/workflows/resolve-required-gates.yml")"
resolver_id="$(jq -er --arg path "${resolver_path}" '
  select(.name == "Resolve Required Gates" and .path == $path)
  | .id | select(type == "number" and . > 0 and . == floor)' <<<"${resolver_json}")"
current_resolver_json="$(gh api --method GET "/repos/${GITHUB_REPOSITORY}/actions/runs/${GITHUB_RUN_ID}")"
jq -e --argjson id "${GITHUB_RUN_ID}" --argjson workflow_id "${resolver_id}" \
  --arg repository "${GITHUB_REPOSITORY}" --arg path "${resolver_path}" \
  --arg title "Resolve Required Gates workflow-${workflow_id} head-${head_sha} source-${source_run_id}" '
  .id == $id and .workflow_id == $workflow_id and .repository.full_name == $repository and
  .event == "workflow_run" and (.name == "Resolve Required Gates" or .name == $title) and
  (.path == $path or (.path | startswith($path + "@") and length > ($path | length) + 1)) and
  (.display_title | sub(" merge-[0-9A-Fa-f]{40} mode-(required|metadata)$"; "")) == ($title | sub(" merge-[0-9A-Fa-f]{40} mode-(required|metadata)$"; "")) and .run_attempt == 1 and .status == "in_progress" and
  (.head_sha | type) == "string" and (.head_sha | test("^[0-9A-Fa-f]{40}$")) and
  (try (.created_at | fromdateiso8601 | type == "number") catch false)' <<<"${current_resolver_json}" >/dev/null ||
  fail_closed "Current resolver identity or first attempt is unproved; explicit recovery is required."
current_resolver_created="$(jq -er '.created_at' <<<"${current_resolver_json}")"

# Supplementary statuses may withhold native proof but never replace it.
# This phase does not enter the legacy targeted-rerun admission protocol.
if [[ "${resolution_phase}" == reconcile ]]; then
  latest_barrier() {
    local inventory='[]' page rows prefix found
    # GitHub returns newest first; stop at the first exact context, regardless
    # of its actor. Exhaust history only to establish absence, never ownership.
    for page in {1..10}; do
      rows="$(gh api --method GET "/repos/${GITHUB_REPOSITORY}/statuses/${head_sha}" -f per_page=100 -f page="${page}")" || return 1
      prefix="$(jq -ce --arg context "${gate_name}" '
        if type != "array" or length > 100 then error("invalid status page") else . end
        | (map(if type == "object" then .context == $context else false end) | index(true)) as $index
        | {found: ($index != null), rows: (if $index == null then . else .[0:($index + 1)] end)}' <<<"${rows}")" || return 1
      found="$(jq -r .found <<<"${prefix}")"
      inventory="$(jq -cs '.[0] + .[1].rows' <(printf '%s\n' "${inventory}") <(printf '%s\n' "${prefix}"))" || return 1
      jq -e --arg url "https://api.github.com/repos/${GITHUB_REPOSITORY}/statuses/${head_sha}" '
        all(.[]; type == "object" and (.context | type) == "string" and (.context | length) > 0 and
          (.id | type) == "number" and .id > 0 and (.id | floor) == .id and .url == $url) and
        ([.[].id] | unique | length) == length' <<<"${inventory}" >/dev/null || return 1
      if [[ "${found}" == true ]]; then jq -c '.[-1]' <<<"${inventory}"; return 0; fi
      if [[ "$(jq length <<<"${rows}")" -lt 100 ]]; then printf 'null\n'; return 0; fi
    done
    return 1 # Budget exhaustion cannot establish absence.
  }
  barrier="$(latest_barrier)" || fail_closed "Supplementary status inventory is unavailable or ambiguous."
  if [[ "${barrier}" == null ]]; then exit 0; fi
  if ! jq -e '(.state == "pending" or .state == "failure" or .state == "error") and .creator.id == 41898282 and
      .creator.login == "github-actions[bot]" and .creator.type == "Bot" and
      (.id | type == "number" and . > 0 and . == floor)' <<<"${barrier}" >/dev/null; then
    exit 0 # Foreign or already terminal statuses are not ours to modify.
  fi
  target_url="$(jq -er '.target_url' <<<"${barrier}")"
  url_prefix="https://github.com/${GITHUB_REPOSITORY}/actions/runs/"
  [[ "${target_url}" == "${url_prefix}"* ]] || exit 0
  target_suffix="${target_url#"${url_prefix}"}"
  [[ "${target_suffix}" =~ ^([1-9][0-9]*)/attempts/([1-9][0-9]*)$ ]] || exit 0
  bridge_run_id="${BASH_REMATCH[1]}"
  bridge_attempt="${BASH_REMATCH[2]}"
  bridge_native() {
    local target jobs check check_id historical_title
    target="$(gh api --method GET "/repos/${GITHUB_REPOSITORY}/actions/runs/${bridge_run_id}/attempts/${bridge_attempt}")" || return 1
    historical_title="$(jq -er --arg name "${workflow_name}" --arg pr "${pr_number}" --arg head "${head_sha}" '
      .display_title as $value | $value
      | capture("^(?<name>.*) pr-(?<pr>[1-9][0-9]*) base-(?<base>[0-9A-Fa-f]{40}) head-(?<head>[0-9A-Fa-f]{40})( merge-[0-9A-Fa-f]{40} mode-(required|metadata))?$")
      | select(.name == $name and .pr == $pr and .head == $head) | $value' <<<"${target}")" || return 1
    jq -e --argjson id "${bridge_run_id}" --argjson attempt "${bridge_attempt}" \
      --argjson workflow "${workflow_id}" --arg repo "${GITHUB_REPOSITORY}" \
      --arg head_repo "${head_repository}" --arg head "${head_sha}" --arg branch "${head_branch}" \
      --arg title "${historical_title}" --arg name "${workflow_name}" --arg path "${workflow_file}" --argjson pr "${pr_number}" '
      .id == $id and .run_attempt == $attempt and .workflow_id == $workflow and
      .repository.full_name == $repo and .head_repository.full_name == $head_repo and
      .head_sha == $head and .head_branch == $branch and (.display_title | sub(" merge-[0-9A-Fa-f]{40} mode-(required|metadata)$"; "")) == ($title | sub(" merge-[0-9A-Fa-f]{40} mode-(required|metadata)$"; "")) and
      (.name == $name or ((.name // "") | sub(" merge-[0-9A-Fa-f]{40} mode-(required|metadata)$"; "")) == ($title | sub(" merge-[0-9A-Fa-f]{40} mode-(required|metadata)$"; ""))) and
      (.path == $path or (.path | startswith($path + "@") and length > ($path | length) + 1)) and
      .event == "pull_request" and
      ((.status == "completed" and (.conclusion | type == "string" and length > 0)) or
       ((.status == "queued" or .status == "in_progress" or .status == "waiting" or
         .status == "pending" or .status == "requested") and .conclusion == null)) and
      (.pull_requests | type == "array") and
      ((.pull_requests | length) == 0 or any(.pull_requests[]; .number == $pr))' <<<"${target}" >/dev/null || return 1
    jobs="$(gh api --method GET "/repos/${GITHUB_REPOSITORY}/actions/runs/${bridge_run_id}/attempts/${bridge_attempt}/jobs" \
      -f per_page=100 --paginate --slurp)" || return 1
    jobs="$(jq -ce --arg name "${gate_name}" --arg head "${head_sha}" --argjson run "${bridge_run_id}" '
      if type != "array" or length == 0 or any(.[]; type != "object" or (.jobs | type) != "array")
      then error("malformed jobs") else . end
      | .[0].total_count as $total
      | if ($total | type) != "number" or $total < 0 or ($total | floor) != $total or
          any(.[]; .total_count != $total) or ([.[].jobs[]] | length) != $total or
          ([.[].jobs[].id] | unique | length) != $total then error("incomplete jobs") else . end
      | [.[].jobs[] | select(.name == $name)]
      | if length != 1 then error("ambiguous gate") else .[0] end
      | select(.run_id == $run and .head_sha == $head)
      | select((.status == "completed" and (.conclusion | type == "string" and length > 0)) or
          ((.status == "queued" or .status == "in_progress" or .status == "waiting" or
            .status == "pending" or .status == "requested") and .conclusion == null))
' <<<"${jobs}")" || return 1
    check_id="$(jq -er '.check_run_url | capture("/check-runs/(?<id>[1-9][0-9]*)$").id' <<<"${jobs}")" || return 1
    check="$(gh api --method GET "/repos/${GITHUB_REPOSITORY}/check-runs/${check_id}")" || return 1
    jq -e --argjson id "${check_id}" --arg head "${head_sha}" --arg name "${gate_name}" \
      --argjson job "${jobs}" '
      .id == $id and .app.id == 15368 and .app.slug == "github-actions" and
      .head_sha == $head and .name == $name and .status == $job.status and
      .conclusion == $job.conclusion' <<<"${check}" >/dev/null || return 1
    # Keep the full native snapshot for the immediate pre-POST comparison.
    jq -cn --argjson run "${target}" --argjson job "${jobs}" --argjson check "${check}" \
      '{run: $run, job: $job, check: $check}'
  }
  native="$(bridge_native)" || fail_closed "Supplementary barrier lacks bound native metadata evidence."
  # Historical metadata proves ownership, including an acknowledged publication
  # followed by cancellation/failure. It never supplies current-base proof.
  jq -e '[.job.steps[]? | select(.name == "Publish pending required gate status" and
    ((.status == "in_progress" and .conclusion == null) or
     (.status == "completed" and (.conclusion == "success" or .conclusion == "failure" or
       .conclusion == "cancelled" or .conclusion == "timed_out" or .conclusion == "action_required"))))]
    | length == 1' <<<"${native}" >/dev/null ||
    fail_closed "Supplementary barrier lacks attributable publication ownership."
  assessment_output="$(mktemp)"
  trap 'rm -f "$assessment_output"' EXIT
  terminal_state=failure
  selected_native=''
  # Exclude the historical metadata barrier, not the completion callback's
  # original run. The selector still applies its exact CURRENT base/head tuple.
  if GITHUB_EVENT_NAME=pull_request GITHUB_RUN_ID="${bridge_run_id}" \
    BASE_REF="${base_branch}" BASE_SHA="${base_sha}" HEAD_SHA="${head_sha}" PR_NUMBER="${pr_number}" \
    REQUIRED_GATE_NAME="${gate_name}" EXPECTED_WORKFLOW_NAME="${workflow_name}" \
    EXPECTED_WORKFLOW_FILE="${workflow_filename}" EXPECTED_WORKFLOW_PATH="${workflow_file}" \
    REQUIRED_GATE_INCLUDE_SOURCE=true GITHUB_OUTPUT="${assessment_output}" \
    bash "$(dirname "${BASH_SOURCE[0]}")/assess-required-gate.sh"; then
    if [[ "$(<"${assessment_output}")" == assessment=dependency-deferred ]]; then exit 0; fi
    selected="$(jq -Rsc '
      split("\n") | map(select(length > 0) | split("="))
      | if length != 5 or any(.[]; length != 2) or (map(.[0]) | unique | length) != 5
        then error("ambiguous source provenance") else map({key: .[0], value: .[1]}) | from_entries end
      | select(.assessment == "success")
      | select((keys | sort) == (["assessment", "source_run_id", "source_job_id", "source_check_run_id", "source_run_attempt"] | sort))
      | select([.source_run_id, .source_job_id, .source_check_run_id, .source_run_attempt]
          | all(.[]; test("^[1-9][0-9]*$")))' "${assessment_output}")" ||
      fail_closed "Selected source provenance is unavailable."
    [[ -n "${selected}" ]] || fail_closed "Selected source provenance is malformed."
    selected_run="$(jq -r .source_run_id <<<"${selected}")"
    selected_job="$(jq -r .source_job_id <<<"${selected}")"
    selected_check="$(jq -r .source_check_run_id <<<"${selected}")"
    selected_attempt="$(jq -r .source_run_attempt <<<"${selected}")"
    selected_source_title="${workflow_name} pr-${pr_number} base-${base_sha} head-${head_sha}"
    selected_source_native() {
      local run job check preserve_step_state recovered
      run="$(gh api --method GET "/repos/${GITHUB_REPOSITORY}/actions/runs/${selected_run}/attempts/${selected_attempt}")" || return 1
      jq -e --argjson id "${selected_run}" --argjson attempt "${selected_attempt}" --argjson workflow "${workflow_id}" \
        --arg repo "${GITHUB_REPOSITORY}" --arg head_repo "${head_repository}" --arg head "${head_sha}" \
        --arg branch "${head_branch}" --arg title "${selected_source_title}" --arg name "${workflow_name}" \
        --arg path "${workflow_file}" --argjson pr "${pr_number}" '
        .id == $id and .run_attempt == $attempt and .workflow_id == $workflow and
        .repository.full_name == $repo and .head_repository.full_name == $head_repo and
        .head_sha == $head and .head_branch == $branch and (.display_title | sub(" merge-[0-9A-Fa-f]{40} mode-(required|metadata)$"; "")) == ($title | sub(" merge-[0-9A-Fa-f]{40} mode-(required|metadata)$"; "")) and
        (.name == $name or ((.name // "") | sub(" merge-[0-9A-Fa-f]{40} mode-(required|metadata)$"; "")) == ($title | sub(" merge-[0-9A-Fa-f]{40} mode-(required|metadata)$"; ""))) and
        (.path == $path or (.path | startswith($path + "@") and length > ($path | length) + 1)) and
        .event == "pull_request" and .status == "completed" and (.pull_requests | type == "array") and
        ((.pull_requests | length) == 0 or any(.pull_requests[]; .number == $pr))' <<<"${run}" >/dev/null || return 1
      job="$(gh api --method GET "/repos/${GITHUB_REPOSITORY}/actions/jobs/${selected_job}")" || return 1
      jq -e --argjson id "${selected_job}" --argjson run "${selected_run}" --argjson attempt "${selected_attempt}" \
        --arg name "${gate_name}" --arg head "${head_sha}" \
        --arg url "https://api.github.com/repos/${GITHUB_REPOSITORY}/check-runs/${selected_check}" '
        .id == $id and .run_id == $run and .run_attempt == $attempt and .head_sha == $head and
        .name == $name and .status == "completed" and .conclusion == "success" and .check_run_url == $url' \
        <<<"${job}" >/dev/null || return 1
      preserve_step_state="$(jq -er '
        if .steps == null then "absent"
        elif (.steps | type) != "array" or any(.steps[]; type != "object" or (.name | type) != "string") then
          error("malformed selected job steps")
        else
          [.steps[] | select(.name == "Preserve successful required gate on metadata-only edit")] as $matches
          | if ($matches | length) == 0 then "absent"
            elif ($matches | length) > 1 then "duplicate"
            elif $matches[0].status == "completed" and $matches[0].conclusion == "skipped" then "skipped"
            else "conflict" end
        end
      ' <<<"${job}")" || return 1
      if [[ "${preserve_step_state}" == absent ]]; then
        [[ "${workflow_file}" == ".github/workflows/ci.yml" &&
          "${workflow_name}" == "CI — Validation" && "${gate_name}" == "Validation Gate" ]] || return 1
        recovered="$(bash "$(dirname "${BASH_SOURCE[0]}")/validate-exact-attempt-gate.sh" \
          "${selected_run}" "${selected_attempt}" "${selected_job}" "${selected_check}" \
          "${gate_name}" "${workflow_id}" "${workflow_name}" "${workflow_file}" \
          "${selected_source_title}" "${pr_number}" "${base_sha}" "${head_sha}" \
          "${head_branch}" "${GITHUB_REPOSITORY}" "${head_repository}" \
          completed success "" "" "" true)" || return 1
        printf '%s\n' "${recovered}"
        return 0
      fi
      [[ "${preserve_step_state}" == skipped ]] || return 1
      check="$(gh api --method GET "/repos/${GITHUB_REPOSITORY}/check-runs/${selected_check}")" || return 1
      jq -e --argjson id "${selected_check}" --arg head "${head_sha}" --arg name "${gate_name}" '
        .id == $id and .app.id == 15368 and .app.slug == "github-actions" and .head_sha == $head and
        .name == $name and .status == "completed" and .conclusion == "success"' <<<"${check}" >/dev/null || return 1
      jq -cnS --argjson run "${run}" --argjson job "${job}" --argjson check "${check}" \
        '{run: $run, jobs: null, job: $job, check: $check}'
    }
    selected_native="$(selected_source_native)" || fail_closed "Selected current-base source lacks independent native proof."
    terminal_state=success
  fi
  pr_json="$(current_pr)"
  pr_is_current "${pr_json}" || exit 0
  fresh_native="$(bridge_native)" || fail_closed "Native supplementary evidence changed or became unavailable."
  [[ "${fresh_native}" == "${native}" ]] || exit 0
  if [[ "${terminal_state}" == success ]]; then
    fresh_selected="$(selected_source_native)" || fail_closed "Selected current-base native proof became unavailable."
    [[ "${fresh_selected}" == "${selected_native}" ]] || exit 0
  fi
  fresh_barrier="$(latest_barrier)" || fail_closed "Latest supplementary status became unavailable."
  [[ "${fresh_barrier}" == "${barrier}" ]] || exit 0
  # Commit Status writes have no conditional-update primitive. Do not replay an
  # unacknowledged POST; later callbacks re-read the latest native/API evidence.
  gh api --method POST "/repos/${GITHUB_REPOSITORY}/statuses/${head_sha}" \
    -f state="${terminal_state}" -f context="${gate_name}" -f target_url="${target_url}" \
    -f description="Metadata gate original proof: ${terminal_state}" >/dev/null ||
    fail_closed "Supplementary status POST was rejected or ambiguous."
  exit 0
fi

# A capped exact-head query bounds both target discovery and the native history
# window. Resolver completions cannot predate their source creation. Twenty
# retained sources is the source-discovery limit. Resolver history uses
# separate bounded pagination; partial evidence always requires recovery.
evidence_limit=20
source_listing_read_limit=3
source_listing_attempt=0
source_listing_result=''
while (( source_listing_attempt < source_listing_read_limit )); do
  source_listing_attempt=$((source_listing_attempt + 1))
  run_pages="$(gh api --method GET "/repos/${GITHUB_REPOSITORY}/actions/workflows/${workflow_filename}/runs" \
    -f event=pull_request -f head_sha="${head_sha}" -f per_page="${evidence_limit}")"
  if ! source_listing_result="$(jq -cer --argjson limit "${evidence_limit}" --argjson source "${source_run_id}" \
    --argjson workflow_id "${workflow_id}" --arg repository "${GITHUB_REPOSITORY}" --arg head "${head_sha}" '
    def listed_count:
      if type != "object" then null
      elif (.workflow_runs | type) == "array" then (.workflow_runs | length) else null end;
    def source_present:
      if type != "object" then false
      elif (.workflow_runs | type) == "array" then
        any(.workflow_runs[]; if type == "object" then .id == $source else false end)
      else false end;
    def outcome($classification): {
      classification: $classification,
      total_count: (if type == "object" then (.total_count // null) else null end),
      returned_rows: listed_count,
      source_present: source_present
    };
    if type != "object" then outcome("malformed-response")
    elif (.workflow_runs | type) != "array" then outcome("malformed-workflow-runs")
    elif (.total_count | type) != "number" or .total_count < 0 or .total_count != (.total_count | floor) then
      outcome("malformed-total-count")
    elif .total_count > $limit then outcome("overflow-total-count")
    elif any(.workflow_runs[]; type != "object") then outcome("malformed-row")
    elif any(.workflow_runs[];
      (.id | type) != "number" or .id <= 0 or .id != (.id | floor)) then outcome("malformed-row-id")
    elif any(.workflow_runs[]; (.repository | type) != "object") then outcome("malformed-row-repository")
    elif any(.workflow_runs[];
      .workflow_id != $workflow_id or .repository.full_name != $repository or
      .head_sha != $head or .event != "pull_request") then outcome("identity-mismatch")
    elif any(.workflow_runs[];
      (.created_at | type) != "string" or
      (try (.created_at | fromdateiso8601 | type == "number") catch false | not)) then
      outcome("malformed-created-at")
    elif ([.workflow_runs[].id] | unique | length) != (.workflow_runs | length) then
      outcome("duplicate-row-id")
    elif (.workflow_runs | length) > .total_count then outcome("malformed-row-count")
    elif (.workflow_runs | length) < .total_count then outcome("incomplete-row-count")
    elif (source_present | not) then outcome("incomplete-missing-source")
    else outcome("complete") end' <<<"${run_pages}")"; then
    fail_closed "Exact-head source listing response is not valid JSON."
  fi
  source_listing_classification="$(jq -er '.classification' <<<"${source_listing_result}")"
  case "${source_listing_classification}" in
    complete)
      break
      ;;
    incomplete-row-count|incomplete-missing-source)
      source_listing_diagnostics="$(jq -er '[.classification, (.total_count // "unknown"), (.returned_rows // "unknown"), .source_present] | @tsv' \
        <<<"${source_listing_result}")"
      if (( source_listing_attempt == source_listing_read_limit )); then
        fail_closed "Exact-head source coverage remains incomplete after ${source_listing_attempt} reads: classification=${source_listing_classification}, total_count=$(jq -r '.total_count // "unknown"' <<<"${source_listing_result}"), returned_rows=$(jq -r '.returned_rows // "unknown"' <<<"${source_listing_result}"), source_present=$(jq -r '.source_present' <<<"${source_listing_result}"), limit=${evidence_limit}."
      fi
      echo "Exact-head source listing is incomplete (read ${source_listing_attempt}/${source_listing_read_limit}): ${source_listing_diagnostics}; limit=${evidence_limit}." >&2
      if (( source_listing_attempt == 1 )); then sleep 1; else sleep 2; fi
      ;;
    *)
      fail_closed "Exact-head source coverage rejected: classification=${source_listing_classification}, total_count=$(jq -r '.total_count // "unknown"' <<<"${source_listing_result}"), returned_rows=$(jq -r '.returned_rows // "unknown"' <<<"${source_listing_result}"), source_present=$(jq -r '.source_present' <<<"${source_listing_result}"), limit=${evidence_limit}."
      ;;
  esac
done
target_ids="$(jq -er '.workflow_runs[].id' <<<"${run_pages}")"

# Native resolver job/step evidence carries the conservative recovery boundary
# across invocations. A failed or incomplete admission may have sent a POST;
# subsequent callbacks must not guess from a still-visible target attempt 1.
assert_no_ambiguous_admission() {
  local resolver_pages resolver_page history_total history_page history_page_count expected_page_records
  local prior_ids prior_id prior_json prior_jobs prior_head equal_time_waiting
  local prior_admitted_ids prior_admitted_id
  # The REST search ceiling is 1,000 records. Fetch explicit pages so neither
  # an oversized response nor pagination can start an unbounded history scan.
  resolver_pages='[]'
  history_total=0
  history_page_count=1
  for (( history_page=1; history_page<=history_page_count; history_page++ )); do
    resolver_page="$(gh api --method GET "/repos/${GITHUB_REPOSITORY}/actions/workflows/resolve-required-gates.yml/runs" \
      -f event=workflow_run -f created=">=${history_start}" -f per_page=100 -f page="${history_page}")"
    jq -e '(.workflow_runs | type) == "array" and
      (.total_count | type) == "number" and .total_count > 0 and
      .total_count == (.total_count | floor) and .total_count <= 1000' \
      <<<"${resolver_page}" >/dev/null ||
      fail_closed "Resolver history is malformed or exceeds the 1,000-record API ceiling."
    if (( history_page == 1 )); then
      history_total="$(jq -er '.total_count' <<<"${resolver_page}")"
      history_page_count=$(( (history_total + 99) / 100 ))
    fi
    expected_page_records=$(( history_total - (history_page - 1) * 100 ))
    if (( expected_page_records > 100 )); then expected_page_records=100; fi
    jq -e --argjson total "${history_total}" --argjson count "${expected_page_records}" '
      .total_count == $total and (.workflow_runs | length) == $count' \
      <<<"${resolver_page}" >/dev/null ||
      fail_closed "Resolver history page coverage or total count is inconsistent."
    resolver_pages="$(printf '%s\n%s\n' "${resolver_pages}" "${resolver_page}" | \
      jq -cs '.[0] + .[1].workflow_runs')"
  done
  prior_ids="$(jq -r --argjson workflow_id "${resolver_id}" --argjson current "${GITHUB_RUN_ID}" \
    --argjson total "${history_total}" --arg created "${history_start}" \
    --arg repository "${GITHUB_REPOSITORY}" --arg path "${resolver_path}" \
    --arg prefix "Resolve Required Gates workflow-${workflow_id} head-${head_sha} source-" '
    if length != $total or ([.[].id] | unique | length) != $total or
        (any(.[]; .id == $current) | not) then error("incomplete or duplicate resolver history") else . end
    | if any(.[];
        (.id | type) != "number" or .id <= 0 or .id != (.id | floor) or
        .workflow_id != $workflow_id or .repository.full_name != $repository or .event != "workflow_run" or
        (.display_title | type) != "string" or
        (try ((.created_at | fromdateiso8601) >= ($created | fromdateiso8601)) catch false | not))
      then error("unattributable resolver history") else . end
    | [.[]
      | select(.workflow_id == $workflow_id and .id != $current and
          .repository.full_name == $repository and .event == "workflow_run" and
          (.path == $path or (.path | startswith($path + "@") and length > ($path | length) + 1)) and
          (.display_title | startswith($prefix)) and
          (.display_title | ltrimstr($prefix) | test("^[1-9][0-9]*$")))
      | .id | select(type == "number" and . > 0 and . == floor)] | unique | .[]' <<<"${resolver_pages}")"
  while IFS= read -r prior_id; do
    [[ -n "${prior_id}" ]] || continue
    prior_json="$(jq -cer --argjson id "${prior_id}" '.[] | select(.id == $id)' <<<"${resolver_pages}")"
    jq -e '.run_attempt == 1' <<<"${prior_json}" >/dev/null ||
      fail_closed "Matching resolver history contains a rerun or unknown attempt; explicit recovery is required."
    prior_head="$(jq -er '.head_sha | select(type == "string" and test("^[0-9A-Fa-f]{40}$"))' <<<"${prior_json}")"
    # Under this exact workflow/head concurrency group, a later first-attempt
    # callback still pending or queued cannot have reached admission. Require
    # native creation ordering; listener revision movement cannot start it.
    # Missing steps in any
    # other state remain potentially admitting evidence, never a clean no-op.
    if jq -e --arg created "${current_resolver_created}" '
      (.status == "pending" or .status == "queued") and .conclusion == null and
      (try ((.created_at | fromdateiso8601) > ($created | fromdateiso8601)) catch false)' \
      <<<"${prior_json}" >/dev/null; then
      continue
    fi
    # Native creation timestamps have second precision. A tied callback needs
    # explicit first-attempt job evidence that nothing started, without guessing
    # order from run IDs or ignoring arbitrary missing admission steps.
    equal_time_waiting=false
    if jq -e --arg created "${current_resolver_created}" '
      (.status == "pending" or .status == "queued") and .conclusion == null and
      (try ((.created_at | fromdateiso8601) == ($created | fromdateiso8601)) catch false)' \
      <<<"${prior_json}" >/dev/null; then
      equal_time_waiting=true
    fi
    prior_jobs="$(gh api --method GET "/repos/${GITHUB_REPOSITORY}/actions/runs/${prior_id}/attempts/1/jobs" \
      -f per_page="${evidence_limit}")"
    jq -e --argjson limit "${evidence_limit}" '
      (.jobs | type) == "array" and (.total_count | type) == "number" and
      .total_count >= 0 and .total_count <= $limit and
      .total_count == (.total_count | floor) and (.jobs | length) == .total_count and
      ([.jobs[].id] | unique | length) == .total_count' <<<"${prior_jobs}" >/dev/null ||
      fail_closed "Prior resolver job coverage is malformed or incomplete."
    # Concurrency may evict a pending callback before allocating any job. Only
    # an attributable cancelled first attempt with complete explicit zero-job
    # coverage proves it never reached admission; missing jobs are not proof.
    if jq -e '.status == "completed" and .conclusion == "cancelled"' <<<"${prior_json}" >/dev/null &&
      jq -e '.total_count == 0 and .jobs == []' <<<"${prior_jobs}" >/dev/null; then
      continue
    fi
    prior_admitted_ids="$(jq -ce --argjson prior_id "${prior_id}" --argjson limit "${evidence_limit}" \
      --arg head "${prior_head}" --argjson equal_time_waiting "${equal_time_waiting}" '
      [.jobs[] | select(.name == "Resolve deferred metadata gate")]
      | if length != 1 then error("missing resolver job") else .[0] end
      | if (.id | type) != "number" or .id <= 0 or .id != (.id | floor) or
          .run_id != $prior_id or .head_sha != $head then error("unattributable resolver job") else . end
      | if $equal_time_waiting then
          if .status == "queued" and .conclusion == null and
          has("started_at") and .started_at == null and
          has("completed_at") and .completed_at == null and
          (.steps | type) == "array" and
          all(.steps[]; .status == "queued" and has("conclusion") and .conclusion == null)
          then [] else error("waiting resolver job may have started") end
        elif .conclusion == "skipped" then []
        else
          [.steps[]? | select(.name == "Admit deferred gate reruns")] as $admission
          | if ($admission | length) != 1 or $admission[0].status != "completed" then
              error("missing or incomplete admission")
            elif $admission[0].conclusion == "skipped" then []
            elif $admission[0].conclusion == "success" then
              "Confirm admitted deferred gate jobs " as $prefix
              | [.steps[]? | select((.name | type) == "string" and (.name | startswith($prefix)))] as $confirmation
              | if ($confirmation | length) != 1 or $confirmation[0].status != "completed" or
                  $confirmation[0].conclusion != "success" then error("unconfirmed admission") else . end
              | $confirmation[0].name | ltrimstr($prefix) as $encoded
              | $encoded | fromjson
              | if type != "array" then error("malformed admitted job IDs") else . end
              | if length > $limit or (unique | length) != length or tojson != $encoded or
                  (all(.[]; type == "number" and . > 0 and . == floor) | not) then
                  error("malformed admitted job IDs") else . end
            else error("ambiguous admission") end
        end' <<<"${prior_jobs}")" ||
      fail_closed "Prior matching resolver admission is ambiguous or failed; explicit recovery is required."
    while IFS= read -r prior_admitted_id; do
      previously_admitted_jobs["${prior_admitted_id}"]=true
    done < <(jq -r '.[]' <<<"${prior_admitted_ids}")
  done <<<"${prior_ids}"
}
declare -A previously_admitted_jobs=()
# Return a gate job identity only from a completed first attempt with the distinct
# deferred failure, created no later than this resolver. This keeps every
# admitting resolver inside the retained target's history window even when an
# older source expires. Per-attempt lookup avoids mistaking old jobs for a current
# attempt; any human rerun also consumes the automatic allowance.
deferred_job_identity() {
  local target_run_id="$1" target_json jobs_json
  target_json="$(gh api --method GET "/repos/${GITHUB_REPOSITORY}/actions/runs/${target_run_id}")" || return 1
  if ! jq -e --argjson id "${target_run_id}" --argjson workflow_id "${workflow_id}" \
    --arg repository "${GITHUB_REPOSITORY}" --arg head_repository "${head_repository}" \
    --arg head "${head_sha}" --arg branch "${head_branch}" --arg title "${source_title}" \
    --arg name "${workflow_name}" --arg path "${workflow_file}" --argjson pr "${pr_number}" \
    --arg resolver_created "${current_resolver_created}" '
    .id == $id and .workflow_id == $workflow_id and
    (.name == $name or ((.name // "") | sub(" merge-[0-9A-Fa-f]{40} mode-(required|metadata)$"; "")) == ($title | sub(" merge-[0-9A-Fa-f]{40} mode-(required|metadata)$"; ""))) and
    (.path == $path or (.path | startswith($path + "@") and length > ($path | length) + 1)) and
    .repository.full_name == $repository and .head_repository.full_name == $head_repository and
    .head_sha == $head and .head_branch == $branch and (.display_title | sub(" merge-[0-9A-Fa-f]{40} mode-(required|metadata)$"; "")) == ($title | sub(" merge-[0-9A-Fa-f]{40} mode-(required|metadata)$"; "")) and
    .event == "pull_request" and .status == "completed" and .conclusion == "failure" and
    .run_attempt == 1 and (.created_at | type) == "string" and
    (try ((.created_at | fromdateiso8601) <= ($resolver_created | fromdateiso8601)) catch false) and
    (.pull_requests | type) == "array" and
    ((.pull_requests | length) == 0 or any(.pull_requests[]; .number == $pr))' \
    <<<"${target_json}" >/dev/null; then
    return 0
  fi
  jobs_json="$(gh api --method GET "/repos/${GITHUB_REPOSITORY}/actions/runs/${target_run_id}/attempts/1/jobs" \
    -f per_page=100 --paginate --slurp)" || return 1
  jq -er --arg name "${gate_name}" --arg head "${head_sha}" --argjson run_id "${target_run_id}" \
    --arg created "$(jq -er .created_at <<<"${target_json}")" '
    if type != "array" or length == 0 then error("malformed or incomplete target jobs")
    elif any(.[]; type != "object" or (.jobs | type) != "array") then error("malformed or incomplete target jobs")
    else
      .[0].total_count as $total
      | if all(.[]; (.total_count | type) == "number" and .total_count >= 0 and
            .total_count == (.total_count | floor) and .total_count == $total)
          and ([.[].jobs[]] | length) == $total
          and all(.[].jobs[]; type == "object" and (.id | type) == "number" and
            .id > 0 and .id == (.id | floor))
          and ([.[].jobs[].id] | unique | length) == $total
        then . else error("malformed or incomplete target jobs") end
    end
    | [.[].jobs[] | select(.name == $name)]
    | if length != 1 then empty else .[0] end
    | select(.run_id == $run_id and .head_sha == $head and .status == "completed" and .conclusion == "failure")
    | select([.steps[]? | select(.name == "Preserve successful required gate on metadata-only edit" and
        .status == "completed" and .conclusion == "success")] | length == 1)
    | select([.steps[]? | select(.name == "Report dependency-deferred required gate" and
        .status == "completed" and .conclusion == "failure")] | length == 1)
    | select(.id | type == "number" and . > 0 and . == floor)
    | [.id, $created] | @tsv' <<<"${jobs_json}" || {
      local jq_status=$?
      # jq exits 4 for an empty selection: an ordinary failure is not deferred.
      [[ "${jq_status}" == 4 ]] || return "${jq_status}"
    }
}

# Freeze eligible native run/job identities before choosing the history floor.
# Later eligibility changes cannot introduce a target outside this covered set.
declare -A candidate_identities=()
candidate_ids=()
candidate_created=()
while IFS= read -r target_run_id; do
  [[ -n "${target_run_id}" ]] || continue
  identity="$(deferred_job_identity "${target_run_id}")"
  [[ -n "${identity}" ]] || continue
  candidate_ids+=("${target_run_id}")
  candidate_identities["${target_run_id}"]="${identity}"
  candidate_created+=("${identity#*$'\t'}")
done <<<"${target_ids}"
if (( ${#candidate_ids[@]} == 0 )); then
  report_eligible false
  exit 0
fi
history_start="$(jq -nr --args '$ARGS.positional | min_by(fromdateiso8601)' "${candidate_created[@]}")"
if [[ "${resolution_phase}" == admit ]]; then
  assert_no_ambiguous_admission
fi

assessment_output="$(mktemp)"
trap 'rm -f "$assessment_output"' EXIT
eligible=false
admitted_job_ids=()
for target_run_id in "${candidate_ids[@]}"; do
  identity="${candidate_identities["${target_run_id}"]}"
  job_id="${identity%%$'\t'*}"
  [[ "${previously_admitted_jobs["${job_id}"]:-}" != true ]] || continue
  : >"${assessment_output}"
  # The child assesses an already-validated target pull_request context. It
  # shares the action's exact source selection and cannot write remote state.
  if ! GITHUB_EVENT_NAME=pull_request GITHUB_RUN_ID="${target_run_id}" \
    BASE_REF="${base_branch}" BASE_SHA="${base_sha}" HEAD_SHA="${head_sha}" PR_NUMBER="${pr_number}" \
    REQUIRED_GATE_NAME="${gate_name}" EXPECTED_WORKFLOW_NAME="${workflow_name}" \
    EXPECTED_WORKFLOW_FILE="${workflow_filename}" EXPECTED_WORKFLOW_PATH="${workflow_file}" \
    GITHUB_OUTPUT="${assessment_output}" \
    bash "$(dirname "${BASH_SOURCE[0]}")/assess-required-gate.sh"; then
    fail_closed "Original proof is inconclusive or failed; no gate is rerun."
  fi
  [[ "$(<"${assessment_output}")" == 'assessment=success' ]] || continue
  pr_json="$(current_pr)"
  pr_is_current "${pr_json}" || continue
  # Immediate re-read under workflow-level serialization. This suppresses
  # duplicates practically; the API does not document conditional POSTs.
  fresh_identity="$(deferred_job_identity "${target_run_id}")"
  [[ "${fresh_identity}" == "${identity}" ]] || continue
  eligible=true
  [[ "${resolution_phase}" != preflight ]] || continue
  if ! gh api --method POST "/repos/${GITHUB_REPOSITORY}/actions/jobs/${job_id}/rerun" >/dev/null; then
    fail_closed "Targeted rerun outcome is ambiguous or rejected; do not replay the POST. Explicit recovery is required."
  fi
  admitted_job_ids+=("${job_id}")
  previously_admitted_jobs["${job_id}"]=true
  echo "Admitted one targeted rerun of deferred gate job ${job_id} in run ${target_run_id}."
done
if [[ "${resolution_phase}" == preflight ]]; then
  report_eligible "${eligible}"
else
  # Publish only after all POSTs were acknowledged. Partial/ambiguous execution
  # has no successful confirmation step and blocks subsequent automation.
  admitted_ids_json="$(jq -cn --args '$ARGS.positional | map(tonumber)' "${admitted_job_ids[@]}")"
  jq -e --argjson limit "${evidence_limit}" '
    type == "array" and length <= $limit and (unique | length) == length and
    all(.[]; type == "number" and . > 0 and . == floor)' <<<"${admitted_ids_json}" >/dev/null ||
    fail_closed "Acknowledged job IDs are not a bounded attributable set."
  printf 'accepted_job_ids=%s\n' "${admitted_ids_json}" >>"${GITHUB_OUTPUT}"
fi
