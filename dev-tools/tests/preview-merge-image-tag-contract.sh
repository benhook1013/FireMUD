#!/usr/bin/env bash
# shellcheck disable=SC2016 # Literal workflow expressions are contract fixtures.
set -euo pipefail
trap 'printf "Preview merge image tag contract failed at line %s.\n" "$LINENO" >&2' ERR

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
RESOLVER="$ROOT_DIR/dev-tools/hosted/preview/resolve-preview-image-tag.sh"
WAITER="$ROOT_DIR/dev-tools/hosted/shared/wait-for-runtime-images.sh"
TEMP_DIR="$(mktemp -d)"
trap 'rm -rf -- "$TEMP_DIR"' EXIT

merge_sha=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa
base_sha=bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb
head_sha=cccccccccccccccccccccccccccccccccccccccc
export merge_sha base_sha head_sha

cat > "$TEMP_DIR/gh" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
if [[ "$*" == *"/actions/workflows/publish-pr-runtime-images.yml/runs?"* ]]; then
  test "$#" = 4
  test "$1 $2 $3" = 'api --paginate --slurp'
  [[ "$4" == *'&per_page=100' ]]
fi
if [[ "$*" == *"/pulls/7" ]]; then
  base_ref="${GH_BASE_REF:-develop}"
  if [[ "${GH_FIXTURE:-}" == empty ]]; then
    printf '%s' '{"changed_files":0,"base":{"ref":"'"$base_ref"'","sha":"dddddddddddddddddddddddddddddddddddddddd","repo":{"full_name":"example/firemud"}},"head":{"sha":"cccccccccccccccccccccccccccccccccccccccc","repo":{"full_name":"example/firemud"}},"merge_commit_sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}'
  elif [[ "${GH_FIXTURE:-}" == incomplete ]]; then
    printf '%s' '{"changed_files":2,"base":{"ref":"'"$base_ref"'","sha":"dddddddddddddddddddddddddddddddddddddddd","repo":{"full_name":"example/firemud"}},"head":{"sha":"cccccccccccccccccccccccccccccccccccccccc","repo":{"full_name":"example/firemud"}},"merge_commit_sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}'
  else
    head_sha=cccccccccccccccccccccccccccccccccccccccc
    if [[ "${GH_FIXTURE:-}" == stale_head ]]; then
      head_sha=dddddddddddddddddddddddddddddddddddddddd
    fi
    printf '%s' '{"changed_files":1,"base":{"ref":"'"$base_ref"'","sha":"dddddddddddddddddddddddddddddddddddddddd","repo":{"full_name":"example/firemud"}},"head":{"sha":"'"$head_sha"'","repo":{"full_name":"example/firemud"}},"merge_commit_sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"}'
  fi
  exit 0
fi
if [[ "$*" == *"/git/ref/heads/"* ]]; then
  case "${GH_FIXTURE:-}" in
    branch_newer_noop|branch_older_jobs_transient)
      printf '{"ref":"refs/heads/develop","object":{"sha":"%s"}}' "$base_sha"
      ;;
    branch_promotion_after_ref_read|branch_inventory_unavailable_after_ref_read)
      touch "$GH_FIXTURE_STATE"
      printf '%s' '{"ref":"refs/heads/develop","object":{"sha":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"}}'
      ;;
    branch_wrong|branch_runs|branch_unpromoted_current|branch_manual_unproved|branch_newer_failed|branch_newer_ambiguous|branch_older_mismatch|branch_older_unproved)
      printf '{"ref":"refs/heads/develop","object":{"sha":"%s"}}' "$head_sha"
      ;;
    branch_ref_unavailable)
      exit 1
      ;;
    branch_ref_malformed)
      printf '%s' '{"ref":"refs/heads/develop","object":{"sha":"not-a-commit-sha"}}'
      ;;
    branch_ref_wrong_branch)
      printf '{"ref":"refs/heads/main","object":{"sha":"%s"}}' "$base_sha"
      ;;
    *)
      printf '%s' '{"ref":"refs/heads/'"${GH_BASE_REF:-develop}"'","object":{"sha":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"}}'
      ;;
  esac
  exit 0
fi
if [[ "$*" == *"/commits/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"* ]]; then
  if [[ "${GH_FIXTURE:-}" == stale_parents ]]; then
    printf '%s' '{"sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","parents":[{"sha":"dddddddddddddddddddddddddddddddddddddddd"},{"sha":"cccccccccccccccccccccccccccccccccccccccc"}]}'
  else
    printf '%s' '{"sha":"aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa","parents":[{"sha":"bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"},{"sha":"cccccccccccccccccccccccccccccccccccccccc"}]}'
  fi
  exit 0
fi
case "${GH_FIXTURE:-}" in
  runtime)
    printf '%s' '[[{"filename":"services/example/src/Main.java","previous_filename":null}]]'
    ;;
  rename)
    printf '%s' '[[{"filename":"docs/runtime.md","previous_filename":"services/example/src/Main.java"}]]'
    ;;
  non_runtime)
    printf '%s' '[[{"filename":"design/example.md","previous_filename":null}]]'
    ;;
  malformed)
    printf '%s' '[[{"filename":"docs/example.md","previous_filename":42}]]'
    ;;
  empty_path)
    printf '%s' '[[{"filename":"","previous_filename":null}]]'
    ;;
  incomplete)
    printf '%s' '[[{"filename":"design/example.md","previous_filename":null}]]'
    ;;
  empty)
    printf '%s' '[[]]'
    ;;
  branch_runs|branch_paginated|branch_obsolete|branch_unpromoted_current|branch_ref_unavailable|branch_ref_malformed|branch_ref_wrong_branch|branch_promotion_after_ref_read|branch_inventory_unavailable_after_ref_read)
    source="$(printf '{"id":103,"run_attempt":2,"status":"completed","conclusion":"success","event":"workflow_run","html_url":"https://example.test/runtime/103","display_title":"Build Runtime Images trusted-branch branch-develop sha-%s","created_at":"2024-09-21T00:02:00Z","repository":{"full_name":"example/firemud"},"head_repository":{"full_name":"example/firemud"}}' "$head_sha")"
    case "$*" in
      *actions/runs/104)
        jq -c '.id = 104 | .created_at = "2024-09-21T00:03:00Z" | .html_url = "https://example.test/runtime/104"' <<<"$source"
        ;;
      *actions/runs/104/attempts/2/jobs?per_page=100)
        printf '%s' '{"total_count":1,"jobs":[{"run_id":104,"run_attempt":2,"name":"Promote Smoke-Tested Runtime Images","status":"completed","conclusion":"success","steps":[{"name":"Promote smoke-tested service digests","status":"completed","conclusion":"success"}]}]}'
        ;;
      *actions/runs/103)
        printf '%s' "$source"
        ;;
      *actions/runs/103/attempts/2/jobs?per_page=100)
        if [[ "$GH_FIXTURE" == branch_runs || "$GH_FIXTURE" == branch_paginated ]]; then
          printf '%s' '{"total_count":1,"jobs":[{"run_id":103,"run_attempt":2,"name":"Promote Smoke-Tested Runtime Images","status":"completed","conclusion":"success","steps":[{"name":"Promote smoke-tested service digests","status":"completed","conclusion":"success"}]}]}'
        else
          printf '%s' '{"total_count":1,"jobs":[{"run_id":103,"run_attempt":2,"name":"Promote Smoke-Tested Runtime Images","status":"completed","conclusion":"skipped","steps":[]}]}'
        fi
        ;;
      *actions/workflows/runtime-images.yml/runs?*)
        if [[ "$GH_FIXTURE" == branch_paginated ]]; then
          test "$#" = 4
          test "$1 $2 $3" = 'api --paginate --slurp'
          [[ "$4" == *'?per_page=100' ]]
          jq -c '[{total_count:101,workflow_runs:[range(200;300) | {id:.}]},
            {total_count:101,workflow_runs:[.]}]' <<<"$source"
        elif [[ "$GH_FIXTURE" == branch_promotion_after_ref_read && -e "$GH_FIXTURE_STATE" ]]; then
          jq -c '[{total_count:2,workflow_runs:[., (.id = 104 | .created_at = "2024-09-21T00:03:00Z"
            | .html_url = "https://example.test/runtime/104")]}]' <<<"$source"
        elif [[ "$GH_FIXTURE" == branch_inventory_unavailable_after_ref_read && -e "$GH_FIXTURE_STATE" ]]; then
          exit 1
        else
          printf '[{"total_count":1,"workflow_runs":[%s]}]' "$source"
        fi
        ;;
      *)
        echo "Unexpected branch runtime-image API request in $GH_FIXTURE fixture" >&2
        exit 2
        ;;
    esac
    ;;
  branch_manual*)
    manual_branch=develop manual_path_ref=develop manual_sha="$head_sha"
    case "$GH_FIXTURE" in
      branch_manual_wrong_branch) manual_branch=main ;;
      branch_manual_wrong_ref) manual_path_ref=main ;;
      branch_manual_wrong_sha) manual_sha="$base_sha" ;;
    esac
    manual="$(jq -cn --arg branch "$manual_branch" --arg pathRef "$manual_path_ref" --arg sha "$manual_sha" '
      {id:102,run_attempt:2,status:"completed",conclusion:"success",event:"workflow_dispatch",
       html_url:"https://example.test/runtime/102",display_title:"Build Runtime Images develop",created_at:"2024-09-21T00:01:00Z",
       head_branch:$branch,head_sha:$sha,path:(".github/workflows/runtime-images.yml@refs/heads/"+$pathRef),
       repository:{full_name:"example/firemud"},head_repository:{full_name:"example/firemud"}}')"
    if [[ "$GH_FIXTURE" == branch_manual_after_skip ]]; then
      native="$(jq -c --arg sha "$head_sha" '.id=103 | .event="workflow_run" |
        .display_title=("Build Runtime Images trusted-branch branch-develop sha-"+$sha) |
        .created_at="2024-09-21T00:02:00Z"' <<<"$manual")"
    fi
    case "$*" in
      *actions/workflows/runtime-images.yml/runs?*)
        if [[ "$GH_FIXTURE" == branch_manual_after_skip ]]; then
          printf '[{"total_count":2,"workflow_runs":[%s,%s]}]' "$native" "$manual"
        else
          printf '[{"total_count":1,"workflow_runs":[%s]}]' "$manual"
        fi
        ;;
      *actions/runs/102) printf '%s' "$manual" ;;
      *actions/runs/103) printf '%s' "$native" ;;
      *actions/runs/103/attempts/2/jobs?per_page=100)
        printf '%s' '{"total_count":1,"jobs":[{"run_id":103,"run_attempt":2,"name":"Promote Smoke-Tested Runtime Images","status":"completed","conclusion":"skipped","steps":[]}]}'
        ;;
      *actions/runs/102/attempts/2/jobs?per_page=100)
        steps='[{"name":"Promote smoke-tested service digests","status":"completed","conclusion":"success"}]'
        [[ "$GH_FIXTURE" != branch_manual_unproved ]] || steps='[]'
        printf '{"total_count":1,"jobs":[{"run_id":102,"run_attempt":2,"name":"Promote Smoke-Tested Runtime Images","status":"completed","conclusion":"success","steps":%s}]}' "$steps"
        ;;
      *) echo "Unexpected manual runtime-image API request in $GH_FIXTURE fixture" >&2; exit 2 ;;
    esac
    ;;
  branch_wrong)
    first="$(printf '{"id":104,"run_attempt":1,"status":"completed","conclusion":"success","event":"workflow_run","html_url":"https://example.test/runtime/104","display_title":"Build Runtime Images trusted-branch branch-main sha-%s","created_at":"2024-09-21T00:02:00Z","repository":{"full_name":"example/firemud"},"head_repository":{"full_name":"example/firemud"}}' "$head_sha")"
    second="$(printf '{"id":105,"run_attempt":1,"status":"completed","conclusion":"success","event":"workflow_run","html_url":"https://example.test/runtime/105","display_title":"Build Runtime Images trusted-branch sha-%s branch-develop","created_at":"2024-09-21T00:03:00Z","repository":{"full_name":"example/firemud"},"head_repository":{"full_name":"example/firemud"}}' "$head_sha")"
    case "$*" in
      *actions/runs/104) printf '%s' "$first" ;;
      *actions/runs/105) printf '%s' "$second" ;;
      *actions/runs/104/attempts/1/jobs?per_page=100|*actions/runs/105/attempts/1/jobs?per_page=100)
        run_id=104
        [[ "$*" != *actions/runs/105/* ]] || run_id=105
        printf '{"total_count":1,"jobs":[{"run_id":%s,"run_attempt":1,"name":"Promote Smoke-Tested Runtime Images","status":"completed","conclusion":"success","steps":[{"name":"Promote smoke-tested service digests","status":"completed","conclusion":"success"}]}]}' "$run_id"
        ;;
      *actions/workflows/runtime-images.yml/runs?*) printf '[{"total_count":2,"workflow_runs":[%s,%s]}]' "$first" "$second" ;;
      *) echo "Unexpected API request in $GH_FIXTURE fixture" >&2; exit 2 ;;
    esac
    ;;
  branch_ninth_promotion|branch_intermediate_rerun|branch_newer_during_fallback)
    promoted_id=207
    [[ "$GH_FIXTURE" != branch_ninth_promotion ]] || promoted_id=201
    branch_run() {
      local run_id="$1"
      printf '{"id":%s,"run_attempt":%s,"status":"%s","conclusion":%s,"event":"workflow_run","html_url":"https://example.test/runtime/%s","display_title":"Build Runtime Images trusted-branch branch-develop sha-%s","created_at":"2024-09-21T00:00:%02dZ","repository":{"full_name":"example/firemud"},"head_repository":{"full_name":"example/firemud"}}' \
        "$run_id" "$2" "$3" "$4" "$run_id" "$head_sha" "$((run_id - 200))"
    }
    case "$*" in
      *actions/workflows/runtime-images.yml/runs?*)
        newest=209
        if [[ "$GH_FIXTURE" == branch_newer_during_fallback && -e "$GH_FIXTURE_STATE.promotion-read" ]]; then
          newest=210
          touch "$GH_FIXTURE_STATE.newer-observed"
        fi
        printf '[{"total_count":%s,"workflow_runs":[' "$((newest - promoted_id + 1))"
        for ((id = promoted_id; id <= newest; id++)); do
          if (( id != promoted_id )); then printf ','; fi
          if (( id == 210 )); then branch_run "$id" 1 queued null
          else branch_run "$id" 1 completed '"success"'
          fi
        done
        printf ']}]'
        ;;
      *actions/runs/2[0-9][0-9]/attempts/1/jobs?per_page=100)
        endpoint="${*: -1}"
        id="${endpoint#*actions/runs/}"
        id="${id%%/*}"
        if (( id == promoted_id )); then
          touch "$GH_FIXTURE_STATE.promotion-read"
          conclusion=success
          steps='[{"name":"Promote smoke-tested service digests","status":"completed","conclusion":"success"}]'
        else
          conclusion=skipped
          steps=[]
        fi
        printf '{"total_count":1,"jobs":[{"run_id":%s,"run_attempt":1,"name":"Promote Smoke-Tested Runtime Images","status":"completed","conclusion":"%s","steps":%s}]}' "$id" "$conclusion" "$steps"
        ;;
      *actions/runs/2[0-9][0-9])
        id="${*: -1}"
        id="${id##*/}"
        printf '%s\n' "$id" >>"$GH_FIXTURE_STATE"
        if [[ "$GH_FIXTURE" == branch_intermediate_rerun && "$id" == 208 && -e "$GH_FIXTURE_STATE.promotion-read" ]]; then
          touch "$GH_FIXTURE_STATE.rerun-observed"
          branch_run "$id" 2 in_progress null
        elif [[ "$GH_FIXTURE" == branch_newer_during_fallback && "$id" == 210 ]]; then
          branch_run "$id" 1 queued null
        else
          branch_run "$id" 1 completed '"success"'
        fi
        ;;
      *)
        echo "Unexpected branch coverage API request in $GH_FIXTURE fixture" >&2
        exit 2
        ;;
    esac
    ;;
  branch_newer_noop|branch_older_jobs_transient|branch_newer_failed|branch_newer_ambiguous|branch_older_mismatch|branch_older_unproved)
    source="$(printf '{"id":103,"run_attempt":2,"status":"completed","conclusion":"success","event":"workflow_run","html_url":"https://example.test/runtime/103","display_title":"Build Runtime Images trusted-branch branch-develop sha-%s","created_at":"2024-09-21T00:02:00Z","repository":{"full_name":"example/firemud"},"head_repository":{"full_name":"example/firemud"}}' "$head_sha")"
    if [[ "$GH_FIXTURE" == branch_newer_failed ]]; then
      source="$(jq -c '.conclusion="failure"' <<<"$source")"
    fi
    older_sha="$head_sha"
    [[ "$GH_FIXTURE" != branch_older_mismatch ]] || older_sha="$base_sha"
    older="$(printf '{"id":102,"run_attempt":1,"status":"completed","conclusion":"success","event":"workflow_run","html_url":"https://example.test/runtime/102","display_title":"Build Runtime Images trusted-branch branch-develop sha-%s","created_at":"2024-09-21T00:01:00Z","repository":{"full_name":"example/firemud"},"head_repository":{"full_name":"example/firemud"}}' "$older_sha")"
    case "$*" in
      *actions/runs/103)
        printf '%s' "$source"
        ;;
      *actions/runs/102)
        printf '%s' "$older"
        ;;
      *actions/runs/103/attempts/2/jobs?per_page=100)
        case "$GH_FIXTURE" in
          branch_newer_failed)
            printf '%s' '{"total_count":1,"jobs":[{"run_id":103,"run_attempt":2,"name":"Promote Smoke-Tested Runtime Images","status":"completed","conclusion":"failure","steps":[]}]}'
            ;;
          branch_newer_ambiguous)
            # An absent promotion job is not affirmative skipped-work proof.
            printf '%s' '{"total_count":0,"jobs":[]}'
            ;;
          branch_older_jobs_transient)
            printf '%s' '{"total_count":1,"jobs":[{"run_id":103,"run_attempt":2,"name":"Promote Smoke-Tested Runtime Images","status":"completed","conclusion":"skipped","steps":[{"name":"Promote smoke-tested service digests","status":"completed","conclusion":"skipped"}]}]}'
            ;;
          *)
            printf '%s' '{"total_count":1,"jobs":[{"run_id":103,"run_attempt":2,"name":"Promote Smoke-Tested Runtime Images","status":"completed","conclusion":"skipped","steps":[]}]}'
            ;;
        esac
        ;;
      *actions/runs/102/attempts/1/jobs?per_page=100)
        if [[ "$GH_FIXTURE" == branch_older_jobs_transient && ! -e "$GH_FIXTURE_STATE" ]]; then
          touch "$GH_FIXTURE_STATE"
          exit 1
        fi
        conclusion=success
        [[ "$GH_FIXTURE" != branch_older_unproved ]] || conclusion=failure
        printf '{"total_count":1,"jobs":[{"run_id":102,"run_attempt":1,"name":"Promote Smoke-Tested Runtime Images","status":"completed","conclusion":"success","steps":[{"name":"Promote smoke-tested service digests","status":"completed","conclusion":"%s"}]}]}' "$conclusion"
        ;;
      *actions/workflows/runtime-images.yml/runs?*)
        printf '[{"total_count":2,"workflow_runs":[%s,%s]}]' "$source" "$older"
        ;;
      *)
        echo "Unexpected branch fallback API request in $GH_FIXTURE fixture" >&2
        exit 2
        ;;
    esac
    ;;
  success_runs|wrong_runs|publisher_steps_absent|publisher_duplicate_steps|typed_publisher_success|typed_publisher_step_absent|publisher_failed_with_active_alternate|source_failure_with_alternate_rerun*|source_inventory_*|source_alternate_inventory_*|publisher_inventory_*|publisher_callback_*|publisher_pr_merge_head|publisher_replacement_handoff*|publisher_*rerun_at_acceptance|publisher_stale_receipt*|publisher_exact_retry|publisher_expired_producer|publisher_missing_producer|publisher_explicit_*|publisher_native_before_other|publisher_bound_*|publisher_failure_same_tuple)
    source_title="Build Runtime Images secure-pr-artifact pr-7 base-${base_sha} head-${head_sha} merge-${merge_sha} mode-required"
    source_event=pull_request
    publisher_merge="$merge_sha"
    if [[ "$GH_FIXTURE" == wrong_runs ]]; then
      publisher_merge=dddddddddddddddddddddddddddddddddddddddd
    fi
    publisher_title="Publish PR Runtime Images Build Runtime Images secure-pr-artifact pr-7 base-${base_sha} head-${head_sha} merge-${publisher_merge} mode-required"
    if [[ "$GH_FIXTURE" == typed_publisher_* ]]; then
      source_event=repository_dispatch
      publisher_title+=" source-run-101"
    fi
    if [[ "$GH_FIXTURE" == publisher_explicit_typed ]]; then
      source_event=repository_dispatch
    fi
    source_attempt=1 publisher_id=102 recorded_attempt=1
    [[ "$GH_FIXTURE" != publisher_stale_receipt* ]] || source_attempt=2
    if [[ "$GH_FIXTURE" == publisher_exact_retry ]]; then
      source_attempt=2 publisher_id=103 recorded_attempt=2
    fi
    if [[ "$GH_FIXTURE" == publisher_bound_* ]]; then
      source_attempt=2 recorded_attempt=2
      if [[ "$GH_FIXTURE" == *typed* ]]; then
        source_event=repository_dispatch
      fi
    fi
    receipt_zip() {
      python3 - "${1:-$publisher_id}" "${3:-$recorded_attempt}" "${2:-101}" <<'PY_RECEIPT'
import json
import os
import sys
import zipfile
with zipfile.ZipFile(sys.stdout.buffer, "w") as archive:
    archive.writestr(zipfile.ZipInfo("exact-pr-runtime-publication.json"), json.dumps({
        "schema": 1, "repository": "example/firemud", "prNumber": 7,
        "baseSha": os.environ["base_sha"], "headSha": os.environ["head_sha"],
        "mergeSha": os.environ["merge_sha"], "imageTag": "pr-merge-" + os.environ["merge_sha"],
        "producerWorkflowId": 50, "producerRunId": int(sys.argv[3]), "producerAttempt": int(sys.argv[2]),
        "producerArtifactId": 300 + int(sys.argv[2]), "producerArtifactDigest": "sha256:" + "8"*64,
        "publisherWorkflowRef": "example/firemud/.github/workflows/publish-pr-runtime-images.yml@refs/heads/" + (
            "feature/runtime" if os.environ["GH_FIXTURE"] == "publisher_callback_bad_receipt" else "develop"
        ),
        "publisherRunId": int(sys.argv[1]), "publisherAttempt": 2,
        "publishJob": "Publish Fixed PR Merge Image Tags", "publishStep": "Publish fixed PR image tags",
    }))
PY_RECEIPT
    }
    source_api_sha="$head_sha" source_api_branch=feature/runtime
    [[ "$GH_FIXTURE" != publisher_pr_merge_head ]] || source_api_sha="$merge_sha"
    [[ "$source_event" != repository_dispatch ]] || source_api_branch=develop
    source="$(printf '{"id":101,"run_attempt":%s,"workflow_id":50,"path":".github/workflows/runtime-images.yml","status":"completed","conclusion":"success","event":"%s","head_sha":"%s","head_branch":"%s","html_url":"https://example.test/runtime/101","display_title":"%s","created_at":"2024-09-21T00:00:00Z","repository":{"full_name":"example/firemud"},"head_repository":{"full_name":"example/firemud"}}' "$source_attempt" "$source_event" "$source_api_sha" "$source_api_branch" "$source_title")"
    if [[ "$GH_FIXTURE" == source_alternate_inventory_* ]]; then
      source="$(jq -c '.conclusion="failure" | .created_at="2024-09-21T00:20:00Z"' <<<"$source")"
    fi
    publisher="$(printf '{"id":%s,"run_attempt":2,"status":"completed","conclusion":"success","event":"workflow_run","display_title":"%s","created_at":"2024-09-21T00:01:00Z","path":".github/workflows/publish-pr-runtime-images.yml","head_branch":"develop","repository":{"full_name":"example/firemud"},"head_repository":{"full_name":"example/firemud"}}' "$publisher_id" "$publisher_title")"
    if [[ "$GH_FIXTURE" == publisher_explicit_* ]]; then
      publisher="$(jq -c '.event="repository_dispatch" | .display_title="Publish PR Runtime Images source-run-101"' <<<"$publisher")"
    fi
    if [[ "$GH_FIXTURE" == publisher_bound_* ]]; then
      if [[ "$GH_FIXTURE" == publisher_bound_historic_* ]]; then
        historical_publisher="$(jq -c '.id=105' <<<"$publisher")"
        if [[ "$GH_FIXTURE" == publisher_bound_historic_failure ]]; then recorded_attempt=1; fi
      fi
      case "$GH_FIXTURE" in
        publisher_bound_explicit_*) publisher="$(jq -c '.event="repository_dispatch" | .display_title="Publish PR Runtime Images"' <<<"$publisher")" ;;
      esac
      title_run=101 title_attempt="$source_attempt"
      [[ "$GH_FIXTURE" != *wrong_attempt ]] || title_attempt=1
      [[ "$GH_FIXTURE" != *wrong_run ]] || title_run=105
      publisher="$(jq -c --arg run "$title_run" --arg attempt "$title_attempt" '
        .display_title += (" source-run-" + $run + " attempt-" + $attempt)
      ' <<<"$publisher")"
      [[ "$GH_FIXTURE" != *failure && "$GH_FIXTURE" != *_late_failed && "$GH_FIXTURE" != publisher_bound_historic_* &&
        "$GH_FIXTURE" != publisher_bound_producer_after_publishers_rerun ]] || publisher="$(jq -c '.conclusion="failure"' <<<"$publisher")"
    fi
    if [[ "$GH_FIXTURE" == publisher_failure_same_tuple ]]; then
      older_peer="$(jq -c '.id=105' <<<"$source")"
      source="$(jq -c '.created_at="2024-09-21T00:01:00Z"' <<<"$source")"
      unbound_failed_publisher="$(jq -c '.id=106 | .conclusion="failure" | .created_at="2024-09-21T00:02:00Z"' <<<"$publisher")"
      publisher="$(jq -c '.display_title += " source-run-101 attempt-1" | .created_at="2024-09-21T00:03:00Z"' <<<"$publisher")"
    fi
    if [[ "$GH_FIXTURE" == source_alternate_inventory_* ]]; then
      last_alternate=109
      [[ "$GH_FIXTURE" != source_alternate_inventory_ninth ]] || last_alternate=110
      alternate_publisher="$(jq -c '.id=120 | .created_at="2024-09-21T00:21:00Z"
        | .display_title += " source-run-110 attempt-1"' <<<"$publisher")"
      alternate_inventory="$(jq -cn --argjson source "$source" --argjson last "$last_alternate" '
        [$source, (range(102; $last + 1) as $id |
          $source | .id=$id | .conclusion="success"
          | .created_at=("2024-09-21T00:" + (121 - $id | tostring) + ":00Z")
          | .html_url=("https://example.test/runtime/" + ($id | tostring)))]')"
      case "$*" in
        *actions/workflows/runtime-images.yml/runs?*)
          jq -c '[{total_count:length,workflow_runs:.}]' <<<"$alternate_inventory"
          exit
          ;;
        *actions/runs/10[2-9]|*actions/runs/110)
          endpoint="${!#}"
          jq -ce --argjson id "${endpoint##*/}" 'first(.[] | select(.id == $id))' <<<"$alternate_inventory"
          exit
          ;;
        *actions/runs/10[2-9]/artifacts?*|*actions/runs/110/artifacts?*)
          printf '%s' '{"total_count":0,"artifacts":[]}'
          exit
          ;;
        *actions/runs/120)
          printf '%s' "$alternate_publisher"
          exit
          ;;
        *actions/runs/120/attempts/2/jobs?per_page=100)
          printf '%s' '{"total_count":1,"jobs":[{"run_id":120,"run_attempt":2,"name":"Publish Fixed PR Merge Image Tags","status":"completed","conclusion":"success","steps":[{"name":"Publish fixed PR image tags","status":"completed","conclusion":"success"}]}]}'
          exit
          ;;
        *actions/runs/120/artifacts?*)
          receipt_sha="$(receipt_zip 120 110 | sha256sum | cut -d' ' -f1)"
          jq -cn --arg dig "sha256:$receipt_sha" \
            '{total_count:1,artifacts:[{name:"pr-runtime-publication-120-attempt-2",id:497,expired:false,workflow_run:{id:120},digest:$dig}]}'
          exit
          ;;
        *actions/artifacts/497/zip)
          receipt_zip 120 110
          exit
          ;;
        *actions/workflows/publish-pr-runtime-images.yml/runs?*event=workflow_run*)
          if [[ "$GH_FIXTURE" == source_alternate_inventory_ninth && "$*" == *created=2024-09-21T00:11:00Z* ]]; then
            jq -c '[{total_count:1,workflow_runs:[.]}]' <<<"$alternate_publisher"
          elif [[ "$*" =~ created=2024-09-21T00:([0-9]{2}):00Z ]]; then
            candidate_id=$((121 - 10#${BASH_REMATCH[1]}))
            jq -c --arg id "$candidate_id" '
              .display_title |= sub("source-run-110"; "source-run-" + $id) |
              [{total_count:1,workflow_runs:[. | .conclusion="failure"]}]
            ' <<<"$alternate_publisher"
          else
            exit 2
          fi
          exit
          ;;
      esac
    fi
    case "$GH_FIXTURE" in
      publisher_callback_source_branch|publisher_callback_bad_receipt)
        publisher="$(jq -c '.head_branch="feature/runtime"' <<<"$publisher")"
        ;;
      publisher_callback_other_branch)
        publisher="$(jq -c '.head_branch="feature/unrelated"' <<<"$publisher")"
        ;;
    esac
    if [[ "$GH_FIXTURE" == publisher_failed_with_active_alternate || "$GH_FIXTURE" == publisher_replacement_handoff* ]]; then
      publisher="$(jq -c '.conclusion="failure"' <<<"$publisher")"
    fi
    if [[ "$GH_FIXTURE" == publisher_replacement_handoff* ]]; then
      reads=0
      [[ ! -e "$GH_FIXTURE_STATE" ]] || read -r reads <"$GH_FIXTURE_STATE"
      alt_source="$(jq -c '.id=103 | .event="repository_dispatch" | .head_branch="develop" | .created_at="2024-09-21T00:02:00Z"' <<<"$source")"
      alt_publisher="$(jq -c '.id=104 | .display_title += " source-run-103" |
        .created_at="2024-09-21T00:03:00Z" | .conclusion="success"' <<<"$publisher")"
      if (( reads <= 3 )); then
        alt_publisher="$(jq -c '.status="queued" | .conclusion=null' <<<"$alt_publisher")"
      fi
      if [[ "$GH_FIXTURE" == publisher_replacement_handoff_budget* ]]; then
        source="$(jq -c '.created_at="2024-09-21T00:01:00Z"' <<<"$source")"
        alt_source="$(jq -c '.created_at="2024-09-21T00:00:00Z"' <<<"$alt_source")"
        alt_publisher="$(jq -c '.status="completed" | .conclusion="success"' <<<"$alt_publisher")"
        publisher="$(jq -c '.conclusion="success"' <<<"$publisher")"
      elif [[ "$GH_FIXTURE" == publisher_replacement_handoff_cached_stall ]]; then
        source="$(jq -c '.created_at="2024-09-21T00:01:00Z"' <<<"$source")"
        cached_source="$(jq -c '.id=107 | .created_at="2024-09-21T00:00:00Z"' <<<"$alt_source")"
        alt_publisher="$(jq -c '.status="completed" | .conclusion="success"' <<<"$alt_publisher")"
      elif [[ "$GH_FIXTURE" == publisher_replacement_handoff_slow_proof || "$GH_FIXTURE" == publisher_replacement_handoff_terminal_* ]]; then
        alt_publisher="$(jq -c '.status="completed" | .conclusion="success" | .display_title += " attempt-1"' <<<"$alt_publisher")"
        if [[ "$GH_FIXTURE" == publisher_replacement_handoff_terminal_producer_rerun ]]; then
          alt_publisher="$(jq -c '.conclusion="failure"' <<<"$alt_publisher")"
        elif [[ "$GH_FIXTURE" == publisher_replacement_handoff_terminal_rerun ]]; then
          if (( reads <= 1 )); then
            alt_publisher="$(jq -c '.conclusion="failure"' <<<"$alt_publisher")"
          else
            alt_publisher="$(jq -c '.run_attempt += 1 | .status="queued" | .conclusion=null' <<<"$alt_publisher")"
          fi
        fi
      elif [[ "$GH_FIXTURE" == publisher_replacement_handoff_final_publisher ]]; then
        publisher="$(jq -c '.display_title += " source-run-101 attempt-1"' <<<"$publisher")"
        alt_publisher="$(jq -c '.status="completed" | .conclusion="success" | .display_title += " attempt-1"' <<<"$alt_publisher")"
        failed_alternate="$(jq -c '.id=106 | .conclusion="failure"' <<<"$alt_publisher")"
      fi
      if [[ "$GH_FIXTURE" == publisher_replacement_handoff_workflow_forbidden || "$GH_FIXTURE" == publisher_replacement_handoff_repo_malformed ]]; then
        publisher="$(jq -c '.display_title += " source-run-101 attempt-1"' <<<"$publisher")"
      fi
    fi
    case "$*" in
      "api repos/example/firemud")
        if [[ "$GH_FIXTURE" == publisher_replacement_handoff_repo_transient && "$reads" == 2 ]]; then
          echo 'gh: HTTP 503 Service Unavailable' >&2
          exit 1
        fi
        if [[ "$GH_FIXTURE" == publisher_replacement_handoff_repo_malformed ]]; then
          printf '%s' '{"full_name":"example/firemud","default_branch":7}'
          exit
        fi
        printf '%s' '{"full_name":"example/firemud","default_branch":"develop"}'
        ;;
      *actions/workflows/runtime-images.yml)
        if [[ "$GH_FIXTURE" == publisher_replacement_handoff_workflow_transient && "$reads" == 2 ]]; then
          echo 'gh: HTTP 503 Service Unavailable' >&2
          exit 1
        fi
        if [[ "$GH_FIXTURE" == publisher_replacement_handoff_workflow_forbidden ]]; then
          echo 'gh: HTTP 403 Resource not accessible by integration' >&2
          exit 1
        fi
        printf '%s' '{"id":50,"name":"Build Runtime Images","path":".github/workflows/runtime-images.yml"}'
        ;;
      *actions/runs/101/artifacts?*)
        if [[ "$GH_FIXTURE" == publisher_missing_producer || "$GH_FIXTURE" == publisher_stale_receipt_missing_producer ]]; then
          printf '%s' '{"total_count":0,"artifacts":[]}'
          exit
        fi
        expired=false
        [[ "$GH_FIXTURE" != publisher_expired_producer ]] || expired=true
        jq -cn --arg name "pr-runtime-images-pr-merge-${merge_sha}-attempt-${source_attempt}" \
          --argjson attempt "$source_attempt" --argjson expired "$expired" \
          '{total_count:1,artifacts:[{name:$name,id:(300+$attempt),expired:$expired,workflow_run:{id:101},digest:("sha256:"+("8"*64))}]}'
        ;;
      *actions/runs/105/artifacts?*)
        if [[ "$GH_FIXTURE" == publisher_bound_historic_* ]]; then
          receipt_sha="$(receipt_zip 105 | sha256sum | cut -d' ' -f1)"
          jq -cn --arg dig "sha256:$receipt_sha" \
            '{total_count:1,artifacts:[{name:"pr-runtime-publication-105-attempt-2",id:495,expired:false,workflow_run:{id:105},digest:$dig}]}'
          exit
        fi
        printf '%s' '{"total_count":0,"artifacts":[]}'
        ;;
      *actions/runs/105/attempts/2/jobs?per_page=100)
        if [[ "$GH_FIXTURE" == publisher_bound_historic_jobs_pending ]]; then
          printf '%s' '{"total_count":0,"jobs":[]}'
          exit
        fi
        printf '%s' '{"total_count":1,"jobs":[{"run_id":105,"run_attempt":2,"name":"Publish Fixed PR Merge Image Tags","status":"completed","conclusion":"success","steps":[{"name":"Publish fixed PR image tags","status":"completed","conclusion":"success"}]}]}'
        ;;
      *actions/artifacts/495/zip)
        if [[ "$GH_FIXTURE" == publisher_bound_historic_transient && ! -e "$GH_FIXTURE_STATE.download" ]]; then
          : >"$GH_FIXTURE_STATE.download"
          echo 'gh: HTTP 503 Service Unavailable' >&2
          exit 1
        fi
        receipt_zip 105
        ;;
      *actions/runs/105)
        if [[ "$GH_FIXTURE" == publisher_bound_historic_* ]]; then
          printf '%s' "$historical_publisher"
          exit
        fi
        printf '%s' "$older_peer"
        ;;
      *actions/runs/103/artifacts?*)
        if [[ "$GH_FIXTURE" != publisher_replacement_handoff* ]]; then
          receipt_sha="$(receipt_zip | sha256sum | cut -d' ' -f1)"
          jq -cn --arg name "pr-runtime-publication-${publisher_id}-attempt-2" --arg dig "sha256:$receipt_sha" \
            --argjson run "$publisher_id" '{total_count:1,artifacts:[{name:$name,id:499,expired:false,workflow_run:{id:$run},digest:$dig}]}'
          exit
        fi
        if [[ "$GH_FIXTURE" == publisher_replacement_handoff_artifact_transient && "$reads" == 2 ]]; then
          exit 1
        fi
        if [[ "$GH_FIXTURE" == publisher_replacement_handoff_artifact_incomplete && "$reads" == 2 ]]; then
          printf '%s' '{"total_count":1,"artifacts":[]}'
          exit
        fi
        jq -cn --arg name "pr-runtime-images-pr-merge-${merge_sha}-attempt-1" \
          '{total_count:1,artifacts:[{name:$name,id:301,expired:false,workflow_run:{id:103},digest:("sha256:"+("8"*64))}]}'
        ;;
      *actions/runs/104/artifacts?*)
        receipt_sha="$(receipt_zip 104 103 | sha256sum | cut -d' ' -f1)"
        jq -cn --arg dig "sha256:$receipt_sha" \
          '{total_count:1,artifacts:[{name:"pr-runtime-publication-104-attempt-2",id:498,expired:false,workflow_run:{id:104},digest:$dig}]}'
        ;;
      *actions/artifacts/498/zip)
        receipt_zip 104 103
        ;;
      *actions/runs/103)
        if [[ "$GH_FIXTURE" == publisher_replacement_handoff_transient && "$reads" == 2 ]]; then
          exit 1
        fi
        if [[ "$GH_FIXTURE" == publisher_replacement_handoff* ]]; then
          printf '%s' "$alt_source"
        else
          printf '%s' "$publisher"
        fi
        ;;
      *actions/runs/104)
        printf '%s' "$alt_publisher"
        ;;
      *actions/runs/104/attempts/2/jobs?per_page=100)
        if [[ "$GH_FIXTURE" == publisher_replacement_handoff_terminal_skip ]]; then
          printf '%s' '{"total_count":1,"jobs":[{"run_id":104,"run_attempt":2,"name":"Publish Fixed PR Merge Image Tags","status":"completed","conclusion":"skipped","steps":[]}]}'
          exit
        fi
        printf '%s' '{"total_count":1,"jobs":[{"run_id":104,"run_attempt":2,"name":"Publish Fixed PR Merge Image Tags","status":"completed","conclusion":"success","steps":[{"name":"Publish fixed PR image tags","status":"completed","conclusion":"success"}]}]}'
        ;;
      *actions/runs/102|*actions/runs/102/attempts/2/jobs?per_page=100|*actions/runs/102/artifacts?*|*actions/artifacts/496/zip)
        if [[ "$GH_FIXTURE" == publisher_exact_retry ]]; then
          case "$*" in
            *actions/runs/102/attempts/2/jobs?per_page=100)
              printf '%s' '{"total_count":1,"jobs":[{"run_id":102,"run_attempt":2,"name":"Publish Fixed PR Merge Image Tags","status":"completed","conclusion":"success","steps":[{"name":"Publish fixed PR image tags","status":"completed","conclusion":"success"}]}]}'
              ;;
            *actions/runs/102/artifacts?*)
              receipt_sha="$(receipt_zip 102 101 1 | sha256sum | cut -d' ' -f1)"
              jq -cn --arg dig "sha256:$receipt_sha" \
                '{total_count:1,artifacts:[{name:"pr-runtime-publication-102-attempt-2",id:496,expired:false,workflow_run:{id:102},digest:$dig}]}'
              ;;
            *actions/artifacts/496/zip)
              : >"$GH_FIXTURE_STATE.old-receipt"
              receipt_zip 102 101 1
              ;;
            *) jq -c '.id=102' <<<"$publisher" ;;
          esac
          exit
        fi
        ;;&
      *actions/runs/"$publisher_id"/artifacts?*)
        receipt_sha="$(receipt_zip | sha256sum | cut -d' ' -f1)"
        jq -cn --arg name "pr-runtime-publication-${publisher_id}-attempt-2" --arg dig "sha256:$receipt_sha" \
          --argjson run "$publisher_id" '{total_count:1,artifacts:[{name:$name,id:499,expired:false,workflow_run:{id:$run},digest:$dig}]}'
        ;;
      *actions/artifacts/499/zip)
        receipt_zip
        ;;
      *actions/runs/101)
        if [[ "$GH_FIXTURE" == publisher_bound_producer_after_publishers_rerun && -e "$GH_FIXTURE_STATE.after-publishers" ]]; then
          : >"$GH_FIXTURE_STATE.rerun-observed"
          jq -c '.run_attempt += 1 | .status="in_progress" | .conclusion=null' <<<"$source"
        elif [[ "$GH_FIXTURE" == source_failure_with_alternate_rerun* ]]; then
          : >"$GH_FIXTURE_STATE.detail"
          if [[ "$GH_FIXTURE" == source_failure_with_alternate_rerun_post_check ]]; then
            jq -c '.run_attempt=2 | .conclusion="failure"' <<<"$source"
          else
            jq -c '.run_attempt=2 | .status="in_progress" | .conclusion=null' <<<"$source"
          fi
        elif [[ "$GH_FIXTURE" == publisher_producer_rerun_at_acceptance && -e "$GH_FIXTURE_STATE" ]]; then
          printf '%s\n' 'mock observed producer attempt 2' >&2
          jq -c '.run_attempt=2 | .status="in_progress" | .conclusion=null' <<<"$source"
        else
          if [[ "$GH_FIXTURE" == publisher_publisher_rerun_at_acceptance && -e "$GH_FIXTURE_STATE.publisher-confirmed" ]]; then
            : >"$GH_FIXTURE_STATE"
          fi
          printf '%s' "$source"
        fi
        ;;
      *actions/runs/"$publisher_id")
        if [[ "$GH_FIXTURE" == publisher_publisher_rerun_at_acceptance ]]; then
          if [[ -e "$GH_FIXTURE_STATE" ]]; then
            printf '%s\n' 'mock observed publisher attempt 3' >&2
            jq -c '.run_attempt=3 | .status="in_progress" | .conclusion=null' <<<"$publisher"
            exit
          fi
          : >"$GH_FIXTURE_STATE.publisher-confirmed"
        elif [[ "$GH_FIXTURE" == publisher_producer_rerun_at_acceptance ]]; then
          if [[ -e "$GH_FIXTURE_STATE.publisher-read" ]]; then
            touch "$GH_FIXTURE_STATE"
          fi
          touch "$GH_FIXTURE_STATE.publisher-read"
        fi
        printf '%s' "$publisher"
        ;;
      *actions/runs/"$publisher_id"/attempts/2/jobs?per_page=100)
        if [[ "$GH_FIXTURE" == publisher_bound_skip* ]]; then
          count=1
          [[ "$GH_FIXTURE" != publisher_bound_skip_incomplete ]] || count=2
          printf '{"total_count":%s,"jobs":[{"run_id":102,"run_attempt":2,"name":"Publish Fixed PR Merge Image Tags","status":"completed","conclusion":"skipped","steps":[]}]}' "$count"
          exit
        fi
        publication_step='{"name":"Publish fixed PR image tags","status":"completed","conclusion":"success"}'
        unrelated_step='{"name":"Load fixed-tag images","status":"completed","conclusion":"success"}'
        case "$GH_FIXTURE" in
          publisher_steps_absent)
            steps=null
            ;;
          typed_publisher_step_absent)
            steps="[$unrelated_step]"
            ;;
          publisher_duplicate_steps)
            steps="[$publication_step,$publication_step]"
            ;;
          *)
            steps="[$publication_step]"
            ;;
        esac
        jq -cn --argjson run "$publisher_id" --argjson steps "$steps" '
          {run_id:$run,run_attempt:2,name:"Publish Fixed PR Merge Image Tags",status:"completed",conclusion:"success"}
          + (if $steps == null then {} else {steps:$steps} end)
          | {total_count:1,jobs:[.]}
        '
        ;;
      *actions/workflows/publish-pr-runtime-images.yml/runs?*event=workflow_run*)
        if [[ "$GH_FIXTURE" == publisher_bound_historic_late && ! -e "$GH_FIXTURE_STATE.initial" ]]; then
          : >"$GH_FIXTURE_STATE.initial"
          printf '[{"total_count":1,"workflow_runs":[%s]}]' "$publisher"
        elif [[ "$GH_FIXTURE" == publisher_bound_historic_* ]]; then
          printf '[{"total_count":2,"workflow_runs":[%s,%s]}]' "$historical_publisher" "$publisher"
        elif [[ "$GH_FIXTURE" == publisher_bound_native_failure_late_* || "$GH_FIXTURE" == publisher_bound_late_source_* ||
             "$GH_FIXTURE" == publisher_bound_producer_after_publishers_* ]]; then
          if [[ -e "$GH_FIXTURE_STATE.initial" ]]; then
            : >"$GH_FIXTURE_STATE.refresh"
          else
            : >"$GH_FIXTURE_STATE.initial"
          fi
          if [[ "$GH_FIXTURE" == *_missing ]]; then
            printf '%s' '[{"total_count":0,"workflow_runs":[]}]'
          else
            printf '[{"total_count":1,"workflow_runs":[%s]}]' "$publisher"
          fi
        elif [[ "$GH_FIXTURE" == publisher_inventory_decimal_count ]]; then
          printf '[{"total_count":1.0,"workflow_runs":[%s]}]' "$publisher"
        elif [[ "$GH_FIXTURE" == publisher_inventory_decimal_id ]]; then
          printf '[{"total_count":1,"workflow_runs":[%s]}]' "${publisher/\"id\":102,/\"id\":102.0,}"
        elif [[ "$GH_FIXTURE" == publisher_inventory_* ]]; then
          jq -cn --argjson publisher "$publisher" --arg fixture "$GH_FIXTURE" '
            def other($id): $publisher | .id=$id | .display_title="Unrelated publication";
            def page($total; $runs): {total_count:$total,workflow_runs:$runs};
            if $fixture == "publisher_inventory_at_limit" then
              [range(0; 10) as $n | page(1000; [range(200 + $n*100; 300 + $n*100) | other(.)])]
            elif $fixture == "publisher_inventory_over_limit" then
              [range(0; 10) as $n | page(1001; [range(200 + $n*100; 300 + $n*100) | other(.)])]
              + [page(1001; [$publisher])]
            elif $fixture == "publisher_inventory_page_two" then
              [page(101; [range(200; 300) | other(.)]),page(101; [$publisher])]
            elif $fixture == "publisher_inventory_bad_time" then
              [page(1; [$publisher | .created_at="2024-09-31T00:00:00Z"])]
            elif $fixture == "publisher_inventory_before_window" then
              [page(1; [$publisher | .created_at="2024-09-20T23:59:59Z"])]
            elif $fixture == "publisher_inventory_wrong_event" then
              [page(1; [$publisher | .event="repository_dispatch"])]
            else
              [page(101; [$publisher, (range(200; 299) | other(.))])]
              + (if $fixture == "publisher_inventory_truncated" then [page(101; [])] else [] end)
            end'
        elif [[ "$GH_FIXTURE" == publisher_explicit_stalled ]]; then
          exec /bin/sleep 60
        elif [[ "$GH_FIXTURE" == publisher_explicit_* || "$GH_FIXTURE" == publisher_bound_explicit_* ]]; then
          printf '%s' '[{"total_count":0,"workflow_runs":[]}]'
        elif [[ "$GH_FIXTURE" == publisher_failure_same_tuple &&
          ( ! -e "$GH_FIXTURE_STATE" || "$*" == *created=2024-09-21T00:00:00Z* ) ]]; then
          touch "$GH_FIXTURE_STATE"
          printf '[{"total_count":1,"workflow_runs":[%s]}]' "$unbound_failed_publisher"
        elif [[ "$GH_FIXTURE" == publisher_exact_retry ]]; then
          if [[ -e "$GH_FIXTURE_STATE.old-receipt" ]]; then
            jq -c '[{total_count:2,workflow_runs:[., (. | .id=102)]}]' <<<"$publisher"
          else
            jq -c '[{total_count:1,workflow_runs:[. | .id=102]}]' <<<"$publisher"
          fi
        elif [[ "$GH_FIXTURE" == publisher_replacement_handoff_budget* && "$*" == *created=2024-09-21T00:00:00Z* ]]; then
          printf '[{"total_count":2,"workflow_runs":[%s,%s]}]' "$publisher" "$alt_publisher"
        elif [[ "$GH_FIXTURE" == publisher_replacement_handoff_final_publisher ]]; then
          if [[ "$*" == *created=2024-09-21T00:02:00Z* ]]; then
            printf '[{"total_count":1,"workflow_runs":[%s]}]' "$failed_alternate"
          elif [[ -e "$GH_FIXTURE_STATE.initial-publishers" ]]; then
            printf '[{"total_count":3,"workflow_runs":[%s,%s,%s]}]' "$publisher" "$failed_alternate" "$alt_publisher"
          else
            : >"$GH_FIXTURE_STATE.initial-publishers"
            printf '[{"total_count":2,"workflow_runs":[%s,%s]}]' "$publisher" "$failed_alternate"
          fi
        elif [[ "$GH_FIXTURE" == publisher_replacement_handoff* && "$*" == *created=2024-09-21T00:02:00Z* ]]; then
          if [[ "$GH_FIXTURE" == publisher_replacement_handoff_terminal_rerun && "$reads" -ge 2 ]]; then
            : >"$GH_FIXTURE_STATE.alternate-rerun-observed"
          fi
          if [[ "$GH_FIXTURE" == publisher_replacement_handoff_terminal_producer_rerun && "$reads" -ge 2 ]]; then
            : >"$GH_FIXTURE_STATE.producer-rerun"
          fi
          printf '[{"total_count":1,"workflow_runs":[%s]}]' "$alt_publisher"
        elif [[ "$GH_FIXTURE" == publisher_replacement_handoff_missing_direct ]]; then
          printf '%s' '[{"total_count":0,"workflow_runs":[]}]'
        else
          printf '[{"total_count":1,"workflow_runs":[%s]}]' "$publisher"
        fi
        ;;
      *actions/workflows/publish-pr-runtime-images.yml/runs?*event=repository_dispatch*)
        if [[ "$GH_FIXTURE" == publisher_bound_historic_slow || "$GH_FIXTURE" == publisher_replacement_handoff_slow_proof ]]; then
          : >"$GH_FIXTURE_STATE.other-discovered"
        fi
        if [[ ( "$GH_FIXTURE" == publisher_bound_producer_after_publishers_* ||
                 "$GH_FIXTURE" == publisher_bound_late_source_* ) && -e "$GH_FIXTURE_STATE.refresh" ]]; then
          : >"$GH_FIXTURE_STATE.after-publishers"
        fi
        if [[ "$GH_FIXTURE" == publisher_bound_native_failure_late_* && -e "$GH_FIXTURE_STATE.final-source" ]]; then
          jq -c '[{total_count:1,workflow_runs:[. | .id=104 | .event="repository_dispatch"
            | .status="queued" | .conclusion=null | .display_title="Publish PR Runtime Images source-run-101 attempt-2"]}]' <<<"$publisher"
        elif [[ "$GH_FIXTURE" == publisher_explicit_* || "$GH_FIXTURE" == publisher_bound_explicit_* ]]; then
          printf '[{"total_count":1,"workflow_runs":[%s]}]' "$publisher"
        else
          if [[ "$GH_FIXTURE" == publisher_native_before_other ]]; then
            touch "$GH_FIXTURE_STATE"
            exec /bin/sleep 60
          fi
          printf '%s' '[{"total_count":0,"workflow_runs":[]}]'
        fi
        ;;
      *actions/workflows/runtime-images.yml/runs?*)
        if [[ "$GH_FIXTURE" == publisher_bound_native_failure_late_* ]]; then
          reads=0
          [[ ! -e "$GH_FIXTURE_STATE.producers" ]] || read -r reads <"$GH_FIXTURE_STATE.producers"
          printf '%s\n' "$((reads + 1))" >"$GH_FIXTURE_STATE.producers"
          if (( reads >= 2 )); then : >"$GH_FIXTURE_STATE.final-source"; fi
        fi
        if [[ ( "$GH_FIXTURE" == publisher_bound_late_source_* && -e "$GH_FIXTURE_STATE.after-publishers" ) ||
              ( "$GH_FIXTURE" == publisher_bound_producer_after_publishers_missing && -e "$GH_FIXTURE_STATE.after-publishers" ) ]]; then
          alternate="$(jq -c '.id=103 | .status="in_progress" | .conclusion=null | .created_at="2024-09-21T00:02:00Z"' <<<"$source")"
          printf '[{"total_count":2,"workflow_runs":[%s,%s]}]' "$source" "$alternate"
        elif [[ "$GH_FIXTURE" == publisher_failure_same_tuple ]]; then
          printf '[{"total_count":2,"workflow_runs":[%s,%s]}]' "$source" "$older_peer"
        elif [[ "$GH_FIXTURE" == source_inventory_* ]]; then
          failed_source="$(jq -c '.conclusion="failure"' <<<"$source")"
          if [[ ! -e "$GH_FIXTURE_STATE" ]]; then
            touch "$GH_FIXTURE_STATE"
            printf '[{"total_count":1,"workflow_runs":[%s]}]' "$failed_source"
            exit
          fi
          jq -cn --argjson failed "$failed_source" --arg fixture "$GH_FIXTURE" '
            [$failed, (range(200; 299) | {id:.})] as $first |
            [{total_count:101,workflow_runs:$first},
             (if $fixture == "source_inventory_missing_row" then {total_count:101,workflow_runs:[]}
              elif $fixture == "source_inventory_changing_totals" then {total_count:100,workflow_runs:[{id:299}]}
              elif $fixture == "source_inventory_duplicate" then {total_count:101,workflow_runs:[{id:298}]}
              elif $fixture == "source_inventory_active_replacement"
                   then {total_count:101,workflow_runs:[$failed | .id=299 | .status="in_progress" | .conclusion=null | .created_at="2024-09-21T00:01:00Z"]}
              else {total_count:101,workflow_runs:[{id:299}]} end)]'
        elif [[ "$GH_FIXTURE" == source_failure_with_alternate_rerun* ]]; then
          failed_source="$(jq -c '.id=105 | .created_at="2024-09-21T00:03:00Z" | .conclusion="failure"' <<<"$source")"
          if [[ "$GH_FIXTURE" != source_failure_with_alternate_rerun && ! -e "$GH_FIXTURE_STATE" ]]; then
            : >"$GH_FIXTURE_STATE"
            printf '[{"total_count":1,"workflow_runs":[%s]}]' "$failed_source"
            exit
          fi
          if [[ -e "$GH_FIXTURE_STATE.detail" ]]; then
            if [[ "$GH_FIXTURE" == source_failure_with_alternate_rerun_post_check ]]; then
              replacement="$(jq -c '.id=103 | .status="in_progress" | .conclusion=null | .created_at="2024-09-21T00:02:00Z"' <<<"$source")"
              source="$(jq -c '.run_attempt=2 | .conclusion="failure"' <<<"$source")"
              printf '[{"total_count":3,"workflow_runs":[%s,%s,%s]}]' "$failed_source" "$source" "$replacement"
              exit
            fi
            source="$(jq -c '.run_attempt=2 | .status="in_progress" | .conclusion=null' <<<"$source")"
          fi
          printf '[{"total_count":2,"workflow_runs":[%s,%s]}]' "$failed_source" "$source"
        elif [[ "$GH_FIXTURE" == publisher_replacement_handoff* ]]; then
          printf '%s\n' "$((reads + 1))" >"$GH_FIXTURE_STATE"
          if [[ "$GH_FIXTURE" == publisher_replacement_handoff_inventory_transient && "$reads" == 1 ]]; then
            echo 'gh: HTTP 503 Service Unavailable' >&2
            exit 1
          fi
          if [[ "$GH_FIXTURE" == publisher_replacement_handoff_budget* ]]; then
            if [[ "$GH_FIXTURE" == *_discovered && ! -e "$GH_FIXTURE_STATE.direct-bounded" ]]; then
              printf '[{"total_count":1,"workflow_runs":[%s]}]' "$source"
            else
              printf '[{"total_count":2,"workflow_runs":[%s,%s]}]' "$source" "$alt_source"
            fi
          elif [[ "$GH_FIXTURE" == publisher_replacement_handoff_cached_stall ]]; then
            if [[ -e "$GH_FIXTURE_STATE.cached-bounded" ]]; then
              printf '[{"total_count":3,"workflow_runs":[%s,%s,%s]}]' "$source" "$cached_source" "$alt_source"
            else
              printf '[{"total_count":2,"workflow_runs":[%s,%s]}]' "$source" "$cached_source"
            fi
          elif [[ "$GH_FIXTURE" == publisher_replacement_handoff_newest_failed ||
                   "$GH_FIXTURE" == publisher_replacement_handoff_slow_proof ||
                   "$GH_FIXTURE" == publisher_replacement_handoff_terminal_* ]]; then
            failed_source="$(jq -c '.id=105 | .created_at="2024-09-21T00:04:00Z" | .conclusion="failure"' <<<"$source")"
            if [[ "$GH_FIXTURE" == publisher_replacement_handoff_terminal_producer_rerun && -e "$GH_FIXTURE_STATE.producer-rerun" ]]; then
              failed_source="$(jq -c '.run_attempt += 1 | .status="in_progress" | .conclusion=null' <<<"$failed_source")"
            fi
            printf '[{"total_count":2,"workflow_runs":[%s,%s]}]' "$failed_source" "$alt_source"
          elif (( reads == 0 )); then
            printf '[{"total_count":1,"workflow_runs":[%s]}]' "$source"
          else
            if [[ "$GH_FIXTURE" == publisher_replacement_handoff_selected_failed* ]]; then
              source="$(jq -c '.run_attempt=2 | .conclusion="failure"' <<<"$source")"
              if [[ "$GH_FIXTURE" == publisher_replacement_handoff_selected_failed_only ]]; then
                printf '[{"total_count":1,"workflow_runs":[%s]}]' "$source"
                exit
              fi
            fi
            if { [[ "$GH_FIXTURE" == publisher_replacement_handoff ||
                    "$GH_FIXTURE" == publisher_replacement_handoff_missing_direct ]] && (( reads == 1 )); } ||
               { [[ "$GH_FIXTURE" == publisher_replacement_handoff_selected_failed ]] && (( reads <= 2 )); } ||
               [[ "$GH_FIXTURE" == publisher_replacement_handoff_inventory_transient && "$reads" == 2 ]]; then
              alt_source="$(jq -c '.status="in_progress" | .conclusion=null' <<<"$alt_source")"
            fi
            printf '[{"total_count":2,"workflow_runs":[%s,%s]}]' "$source" "$alt_source"
          fi
        elif [[ "$GH_FIXTURE" == publisher_failed_with_active_alternate && -e "$GH_FIXTURE_STATE" ]]; then
          alternate="$(jq -c '.id=103 | .status="in_progress" | .conclusion=null | .created_at="2024-09-21T00:02:00Z"' <<<"$source")"
          printf '[{"total_count":2,"workflow_runs":[%s,%s]}]' "$source" "$alternate"
        else
          if [[ "$GH_FIXTURE" == publisher_failed_with_active_alternate ]]; then
            : >"$GH_FIXTURE_STATE"
          fi
          printf '[{"total_count":1,"workflow_runs":[%s]}]' "$source"
        fi
        ;;
      *)
        echo "Unexpected runtime-image API request in $GH_FIXTURE fixture" >&2
        exit 2
        ;;
    esac
    ;;
  *)
    echo "unknown GH_FIXTURE=${GH_FIXTURE:-}" >&2
    exit 2
    ;;
esac
EOF
chmod +x "$TEMP_DIR/gh"
export PATH="$TEMP_DIR:$PATH"
export GH_TOKEN=test-token GITHUB_REPOSITORY=example/firemud

[[ "$(bash "$RESOLVER" "$merge_sha")" == "pr-merge-${merge_sha}" ]]
[[ "$(GH_FIXTURE=runtime bash "$RESOLVER" "$merge_sha" 7 "$base_sha")" == "pr-merge-${merge_sha}" ]]
[[ "$(GH_FIXTURE=rename bash "$RESOLVER" "$merge_sha" 7 "$base_sha")" == "pr-merge-${merge_sha}" ]]
[[ "$(GH_FIXTURE=non_runtime bash "$RESOLVER" "$merge_sha" 7 "$base_sha")" == "$base_sha" ]]
[[ "$(GH_FIXTURE=non_runtime GH_BASE_REF=feature/stack bash "$RESOLVER" "$merge_sha" 7 "$base_sha")" == "pr-merge-${merge_sha}" ]]

if GH_FIXTURE=malformed bash "$RESOLVER" "$merge_sha" 7 "$base_sha" >/dev/null 2>&1; then
  echo "resolver accepted malformed changed-file metadata" >&2
  exit 1
fi
if GH_FIXTURE=empty bash "$RESOLVER" "$merge_sha" 7 "$base_sha" >/dev/null 2>&1; then
  echo "resolver accepted an empty changed-file response" >&2
  exit 1
fi
if GH_FIXTURE=empty_path bash "$RESOLVER" "$merge_sha" 7 "$base_sha" >/dev/null 2>&1; then
  echo "resolver accepted an empty changed-file path" >&2
  exit 1
fi
if GH_FIXTURE=incomplete bash "$RESOLVER" "$merge_sha" 7 "$base_sha" >/dev/null 2>&1; then
  echo "resolver accepted an incomplete changed-file list" >&2
  exit 1
fi
if GH_FIXTURE=runtime bash "$RESOLVER" "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb" 7 "$base_sha" >/dev/null 2>&1; then
  echo "resolver accepted a stale tested merge SHA" >&2
  exit 1
fi
if GH_FIXTURE=stale_parents bash "$RESOLVER" "$merge_sha" 7 "$base_sha" >/dev/null 2>&1; then
  echo "resolver accepted a merge commit with stale parents" >&2
  exit 1
fi
if GH_FIXTURE=stale_head bash "$RESOLVER" "$merge_sha" 7 "$base_sha" >/dev/null 2>&1; then
  echo "resolver accepted a merge commit for a stale PR head" >&2
  exit 1
fi

WAITER_SOURCE="$WAITER"
WAITER="$TEMP_DIR/wait-for-runtime-images.sh"
cat >"$WAITER" <<'EOF'
unset SECONDS
SECONDS=0
sleep() {
  if [[ "${GH_FIXTURE:-}" == branch_obsolete ]]; then
    echo "obsolete branch waiter must refuse before sleeping" >&2
    exit 99
  fi
  SECONDS=$((SECONDS + ${GH_FIXTURE_CLOCK_STEP:-1}))
}
EOF
printf 'source %q\n' "$WAITER_SOURCE" >>"$WAITER"

GH_FIXTURE=success_runs \
  HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=12 \
  HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
  HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
  timeout 15s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" >"$TEMP_DIR/publisher-success.out"
grep -Fq 'Trusted PR image publisher 102 succeeded' "$TEMP_DIR/publisher-success.out"
GH_FIXTURE=publisher_callback_source_branch HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=12 \
  HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
  timeout 15s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" >"$TEMP_DIR/publisher-source-branch.out"
grep -Fq 'Trusted PR image publisher 102 succeeded' "$TEMP_DIR/publisher-source-branch.out"

# Only complete native pagination may expose a qualifying publisher.
GH_FIXTURE=publisher_inventory_page_two HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=12 \
  HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
  timeout 15s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" >"$TEMP_DIR/publisher-page-two.out"
grep -Fq 'Trusted PR image publisher 102 succeeded' "$TEMP_DIR/publisher-page-two.out"
for publisher_fixture in publisher_inventory_missing_page publisher_inventory_truncated \
  publisher_inventory_over_limit publisher_inventory_at_limit publisher_inventory_bad_time publisher_inventory_before_window \
  publisher_inventory_wrong_event publisher_inventory_decimal_count publisher_inventory_decimal_id; do
  publisher_status=0
  publisher_output="$(
    GH_FIXTURE="$publisher_fixture" GH_FIXTURE_CLOCK_STEP=12 HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=24 \
      HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
      timeout 30s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" 2>&1
  )" || publisher_status=$?
  test "$publisher_status" = 1
  case "$publisher_fixture" in
    publisher_inventory_missing_page|publisher_inventory_truncated|publisher_inventory_over_limit|publisher_inventory_at_limit)
      grep -Fq 'GitHub runtime-image publisher inventory is incomplete or inconsistent' <<<"$publisher_output"
      ;;
    *)
      grep -Fq 'Publisher exact-window records are malformed or out of scope' <<<"$publisher_output"
      ;;
  esac
  grep -Fq 'Publisher coverage unavailable at the wait deadline' <<<"$publisher_output"
done

# A failed publisher is not terminal while a freshly observed exact source is
# still building. This fixture never completes that source; bounded failure is
# expected, but an immediate publisher failure is not.
alternate_status=0
alternate_output="$(
  GH_FIXTURE=publisher_failed_with_active_alternate GH_FIXTURE_STATE="$TEMP_DIR/active-alternate-state" GH_FIXTURE_CLOCK_STEP=12 \
    HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=24 HOSTED_IMAGE_PUBLISHER_WAIT_TIMEOUT_SECONDS=24 \
    HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
    timeout 30s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" 2>&1
)" || alternate_status=$?
if [[ "$alternate_status" != 1 ]] ||
  ! grep -Fq 'Another exact runtime-images producer is still active' <<<"$alternate_output" ||
  ! grep -Fq 'Timed out waiting for trusted PR image publisher' <<<"$alternate_output"; then
  printf 'Active alternate publisher wait exited %s:\n%s\n' "$alternate_status" "$alternate_output" >&2
  exit 1
fi

# Incomplete or changing multi-page producer observations must retry to the
# deadline. A complete two-page observation can report the exact failure only
# when it sees no active replacement.
for inventory_fixture in source_inventory_missing_row source_inventory_changing_totals source_inventory_duplicate \
  source_inventory_active_replacement source_inventory_complete; do
  inventory_status=0
  inventory_output="$(
    GH_FIXTURE="$inventory_fixture" GH_FIXTURE_STATE="$TEMP_DIR/$inventory_fixture-state" \
      HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=3 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
      timeout 15s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" 2>&1
  )" || inventory_status=$?
  test "$inventory_status" = 1
  case "$inventory_fixture" in
    source_inventory_complete)
      grep -Fq 'Matching runtime-images workflow 101 completed with failure' <<<"$inventory_output"
      ;;
    source_inventory_active_replacement)
      grep -Fq 'Timed out waiting for runtime-images workflow' <<<"$inventory_output"
      if ! grep -Fq 'replacement is active' <<<"$inventory_output"; then
        printf '%s\n' "$inventory_output" >&2
        exit 1
      fi
      ;;
    *)
      grep -Fq 'inventory is incomplete or inconsistent while confirming terminal runtime-image failure' <<<"$inventory_output"
      grep -Fq 'Timed out waiting for runtime-images workflow' <<<"$inventory_output"
      if grep -Fq 'Matching runtime-images workflow 101 completed with failure' <<<"$inventory_output"; then
        echo "incomplete inventory became a terminal failure in $inventory_fixture" >&2
        exit 1
      fi
      ;;
  esac
done

# Complete alternate coverage can prove terminal failure or qualify an older
# exact provider receipt after the newest eight alternatives fail.
alternate_status=0
alternate_output="$(
  GH_FIXTURE=source_alternate_inventory_complete \
    HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=30 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
    timeout 45s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" 2>&1
)" || alternate_status=$?
test "$alternate_status" = 1
grep -Fq 'Matching runtime-images workflow 101 completed with failure' <<<"$alternate_output"
GH_FIXTURE=source_alternate_inventory_ninth \
  HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=30 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
  timeout 45s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" >"$TEMP_DIR/ninth-publisher.out" 2>&1
grep -Fq 'Trusted PR image publisher 120 succeeded' "$TEMP_DIR/ninth-publisher.out"

# A stale success in the first list can turn into a rerun before its detail read.
# That replacement is still active even while the newer exact producer stays red.
for rerun_fixture in source_failure_with_alternate_rerun source_failure_with_alternate_rerun_terminal \
  source_failure_with_alternate_rerun_post_check; do
  alternate_rerun_status=0
  alternate_rerun_output="$(
    GH_FIXTURE="$rerun_fixture" GH_FIXTURE_STATE="$TEMP_DIR/$rerun_fixture" \
      HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=6 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
      timeout 20s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" 2>&1
  )" || alternate_rerun_status=$?
  test "$alternate_rerun_status" = 1
  test -e "$TEMP_DIR/$rerun_fixture.detail"
  grep -Fq 'replacement is active' <<<"$alternate_rerun_output"
  grep -Fq 'Timed out waiting for runtime-images workflow' <<<"$alternate_rerun_output"
  if [[ "$rerun_fixture" == source_failure_with_alternate_rerun_terminal ]]; then
    grep -Fq 'Waiting for publication of an exact replacement producer' <<<"$alternate_rerun_output"
  fi
done

# A failed selected-source rerun returns to producer selection. An active
# exact replacement can publish, while complete coverage can report a failure.
GH_FIXTURE=publisher_replacement_handoff_selected_failed GH_FIXTURE_STATE="$TEMP_DIR/selected-rerun" \
  HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=24 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
  timeout 30s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" >"$TEMP_DIR/selected-rerun.out" 2>&1
grep -Fq 'Waiting for runtime-images workflow 103' "$TEMP_DIR/selected-rerun.out"
grep -Fq 'Trusted PR image publisher 104 succeeded' "$TEMP_DIR/selected-rerun.out"
selected_rerun_status=0
selected_rerun_output="$(
  GH_FIXTURE=publisher_replacement_handoff_selected_failed_only GH_FIXTURE_STATE="$TEMP_DIR/selected-rerun-only" \
    HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=24 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
    timeout 30s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" 2>&1
)" || selected_rerun_status=$?
test "$selected_rerun_status" = 1
grep -Fq 'Matching runtime-images workflow 101 completed with failure' <<<"$selected_rerun_output"

for handoff_fixture in publisher_replacement_handoff publisher_replacement_handoff_unobserved \
  publisher_replacement_handoff_transient publisher_replacement_handoff_artifact_transient publisher_replacement_handoff_artifact_incomplete \
  publisher_replacement_handoff_missing_direct publisher_replacement_handoff_newest_failed \
  publisher_replacement_handoff_workflow_transient publisher_replacement_handoff_repo_transient \
  publisher_replacement_handoff_inventory_transient; do
  GH_FIXTURE="$handoff_fixture" GH_FIXTURE_STATE="$TEMP_DIR/$handoff_fixture-state" \
    HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=20 HOSTED_IMAGE_PUBLISHER_WAIT_TIMEOUT_SECONDS=20 \
    HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
    timeout 45s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" >"$TEMP_DIR/$handoff_fixture.out" 2>&1 || {
      cat "$TEMP_DIR/$handoff_fixture.out" >&2
      exit 1
    }
  if [[ "$handoff_fixture" != publisher_replacement_handoff_inventory_transient ]]; then
    grep -Fq 'Waiting for publication of an exact replacement producer' "$TEMP_DIR/$handoff_fixture.out"
  fi
  grep -Fq 'Trusted PR image publisher 104 succeeded' "$TEMP_DIR/$handoff_fixture.out"
done
grep -Fq 'Another exact runtime-images producer is still active' "$TEMP_DIR/publisher_replacement_handoff_missing_direct.out"
grep -Fq 'Runtime-image producer coverage unavailable' "$TEMP_DIR/publisher_replacement_handoff_inventory_transient.out"
grep -Fq 'Another exact runtime-images producer is still active' "$TEMP_DIR/publisher_replacement_handoff_inventory_transient.out"

# Forbidden or malformed metadata cannot qualify a replacement handoff.
for handoff_fixture in publisher_replacement_handoff_workflow_forbidden publisher_replacement_handoff_repo_malformed; do
  handoff_status=0
  handoff_output="$(
    GH_FIXTURE="$handoff_fixture" GH_FIXTURE_STATE="$TEMP_DIR/$handoff_fixture-state" \
      HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=8 HOSTED_IMAGE_PUBLISHER_WAIT_TIMEOUT_SECONDS=8 \
      HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
      timeout 20s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" 2>&1
  )" || handoff_status=$?
  test "$handoff_status" = 1
  grep -Fq 'Trusted PR image publisher 102 completed with failure' <<<"$handoff_output"
  if grep -Eq 'Waiting for publication of an exact replacement producer|publisher 104 succeeded' <<<"$handoff_output"; then
    echo "replacement received eligibility from invalid metadata in $handoff_fixture" >&2
    exit 1
  fi
done

# A typed native callback binds the exact source run in its title, and both
# producer events still require one positive publication step for the attempt.
GH_FIXTURE=typed_publisher_success \
  HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=12 \
  HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
  HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
  timeout 15s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" >"$TEMP_DIR/typed-publisher-success.out"
grep -Fq 'Trusted PR image publisher 102 succeeded' "$TEMP_DIR/typed-publisher-success.out"

# Either publisher event can prove either producer type. A ready path gets to
# verify its receipt before a second inventory call can consume the deadline.
for publisher_fixture in publisher_explicit_pr publisher_explicit_typed publisher_native_before_other; do
  GH_FIXTURE="$publisher_fixture" GH_FIXTURE_STATE="$TEMP_DIR/$publisher_fixture.state" \
    HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=12 HOSTED_IMAGE_PUBLISHER_WAIT_TIMEOUT_SECONDS=12 \
    HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
    timeout 20s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" >"$TEMP_DIR/$publisher_fixture.out"
  grep -Fq 'Trusted PR image publisher 102 succeeded' "$TEMP_DIR/$publisher_fixture.out"
  test ! -e "$TEMP_DIR/$publisher_fixture.state"
done
BASH_ENV='' GH_FIXTURE=publisher_explicit_stalled \
  HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=12 HOSTED_IMAGE_PUBLISHER_WAIT_TIMEOUT_SECONDS=12 \
  HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
  timeout 15s bash "$WAITER_SOURCE" "$merge_sha" "$base_sha" "$head_sha" >"$TEMP_DIR/publisher-explicit-stalled.out" 2>&1
grep -Fq 'Trusted PR image publisher 102 succeeded' "$TEMP_DIR/publisher-explicit-stalled.out"

for publisher_fixture in publisher_bound_native_pr publisher_bound_native_typed \
  publisher_bound_explicit_pr publisher_bound_explicit_typed; do
  GH_FIXTURE="$publisher_fixture" HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=12 \
    HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
    timeout 25s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" >"$TEMP_DIR/$publisher_fixture.out"
  grep -Fq 'Trusted PR image publisher 102 succeeded' "$TEMP_DIR/$publisher_fixture.out"
done

# Both fixtures retain a positive attempt-2 receipt. Their displayed run or
# attempt does not bind to the selected producer, so it cannot supply proof.
for publisher_fixture in publisher_bound_native_wrong_attempt publisher_bound_explicit_wrong_attempt \
  publisher_bound_native_wrong_run publisher_bound_explicit_wrong_run; do
  publisher_status=0
  publisher_output="$(
    GH_FIXTURE="$publisher_fixture" HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=12 \
      HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
      timeout 25s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" 2>&1
  )" || publisher_status=$?
  test "$publisher_status" -eq 1
  grep -Fq 'No trusted PR image publisher appeared' <<<"$publisher_output"
done

# The older producer has the same tuple but its legacy failed callback cannot
# end the wait. The selected current attempt still publishes successfully.
GH_FIXTURE=publisher_failure_same_tuple GH_FIXTURE_STATE="$TEMP_DIR/publisher-failure-same-tuple.state" \
  HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=20 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
  HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
  timeout 40s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" >"$TEMP_DIR/publisher-failure-same-tuple.out" 2>&1
grep -Fq 'Trusted PR image publisher 102 succeeded' "$TEMP_DIR/publisher-failure-same-tuple.out"

for publisher_fixture in publisher_bound_native_failure publisher_bound_historic_failure; do
  publisher_status=0
  publisher_output="$(
    GH_FIXTURE="$publisher_fixture" HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=12 \
      HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
      timeout 25s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" 2>&1
  )" || publisher_status=$?
  test "$publisher_status" -eq 1
  grep -Fxq "Trusted PR image publisher 102 completed with failure for pr-merge-${merge_sha}." <<<"$publisher_output"
  if grep -Fq 'Timed out waiting' <<<"$publisher_output"; then exit 1; fi
done

# A successful historic publisher with empty jobs remains pending despite
# a failed attempt-bound publisher for the same producer.
publisher_status=0
publisher_output="$(
  GH_FIXTURE=publisher_bound_historic_jobs_pending \
    HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=8 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
    HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
    timeout 20s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" 2>&1
)" || publisher_status=$?
test "$publisher_status" -eq 1
grep -Fq 'Timed out waiting for trusted PR image publisher' <<<"$publisher_output"
if grep -Fq 'publisher 102 completed with failure' <<<"$publisher_output"; then exit 1; fi

# An independently verified historical-title receipt can still prove the current attempt.
for publisher_fixture in publisher_bound_historic_late publisher_bound_historic_transient; do
  GH_FIXTURE="$publisher_fixture" GH_FIXTURE_STATE="$TEMP_DIR/$publisher_fixture" \
    HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=15 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
    HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
    timeout 25s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" >"$TEMP_DIR/$publisher_fixture.out" 2>&1
  grep -Fq 'Trusted PR image publisher 105 succeeded' "$TEMP_DIR/$publisher_fixture.out"
done

# After observing both routes, a ready receipt can use more than 45 seconds.
real_timeout="$(command -v timeout)"
cat >"$TEMP_DIR/timeout" <<'EOF_TIMEOUT'
#!/usr/bin/env bash
set -euo pipefail
if [[ "${GH_FIXTURE:-}" == publisher_replacement_handoff_cached_stall && "$*" == *'/actions/runs/107' ]]; then
  if (( $2 > 30 )); then
    : >"$GH_FIXTURE_STATE.over-budget"
    echo 'cached proof consumed the fresh producer discovery budget' >&2
    exit 1
  fi
  : >"$GH_FIXTURE_STATE.cached-bounded"
  exit 124
fi
if [[ "${GH_FIXTURE:-}" == publisher_replacement_handoff_budget* && "$*" == *'/actions/runs/102' ]]; then
  cutoff=36
  [[ "$GH_FIXTURE" != *_discovered ]] || cutoff=53
  if (( $2 > cutoff )); then
    : >"$GH_FIXTURE_STATE.over-budget"
    echo 'direct proof consumed the replacement budget' >&2
    exit 1
  fi
  : >"$GH_FIXTURE_STATE.direct-bounded"
  exit 124
fi
if [[ ( "${GH_FIXTURE:-}" == publisher_bound_historic_slow && "$*" == *'/actions/artifacts/495/zip' ) ||
      ( "${GH_FIXTURE:-}" == publisher_replacement_handoff_slow_proof && "$*" == *'/actions/artifacts/498/zip' ) ]]; then
  test -f "$GH_FIXTURE_STATE.other-discovered"
  if (( $2 < 49 )); then
    echo 'mock receipt needs at least 49 seconds of proof budget' >&2
    exit 124
  fi
  : >"$GH_FIXTURE_STATE.slow-budget"
fi
exec "$REAL_TIMEOUT" "$@"
EOF_TIMEOUT
chmod +x "$TEMP_DIR/timeout"
GH_FIXTURE=publisher_bound_historic_slow GH_FIXTURE_STATE="$TEMP_DIR/slow-proof" REAL_TIMEOUT="$real_timeout" \
  HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=70 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
  HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
  "$real_timeout" 15s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" >"$TEMP_DIR/slow-proof.out" 2>&1
test -f "$TEMP_DIR/slow-proof.slow-budget"
grep -Fq 'Trusted PR image publisher 105 succeeded' "$TEMP_DIR/slow-proof.out"
# Keep delegating unrelated timeout invocations for the rest of the suite.
export REAL_TIMEOUT="$real_timeout"

# Alternate discovery leaves enough budget for the only identified receipt.
GH_FIXTURE=publisher_replacement_handoff_slow_proof GH_FIXTURE_STATE="$TEMP_DIR/slow-alternate" \
  HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=70 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
  HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
  timeout 15s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" >"$TEMP_DIR/slow-alternate.out" 2>&1
test -f "$TEMP_DIR/slow-alternate.slow-budget"
grep -Fq 'Trusted PR image publisher 104 succeeded' "$TEMP_DIR/slow-alternate.out"

# A stalled cached alternate cannot starve discovery of a different producer.
GH_FIXTURE=publisher_replacement_handoff_cached_stall GH_FIXTURE_STATE="$TEMP_DIR/cached-alternate" \
  HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=60 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
  HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
  timeout 15s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" >"$TEMP_DIR/cached-alternate.out" 2>&1
test -f "$TEMP_DIR/cached-alternate.cached-bounded"
test ! -e "$TEMP_DIR/cached-alternate.over-budget"
grep -Fq 'Trusted PR image publisher 104 succeeded' "$TEMP_DIR/cached-alternate.out"

# The alternate publisher reruns after the original failed handoff observation.
rerun_status=0
rerun_output="$(
  GH_FIXTURE=publisher_replacement_handoff_terminal_rerun GH_FIXTURE_STATE="$TEMP_DIR/terminal-alternate" \
    GH_FIXTURE_CLOCK_STEP=4 HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=12 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
    timeout 20s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" 2>&1
)" || rerun_status=$?
test "$rerun_status" = 1
test -e "$TEMP_DIR/terminal-alternate.alternate-rerun-observed"
grep -Fq 'Waiting for publication of an exact replacement producer' <<<"$rerun_output"
grep -Fq 'Timed out waiting for runtime-images workflow' <<<"$rerun_output"
if grep -Fq 'workflow 105 completed with failure' <<<"$rerun_output"; then exit 1; fi

# Direct proof leaves time both for known replacements and for fresh discovery.
for publisher_fixture in publisher_replacement_handoff_budget publisher_replacement_handoff_budget_discovered; do
  GH_FIXTURE="$publisher_fixture" GH_FIXTURE_STATE="$TEMP_DIR/$publisher_fixture" \
    HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=70 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
    HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
    timeout 15s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" >"$TEMP_DIR/$publisher_fixture.out" 2>&1
  test -f "$TEMP_DIR/$publisher_fixture.direct-bounded"
  test ! -e "$TEMP_DIR/$publisher_fixture.over-budget"
  grep -Fq 'Trusted PR image publisher 104 succeeded' "$TEMP_DIR/$publisher_fixture.out"
done

# A verified skipped publication job is a terminal no-op, while an incomplete
# job inventory cannot establish the same outcome.
for publisher_fixture in publisher_bound_skip publisher_bound_skip_incomplete publisher_replacement_handoff_terminal_skip publisher_replacement_handoff_terminal_producer_rerun; do
  publisher_status=0
  publisher_output="$(
    GH_FIXTURE="$publisher_fixture" GH_FIXTURE_STATE="$TEMP_DIR/$publisher_fixture" GH_FIXTURE_CLOCK_STEP=4 \
      HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=12 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
      HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
      timeout 20s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" 2>&1
  )" || publisher_status=$?
  test "$publisher_status" = 1
  case "$publisher_fixture" in
    publisher_bound_skip)
      grep -Fq 'skipped fixed-tag publication' <<<"$publisher_output"
      ;;
    publisher_bound_skip_incomplete)
      grep -Fq 'Timed out waiting for trusted PR image publisher' <<<"$publisher_output"
      if grep -Fq 'skipped fixed-tag publication' <<<"$publisher_output"; then exit 1; fi
      ;;
    publisher_replacement_handoff_terminal_skip)
      grep -Fq 'workflow 105 completed with failure' <<<"$publisher_output"
      ;;
    publisher_replacement_handoff_terminal_producer_rerun)
      test -e "$TEMP_DIR/$publisher_fixture.producer-rerun"
      grep -Fq 'Timed out waiting for runtime-images workflow' <<<"$publisher_output"
      if grep -Fq 'workflow 105 completed with failure' <<<"$publisher_output"; then exit 1; fi
      ;;
  esac
done

# Replacement producer rows can stay fixed while their publisher evidence changes.
GH_FIXTURE=publisher_replacement_handoff_final_publisher GH_FIXTURE_STATE="$TEMP_DIR/replacement-final-publisher" \
  HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=20 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
  HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
  timeout 25s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" >"$TEMP_DIR/replacement-final-publisher.out" 2>&1
grep -Fq 'Trusted PR image publisher 104 succeeded' "$TEMP_DIR/replacement-final-publisher.out"

# A producer queued during the last publisher inventory read keeps both failure
# and absence provisional, even with unchanged run detail for the original source.
for publisher_fixture in publisher_bound_late_source_failure publisher_bound_late_source_missing; do
  publisher_status=0
  publisher_output="$(
    GH_FIXTURE="$publisher_fixture" GH_FIXTURE_STATE="$TEMP_DIR/$publisher_fixture" GH_FIXTURE_CLOCK_STEP=4 \
      HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=12 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
      HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
      timeout 25s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" 2>&1
  )" || publisher_status=$?
  test "$publisher_status" -eq 1
  test -e "$TEMP_DIR/$publisher_fixture.after-publishers"
  grep -Fq 'Another exact runtime-images producer is still active' <<<"$publisher_output"
  grep -Fq 'Timed out waiting for trusted PR image publisher' <<<"$publisher_output"
  if grep -Eq '^Trusted PR image publisher 102 completed with failure|^No trusted PR image publisher appeared' <<<"$publisher_output"; then exit 1; fi
done

# Publisher inventory is observed before the final producer cutoff, so an
# attempt change or replacement during that inventory keeps the wait open.
for publisher_fixture in publisher_bound_producer_after_publishers_missing publisher_bound_producer_after_publishers_rerun; do
  publisher_status=0
  publisher_output="$(
    GH_FIXTURE="$publisher_fixture" GH_FIXTURE_STATE="$TEMP_DIR/$publisher_fixture" GH_FIXTURE_CLOCK_STEP=4 \
      HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=12 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
      HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
      timeout 25s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" 2>&1
  )" || publisher_status=$?
  test "$publisher_status" -eq 1
  if [[ "$publisher_fixture" == *_rerun ]]; then
    test -e "$TEMP_DIR/$publisher_fixture.rerun-observed"
  else
    grep -Fq 'Another exact runtime-images producer is still active' <<<"$publisher_output"
  fi
  grep -Fq 'Timed out waiting for trusted PR image publisher' <<<"$publisher_output"
  if grep -Eq '^Trusted PR image publisher 102 completed with failure for [^ ]+\.$|^No trusted PR image publisher appeared' <<<"$publisher_output"; then
    printf 'Unexpected terminal publisher result in %s:\n%s\n' "$publisher_fixture" "$publisher_output" >&2
    exit 1
  fi
done

# An exact publisher on the other route can queue before either early exit.
for publisher_fixture in publisher_bound_native_failure_late_failed publisher_bound_native_failure_late_missing; do
  publisher_status=0
  publisher_output="$(
    GH_FIXTURE="$publisher_fixture" GH_FIXTURE_STATE="$TEMP_DIR/$publisher_fixture" GH_FIXTURE_CLOCK_STEP=4 \
      HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=12 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
      HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
      timeout 25s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" 2>&1
  )" || publisher_status=$?
  test "$publisher_status" -eq 1
  grep -Fq 'Waiting for trusted PR image publisher 104' <<<"$publisher_output"
  grep -Fq 'Timed out waiting for trusted PR image publisher' <<<"$publisher_output"
done

# New producer attempt cannot borrow the old receipt; its own exact publisher can qualify.
GH_FIXTURE=publisher_exact_retry GH_FIXTURE_STATE="$TEMP_DIR/publisher-exact-retry.state" \
  HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=8 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
  HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
  timeout 20s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" >"$TEMP_DIR/publisher-exact-retry.out" 2>&1
test -e "$TEMP_DIR/publisher-exact-retry.state.old-receipt"
grep -Fq 'Trusted PR image publisher 103 succeeded' "$TEMP_DIR/publisher-exact-retry.out"
if grep -Fq 'Trusted PR image publisher 102 succeeded' "$TEMP_DIR/publisher-exact-retry.out"; then exit 1; fi

for publisher_fixture in publisher_expired_producer publisher_missing_producer; do
  GH_FIXTURE="$publisher_fixture" HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=12 \
    HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
    timeout 15s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" >"$TEMP_DIR/$publisher_fixture.out"
  grep -Fq 'Trusted PR image publisher 102 succeeded' "$TEMP_DIR/$publisher_fixture.out"
done

for publisher_fixture in publisher_steps_absent publisher_duplicate_steps typed_publisher_step_absent \
  publisher_stale_receipt publisher_stale_receipt_missing_producer publisher_producer_rerun_at_acceptance \
  publisher_publisher_rerun_at_acceptance \
  publisher_callback_bad_receipt publisher_callback_other_branch publisher_pr_merge_head; do
  publisher_status=0
  publisher_output="$(
    GH_FIXTURE="$publisher_fixture" GH_FIXTURE_STATE="$TEMP_DIR/$publisher_fixture-state" GH_FIXTURE_CLOCK_STEP=8 \
      HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=8 HOSTED_IMAGE_PUBLISHER_WAIT_TIMEOUT_SECONDS=8 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
      HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
      timeout 15s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" 2>&1
  )" || publisher_status=$?
  if [[ "$publisher_status" != 1 ]]; then
    printf 'publisher proof must refuse with status 1 for %s, got %s\n' "$publisher_fixture" "$publisher_status" >&2
    exit 1
  fi
  grep -Fq 'publisher 102 completed successfully, but its exact current-attempt fixed-tag publication proof is unavailable' <<<"$publisher_output"
  if [[ "$publisher_fixture" == publisher_producer_rerun_at_acceptance ]]; then
    grep -Fq 'mock observed producer attempt 2' <<<"$publisher_output"
  elif [[ "$publisher_fixture" == publisher_publisher_rerun_at_acceptance ]]; then
    grep -Fq 'mock observed publisher attempt 3' <<<"$publisher_output"
  fi
done

# A publisher with a mismatched merge token must not satisfy the PR wait.
wrong_merge_status=0
wrong_merge_output="$(
  GH_FIXTURE=wrong_runs \
    HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=2 \
    HOSTED_IMAGE_PUBLISHER_WAIT_TIMEOUT_SECONDS=8 \
    HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
    HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
    timeout 15s bash "$WAITER" "$merge_sha" "$base_sha" "$head_sha" 2>&1
)" || wrong_merge_status=$?
if [[ "$wrong_merge_status" != 1 ]]; then
  printf 'wrong-merge publisher must be refused with exit status 1, got %s\n' "$wrong_merge_status" >&2
  exit 1
fi
grep -Fq 'No trusted PR image publisher appeared' <<<"$wrong_merge_output"

GH_FIXTURE=branch_runs \
  HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=2 \
  HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
  HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
  timeout 15s bash "$WAITER" "$head_sha" >"$TEMP_DIR/branch-success.out"
grep -Fq "Matching runtime-images workflow 103 succeeded for ${head_sha} after" "$TEMP_DIR/branch-success.out"

GH_FIXTURE=branch_manual_success HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=2 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
  timeout 15s bash "$WAITER" "$head_sha" >"$TEMP_DIR/branch-manual-success.out"
grep -Fq "Matching runtime-images workflow 102 succeeded for ${head_sha} after" "$TEMP_DIR/branch-manual-success.out"
GH_FIXTURE=branch_manual_after_skip HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=2 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
  timeout 15s bash "$WAITER" "$head_sha" >"$TEMP_DIR/branch-manual-after-skip.out"
grep -Fq "Earlier trusted branch runtime-image run 102 has verified promotion for ${head_sha}" "$TEMP_DIR/branch-manual-after-skip.out"
for branch_fixture in branch_manual_wrong_branch branch_manual_wrong_ref branch_manual_wrong_sha branch_manual_unproved; do
  branch_manual_status=0
  branch_manual_output="$(
    GH_FIXTURE="$branch_fixture" HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=2 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
      timeout 15s bash "$WAITER" "$head_sha" 2>&1
  )" || branch_manual_status=$?
  test "$branch_manual_status" = 1
  grep -Fq "Timed out waiting for runtime-images workflow for ${head_sha}" <<<"$branch_manual_output"
done

# A later successful callback with a wholly skipped promotion cannot hide exact
# immutable-commit promotion proof from an earlier callback.
for branch_fixture in branch_newer_noop branch_older_jobs_transient; do
  GH_FIXTURE="$branch_fixture" GH_FIXTURE_STATE="$TEMP_DIR/$branch_fixture-state" \
    HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=8 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
    timeout 15s bash "$WAITER" "$head_sha" >"$TEMP_DIR/$branch_fixture.out"
  grep -Fq "Earlier trusted branch runtime-image run 102 has verified promotion for ${head_sha} after a newer skipped promotion." "$TEMP_DIR/$branch_fixture.out"
done

# A promotion beneath eight exact skips can still qualify after develop moves.
# The last native read must be for the selected successful attempt.
branch_state="$TEMP_DIR/branch-ninth-state"
GH_FIXTURE=branch_ninth_promotion GH_FIXTURE_STATE="$branch_state" \
  HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=8 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
  timeout 15s bash "$WAITER" "$head_sha" >"$TEMP_DIR/branch-ninth.out"
grep -Fq "Earlier trusted branch runtime-image run 201 has verified promotion for ${head_sha}" "$TEMP_DIR/branch-ninth.out"
test "$(tail -n 2 "$branch_state")" = $'202\n201'

# Exercise the same selector and scan with 101 skips and one older proof.
# Mock only native proof reads to keep the fixture independent of process speed.
python3 - "$WAITER_SOURCE" "$head_sha" <<'PY_BRANCH_PAGES'
import json
import subprocess
import sys
from datetime import datetime, timedelta, timezone
from pathlib import Path

waiter, head = sys.argv[1:]
script = Path(waiter).read_text()
def function(name, successor):
    return script[script.index(name + "() {"):script.index(successor + "() {")]

runs = [
    {"id": number, "status": "completed", "conclusion": "success", "event": "workflow_run",
     "display_title": f"Build Runtime Images trusted-branch branch-develop sha-{head}",
     "html_url": f"https://example.test/runs/{number}",
     "created_at": (datetime(2024, 7, 24, tzinfo=timezone.utc) + timedelta(seconds=number)).strftime("%Y-%m-%dT%H:%M:%SZ")}
    for number in range(102, 0, -1)
]
inventory = json.dumps([
    {"total_count": len(runs), "workflow_runs": runs[:100]},
    {"total_count": len(runs), "workflow_runs": runs[100:]},
])
mock_reads = """
fetch_runtime_producers() { printf '%s' "$inventory"; }
verify_branch_publication() {
  [[ "$3/$1" == success/1 || "$3/$1" == skipped/* && "$1" != 1 ]] || return 1
  printf '%s\n' 1
}
confirm_branch_publication_attempt() {
  [[ "$3" == 1 ]] || return 2
  printf 'confirm %s\n' "$1"
  [[ "$1" != "$stale_id" ]] || return 2
}
"""
harness = (
    'wait_mode=branch; head_sha="$1"; image_tag="$1"; base_sha=""; merge_sha=""; stale_id="$2"; GITHUB_REPOSITORY="example/firemud"; deadline=$((SECONDS + 10))\n'
    + function("read_run_state", "fetch_publisher_runs")
    + function("find_earlier_branch_publication", "verify_branch_candidate")
    + mock_reads
    + 'inventory="$(cat)"; selected="$(read_run_state <<<"$inventory")"; find_earlier_branch_publication 102 "$selected" "$inventory"\n'
)
run = subprocess.run(["bash", "-euo", "pipefail", "-c", harness, "branch-pages", head, "0"],
                     input=inventory, capture_output=True, text=True, check=True)
if run.stdout.splitlines()[:-1] != [f"confirm {number}" for number in range(102, 0, -1)]:
    raise SystemExit(f"unexpected branch confirmation order: {run.stdout}")
if "Earlier trusted branch runtime-image run 1 has verified promotion" not in run.stdout:
    raise SystemExit(f"missing verified branch promotion: {run.stdout}")
run = subprocess.run(["bash", "-euo", "pipefail", "-c", harness, "branch-pages", head, "2"],
                     input=inventory, capture_output=True, text=True)
if run.returncode != 2 or "confirm 2\n" not in run.stdout or "has verified promotion" in run.stdout:
    raise SystemExit(f"stale intermediate branch run was not withheld: {run.returncode} {run.stdout}")
PY_BRANCH_PAGES

# Exercise native pagination through the branch waiter's public entry point.
GH_FIXTURE=branch_paginated HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=8 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
  timeout 15s bash "$WAITER" "$head_sha" >"$TEMP_DIR/branch-paginated.out"
grep -Fq 'Matching runtime-images workflow 103 succeeded' "$TEMP_DIR/branch-paginated.out"

# New matching branch work can appear after reading the older promotion.
branch_state="$TEMP_DIR/branch-newer-during-fallback-state"
branch_newer_status=0
branch_newer_output="$(
  GH_FIXTURE=branch_newer_during_fallback GH_FIXTURE_STATE="$branch_state" GH_FIXTURE_CLOCK_STEP=4 \
    HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=12 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
    timeout 20s bash "$WAITER" "$head_sha" 2>&1
)" || branch_newer_status=$?
test "$branch_newer_status" = 1
test -e "$branch_state.newer-observed"
grep -Fq 'Waiting for runtime-images workflow 210' <<<"$branch_newer_output"
if grep -Fq 'has verified promotion' <<<"$branch_newer_output"; then exit 1; fi

# An intermediate skip can be bypassed only while its exact attempt remains
# current, including after the older candidate's successful jobs were read.
branch_state="$TEMP_DIR/branch-intermediate-rerun-state"
branch_rerun_status=0
branch_rerun_output="$(
  GH_FIXTURE=branch_intermediate_rerun GH_FIXTURE_STATE="$branch_state" \
    HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=3 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
    timeout 15s bash "$WAITER" "$head_sha" 2>&1
)" || branch_rerun_status=$?
test "$branch_rerun_status" = 1
test -e "$branch_state.rerun-observed"
grep -Fq "Timed out waiting for runtime-images workflow for ${head_sha}" <<<"$branch_rerun_output"
if grep -Eq 'has verified promotion|is obsolete:' <<<"$branch_rerun_output"; then
  echo "branch waiter settled while an intermediate promotion attempt had changed" >&2
  exit 1
fi

# No fallback for a failed/unknown newer promotion, a different immutable commit,
# or an older callback lacking the existing positive promotion-step evidence.
for branch_fixture in branch_newer_failed branch_newer_ambiguous branch_older_mismatch branch_older_unproved; do
  branch_fallback_status=0
  branch_fallback_output="$(
    GH_FIXTURE="$branch_fixture" HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=2 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
      timeout 15s bash "$WAITER" "$head_sha" 2>&1
  )" || branch_fallback_status=$?
  if [[ "$branch_fallback_status" != 1 ]]; then
    printf 'branch fallback must refuse with status 1 for %s, got %s\n' "$branch_fixture" "$branch_fallback_status" >&2
    exit 1
  fi
  if [[ "$branch_fixture" == branch_newer_failed ]]; then
    grep -Fq 'Matching runtime-images workflow 103 completed with failure' <<<"$branch_fallback_output"
    if grep -Eq 'Timed out waiting|102 has verified promotion' <<<"$branch_fallback_output"; then
      echo "branch waiter did not stop on the latest exact failed run" >&2
      exit 1
    fi
  else
    grep -Fq 'Trusted branch runtime-image run 103 has no verified promotion' <<<"$branch_fallback_output"
    grep -Fq "Timed out waiting for runtime-images workflow for ${head_sha} after" <<<"$branch_fallback_output"
  fi
done

branch_obsolete_status=0
branch_obsolete_output="$(
  GH_FIXTURE=branch_obsolete HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=8 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
    timeout 15s bash "$WAITER" "$head_sha" 2>&1
)" || branch_obsolete_status=$?
if [[ "$branch_obsolete_status" != 1 ]]; then
  printf 'obsolete branch waiter must exit with its own status 1, got %s\n' "$branch_obsolete_status" >&2
  exit 1
fi
grep -Fq 'Trusted branch runtime-image run 103 has no verified promotion' <<<"$branch_obsolete_output"
grep -Fq "Branch runtime-image target develop@${head_sha} is obsolete: current head is ${base_sha}; refusing deployment without verified promotion." <<<"$branch_obsolete_output"
if grep -Fq 'Timed out waiting' <<<"$branch_obsolete_output"; then
  echo "obsolete branch waiter exhausted its deadline instead of refusing immediately" >&2
  exit 1
fi

branch_ref_state="$TEMP_DIR/promotion-after-ref-read.state"
GH_FIXTURE=branch_promotion_after_ref_read GH_FIXTURE_STATE="$branch_ref_state" \
  HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=10 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
  timeout 20s bash "$WAITER" "$head_sha" >"$TEMP_DIR/promotion-after-ref-read.out" 2>&1
test -f "$branch_ref_state"
grep -Fq "Matching runtime-images workflow 104 succeeded for ${head_sha}" "$TEMP_DIR/promotion-after-ref-read.out"

branch_ref_state="$TEMP_DIR/inventory-unavailable-after-ref-read.state"
branch_ref_status=0
branch_ref_output="$(
  GH_FIXTURE=branch_inventory_unavailable_after_ref_read GH_FIXTURE_STATE="$branch_ref_state" \
    HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=12 GH_FIXTURE_CLOCK_STEP=12 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
    timeout 25s bash "$WAITER" "$head_sha" 2>&1
)" || branch_ref_status=$?
test "$branch_ref_status" = 1
test -f "$branch_ref_state"
grep -Fq 'rechecking branch promotion after its ref moved' <<<"$branch_ref_output"
grep -Fq "Timed out waiting for runtime-images workflow for ${head_sha}" <<<"$branch_ref_output"
if grep -Fq 'is obsolete:' <<<"$branch_ref_output"; then
  echo "branch waiter inferred obsolescence after the promotion inventory was unavailable" >&2
  exit 1
fi

# Current, unavailable, malformed, or wrong-ref metadata cannot replace promotion
# proof or positively establish that the requested develop target is obsolete.
for branch_fixture in branch_unpromoted_current branch_ref_unavailable branch_ref_malformed branch_ref_wrong_branch; do
  branch_ref_status=0
  branch_ref_output="$(
    GH_FIXTURE="$branch_fixture" HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=2 HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
      timeout 15s bash "$WAITER" "$head_sha" 2>&1
  )" || branch_ref_status=$?
  if [[ "$branch_ref_status" != 1 ]]; then
    printf 'unpromoted branch waiter must refuse with status 1 for %s, got %s\n' "$branch_fixture" "$branch_ref_status" >&2
    exit 1
  fi
  grep -Fq 'Trusted branch runtime-image run 103 has no verified promotion' <<<"$branch_ref_output"
  grep -Fq "Timed out waiting for runtime-images workflow for ${head_sha} after" <<<"$branch_ref_output"
  if grep -Fq 'is obsolete:' <<<"$branch_ref_output"; then
    printf 'branch waiter inferred obsolescence from %s without a verified different develop head\n' "$branch_fixture" >&2
    exit 1
  fi
done

branch_timeout_status=0
branch_timeout_output="$(
  GH_FIXTURE=branch_wrong \
    HOSTED_IMAGE_WAIT_TIMEOUT_SECONDS=2 \
    HOSTED_IMAGE_WAIT_SLEEP_SECONDS=0 \
    HOSTED_IMAGE_WAIT_MISSING_WORKFLOW_TIMEOUT_SECONDS=0 \
    timeout 15s bash "$WAITER" "$head_sha" 2>&1
)" || branch_timeout_status=$?
if [[ "$branch_timeout_status" != 1 ]]; then
  printf 'wrong-branch waiter must refuse with status 1, got %s\n' "$branch_timeout_status" >&2
  exit 1
fi
grep -Fq "No trusted branch runtime-image publication appeared for branch develop and exact head SHA ${head_sha} after" <<<"$branch_timeout_output"
if grep -Fq 'The PR image source or trusted current-base refresh did not appear for the exact merge SHA.' <<<"$branch_timeout_output"; then
  echo "branch waiter emitted pull-request timeout wording" >&2
  exit 1
fi

grep -Fq '"$MERGE_SHA" "$PR_NUMBER" "$BASE_SHA"' "$ROOT_DIR/.github/workflows/preview.yml"
grep -Fq 'pr-merge-${MERGE_SHA}' "$ROOT_DIR/.github/workflows/preview.yml"
grep -Fq '"$merge_sha" "$PR_NUMBER" "$base_sha"' "$ROOT_DIR/.github/workflows/hosted-identity-request.yml"
grep -Fq 'needs.validate-target.outputs.merge_sha' "$ROOT_DIR/.github/workflows/hosted-identity-request.yml"

bash "$ROOT_DIR/dev-tools/tests/preview-publication-expired-artifact-contract.sh" "$WAITER_SOURCE"

echo "preview merge image tag contract passed"
