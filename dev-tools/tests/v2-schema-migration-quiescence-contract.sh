#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
helper="$ROOT_DIR/dev-tools/deploy/quiesce-v2-schema-migrations.sh"
command -v jq >/dev/null 2>&1 || {
  echo "jq is required for the V2 schema quiescence contract." >&2
  exit 1
}
bash -n "$helper"

fixture_dir="$(mktemp -d)"
trap 'rm -rf "$fixture_dir"' EXIT
fake_bin="$fixture_dir/bin"
mkdir -p "$fake_bin"

cat >"$fake_bin/kubectl" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
printf '%s\n' "$*" >>"$QUIESCE_CALLS"
if [[ "${1:-}" == --request-timeout=10s && "${4:-}" == get ]]; then
  shift
elif [[ "${3:-}" == get ]]; then
  echo "kubectl read lacks the expected request timeout: $*" >&2
  exit 2
fi
pod_list_kind='List'
endpoint_slice_list_kind='List'
if [[ "${QUIESCE_MODE:-}" == typed-lists ]]; then
  pod_list_kind='PodList'
  endpoint_slice_list_kind='EndpointSliceList'
fi
case "$*" in
  "-n contract get service account-service --ignore-not-found -o json"|\
  "-n contract get service game-session-service --ignore-not-found -o json"|\
  "-n contract get service automation-scripting-service --ignore-not-found -o json")
    service="${5}"
    if [[ "${QUIESCE_MODE:-}" == bad-account-selector && "$service" == account-service ]] ||
      [[ "${QUIESCE_MODE:-}" == bad-selector && "$service" == game-session-service ]]; then
      printf '{"metadata":{"name":"%s"},"spec":{"selector":{"app":"other-service"}}}\n' "$service"
    else
      selector="$service"
      if [[ -f "$QUIESCE_STATE/$service" ]]; then
        selector="$(<"$QUIESCE_STATE/$service")"
      fi
      printf '{"metadata":{"name":"%s"},"spec":{"selector":{"app":"%s"}}}\n' "$service" "$selector"
    fi
    ;;
  "-n contract patch service account-service --type=merge --patch "*|\
  "-n contract patch service game-session-service --type=merge --patch "*|\
  "-n contract patch service automation-scripting-service --type=merge --patch "*)
    service="${5}"
    if [[ "${QUIESCE_MODE:-}" == restore-failure && "$service" == game-session-service && "$*" == *'"app":"game-session-service"'* ]]; then
      echo 'service patch denied' >&2
      exit 1
    fi
    if [[ "$*" == *'"app":"firemud-v2-migration-quiesced"'* ]]; then
      printf '%s\n' 'firemud-v2-migration-quiesced' >"$QUIESCE_STATE/$service"
    elif [[ "$*" == *"\"app\":\"$service\""* ]]; then
      printf '%s\n' "$service" >"$QUIESCE_STATE/$service"
    else
      echo "unexpected selector patch: $*" >&2
      exit 2
    fi
    ;;
  "-n contract get endpointslices.discovery.k8s.io --selector kubernetes.io/service-name=account-service -o json"|\
  "-n contract get endpointslices.discovery.k8s.io --selector kubernetes.io/service-name=game-session-service -o json"|\
  "-n contract get endpointslices.discovery.k8s.io --selector kubernetes.io/service-name=automation-scripting-service -o json")
    [[ "${QUIESCE_MODE:-}" != endpoint-denied ]] || {
      echo 'forbidden: endpointslices is forbidden' >&2
      exit 1
    }
    service="${6#*=}"
    case "${QUIESCE_MODE:-}" in
      malformed-endpoint-item) printf '%s\n' '{"kind":"List","items":[{}]}' ;;
      wrong-kind-endpoint-item) printf '{"kind":"List","items":[{"kind":"Pod","metadata":{"labels":{"kubernetes.io/service-name":"%s"}},"endpoints":[]}]}\n' "$service" ;;
      *) printf '{"kind":"%s","items":[{"kind":"EndpointSlice","metadata":{"labels":{"kubernetes.io/service-name":"%s"}},"endpoints":[]}]}\n' "$endpoint_slice_list_kind" "$service" ;;
    esac
    ;;
  "-n contract get hpa -o json")
    case "${QUIESCE_MODE:-}" in
      account-hpa) printf '%s\n' '{"items":[{"spec":{"scaleTargetRef":{"kind":"Deployment","name":"account-service"}}}]}' ;;
      hpa) printf '%s\n' '{"items":[{"spec":{"scaleTargetRef":{"kind":"Deployment","name":"game-session-service"}}}]}' ;;
      hpa-missing-items) printf '%s\n' '{"kind":"HorizontalPodAutoscalerList"}' ;;
      hpa-malformed-items) printf '%s\n' '{"items":{}}' ;;
      hpa-denied) echo 'forbidden: horizontalpodautoscalers is forbidden' >&2; exit 1 ;;
      *) printf '%s\n' '{"items":[]}' ;;
    esac
    ;;
  "-n contract get deployment account-service --ignore-not-found -o name")
    printf '%s\n' 'deployment/account-service'
    ;;
  "-n contract get deployment game-session-service --ignore-not-found -o name")
    printf '%s\n' 'deployment/game-session-service'
    ;;
  "-n contract get deployment automation-scripting-service --ignore-not-found -o name")
    printf '%s\n' 'deployment/automation-scripting-service'
    ;;
  "-n contract get deployment account-service --ignore-not-found -o json")
    observed=2 replicas=0
    if [[ "${QUIESCE_MODE:-}" == unobserved-deployment ]]; then
      observed=1
    fi
    if [[ "${QUIESCE_MODE:-}" == rescaled-account ]] &&
      grep -Fq 'get deployment game-session-service --ignore-not-found -o json' "$QUIESCE_CALLS"; then
      replicas=1
    fi
    printf '{"metadata":{"generation":2},"status":{"observedGeneration":%s},"spec":{"replicas":%s}}\n' "$observed" "$replicas"
    ;;
  "-n contract get deployment game-session-service --ignore-not-found -o json"|\
  "-n contract get deployment automation-scripting-service --ignore-not-found -o json")
    printf '%s\n' '{"metadata":{"generation":2},"status":{"observedGeneration":2},"spec":{"replicas":0}}'
    ;;
  "-n contract get replicasets -o json")
    replicas=0
    if [[ "${QUIESCE_MODE:-}" == active-replicaset ]]; then
      replicas=1
    fi
    observed=2
    if [[ "${QUIESCE_MODE:-}" == unobserved-replicaset ]]; then
      observed=1
    fi
    printf '{"kind":"ReplicaSetList","items":[{"kind":"ReplicaSet","metadata":{"name":"retained-writer","uid":"writer-rs-uid","generation":2,"ownerReferences":[{"kind":"Deployment","name":"account-service","controller":true}]},"status":{"observedGeneration":%s},"spec":{"replicas":%s}},{"kind":"ReplicaSet","metadata":{"name":"unrelated-worker","uid":"unrelated-rs-uid"},"spec":{"replicas":1}}]}\n' "$observed" "$replicas"
    ;;
  "-n contract scale deployment/account-service --replicas=0")
    [[ "${QUIESCE_MODE:-}" != account-scale-failure ]] || { echo 'scale denied' >&2; exit 1; }
    ;;
  "-n contract scale deployment/game-session-service --replicas=0")
    [[ "${QUIESCE_MODE:-}" != scale-failure ]] || { echo 'scale denied' >&2; exit 1; }
    ;;
  "-n contract scale deployment/automation-scripting-service --replicas=0")
    ;;
  "-n contract get pods -o json")
    if [[ "${QUIESCE_MODE:-}" == markerless-writer-pod || "${QUIESCE_MODE:-}" == unrelated-pod ]]; then
      owner_name=retained-writer
      owner_uid=writer-rs-uid
      if [[ "$QUIESCE_MODE" == unrelated-pod ]]; then
        owner_name=unrelated-worker
        owner_uid=unrelated-rs-uid
      fi
      printf '{"kind":"%s","items":[{"kind":"Pod","metadata":{"deletionTimestamp":"2026-01-01T00:00:00Z","ownerReferences":[{"apiVersion":"apps/v1","kind":"ReplicaSet","name":"%s","uid":"%s","controller":true}]},"spec":{"containers":[{"name":"worker","image":"registry.example/runtime-neutral:1"}]}}]}\n' "$pod_list_kind" "$owner_name" "$owner_uid"
    elif [[ "${QUIESCE_MODE:-}" == registry-port-writer-pod ]]; then
      marker="$QUIESCE_STATE/pod-list-call-count"
      count=0
      [[ ! -f "$marker" ]] || count="$(<"$marker")"
      count=$((count + 1))
      printf '%s\n' "$count" >"$marker"
      if (( count == 2 )); then
        printf '{"kind":"%s","items":[{"kind":"Pod","metadata":{"labels":{"app":"unexpected"}},"spec":{"containers":[{"name":"worker","image":"registry.example:5000/firemud/account-service:v1"}]}}]}\n' "$pod_list_kind"
      else
        printf '{"kind":"%s","items":[]}\n' "$pod_list_kind"
      fi
    else
      if [[ "${QUIESCE_MODE:-}" == pod-api-denied ]]; then
        echo 'forbidden: pods are forbidden' >&2
        exit 1
      fi
      if [[ "${QUIESCE_MODE:-}" == writer-pod-api-denied ]] &&
        grep -q 'firemud-v2-migration-quiesced' "$QUIESCE_CALLS"; then
        echo 'forbidden: pods are forbidden' >&2
        exit 1
      fi
      if [[ "${QUIESCE_MODE:-}" == preexisting-closed-pod ]] &&
        ! grep -q 'firemud-v2-migration-quiesced' "$QUIESCE_CALLS"; then
        printf '{"kind":"%s","items":[{"kind":"Pod","metadata":{"labels":{"app":"firemud-v2-migration-quiesced"}}}]}\n' "$pod_list_kind"
      elif [[ "${QUIESCE_MODE:-}" == malformed-pod-item || "${QUIESCE_MODE:-}" == wrong-kind-pod-item ]]; then
        if [[ "${QUIESCE_MODE:-}" == malformed-pod-item ]]; then
          printf '%s\n' '{"kind":"List","items":[{"metadata":{"labels":{"app":"account-service"}}}]}'
        else
          printf '%s\n' '{"kind":"List","items":[{"kind":"Deployment","metadata":{"labels":{"app":"account-service"}}}]}'
        fi
      elif [[ "${QUIESCE_MODE:-}" == mixed-pod-items ]]; then
        printf '%s\n' '{"kind":"List","items":[{"kind":"Pod","metadata":{"labels":{"app":"other-service"}}},{"kind":"Deployment","metadata":{"labels":{"app":"account-service"}}}]}'
      else
        printf '{"kind":"%s","items":[]}\n' "$pod_list_kind"
      fi
    fi
    ;;
  *)
    echo "unexpected kubectl call: $*" >&2
    exit 2
    ;;
esac
EOF
chmod +x "$fake_bin/kubectl"

run_quiesce() {
  mkdir -p "$fixture_dir/state-$1"
  QUIESCE_MODE="$1" QUIESCE_CALLS="$fixture_dir/calls-$1" QUIESCE_STATE="$fixture_dir/state-$1" \
    PATH="$fake_bin:$PATH" bash "$helper" contract
}

run_quiesce success >/dev/null
run_quiesce typed-lists >/dev/null
if run_quiesce rescaled-account >"$fixture_dir/rescaled-account.out" 2>&1; then
  echo "quiescence accepted an Account writer that restarted during the drain" >&2
  exit 1
fi
grep -Fq 'Deployment/account-service did not remain at zero replicas' "$fixture_dir/rescaled-account.out"
for service in account-service game-session-service automation-scripting-service; do
  [[ "$(<"$fixture_dir/state-rescaled-account/$service")" == firemud-v2-migration-quiesced ]]
done
for mode in success unrelated-pod unobserved-deployment unobserved-replicaset active-replicaset markerless-writer-pod; do
  calls="$fixture_dir/verify-calls-$mode"
  if QUIESCE_MODE="$mode" QUIESCE_CALLS="$calls" \
    QUIESCE_STATE="$fixture_dir/state-success" PATH="$fake_bin:$PATH" \
    bash "$helper" --verify-only contract >"$fixture_dir/verify-out" 2>&1; then
    [[ "$mode" == success || "$mode" == unrelated-pod ]] || {
      echo "verify-only accepted $mode" >&2
      exit 1
    }
  else
    if [[ "$mode" == success || "$mode" == unrelated-pod ]]; then
      cat "$fixture_dir/verify-out" >&2
      exit 1
    fi
    grep -Fq 'writer account-service is not quiescent' "$fixture_dir/verify-out"
    if [[ "$mode" == markerless-writer-pod ]]; then
      grep -Fq 'old writer pods: 1' "$fixture_dir/verify-out"
    fi
  fi
  if grep -Eq ' (scale|patch) ' "$calls"; then
    echo "verify-only attempted a writer or Service mutation" >&2
    exit 1
  elif [[ $? != 1 ]]; then
    echo "cannot inspect verify-only writer and Service calls" >&2
    exit 1
  fi
done
mkdir -p "$fixture_dir/state-registry-port-writer-pod"
QUIESCE_MODE=registry-port-writer-pod QUIESCE_CALLS="$fixture_dir/calls-registry-port-writer-pod" \
  QUIESCE_STATE="$fixture_dir/state-registry-port-writer-pod" PATH="$fake_bin:$PATH" \
  bash "$helper" contract >/dev/null
[[ "$(<"$fixture_dir/state-registry-port-writer-pod/pod-list-call-count")" == 8 ]] || {
  echo "registry-port writer Pod was not retained through the quiescence poll" >&2
  exit 1
}
calls="$fixture_dir/calls-success"
first_endpoint_line="$(grep -nF -- 'get endpointslices.discovery.k8s.io' "$calls" | head -n1 | cut -d: -f1)"
last_close_line="$(grep -nF -- 'firemud-v2-migration-quiesced' "$calls" | grep 'patch service' | tail -n1 | cut -d: -f1)"
last_endpoint_line="$(grep -nF -- 'get endpointslices.discovery.k8s.io' "$calls" | tail -n1 | cut -d: -f1)"
first_scale_line="$(grep -nF -- ' scale deployment/' "$calls" | head -n1 | cut -d: -f1)"
last_scale_line="$(grep -nF -- ' scale deployment/' "$calls" | tail -n1 | cut -d: -f1)"
initial_pod_check_line="$(grep -nFx -- '--request-timeout=10s -n contract get pods -o json' "$calls" | sed -n '1p' | cut -d: -f1)"
first_pod_check_line="$(grep -nFx -- '--request-timeout=10s -n contract get pods -o json' "$calls" | sed -n '2p' | cut -d: -f1)"
last_pod_check_line="$(grep -nFx -- '--request-timeout=10s -n contract get pods -o json' "$calls" | tail -n1 | cut -d: -f1)"
first_restore_line="$(grep -nF -- 'patch service account-service --type=merge --patch {"spec":{"selector":{"app":"account-service"}}}' "$calls" | head -n1 | cut -d: -f1)"
[[ "$initial_pod_check_line" -lt "$last_close_line" && "$last_close_line" -lt "$first_endpoint_line" && "$last_endpoint_line" -lt "$first_scale_line" && "$last_scale_line" -lt "$first_pod_check_line" && "$last_pod_check_line" -lt "$first_restore_line" ]] || {
  echo "Services must close before empty EndpointSlices are proved, all writers scale before pod checks, and selectors restore last" >&2
  exit 1
}
for service in account-service game-session-service automation-scripting-service; do
  close_line="$(grep -nF -- "patch service $service --type=merge --patch {\"spec\":{\"selector\":{\"app\":\"firemud-v2-migration-quiesced\"}}}" "$calls" | head -n1 | cut -d: -f1)"
  closed_readback_line="$(grep -nF -- "get service $service --ignore-not-found -o json" "$calls" | sed -n '2p' | cut -d: -f1)"
  [[ "$close_line" -lt "$closed_readback_line" && "$closed_readback_line" -lt "$first_endpoint_line" ]] || {
    echo "Service/$service must be verified closed before EndpointSlice checks" >&2
    exit 1
  }
  [[ "$(<"$fixture_dir/state-success/$service")" == "$service" ]] || {
    echo "Service/$service must be restored after successful quiescence" >&2
    exit 1
  }
done

for failure_mode in account-hpa bad-account-selector malformed-pod-item wrong-kind-pod-item mixed-pod-items pod-api-denied preexisting-closed-pod hpa hpa-denied hpa-missing-items hpa-malformed-items bad-selector endpoint-denied malformed-endpoint-item wrong-kind-endpoint-item account-scale-failure writer-pod-api-denied restore-failure scale-failure; do
  if run_quiesce "$failure_mode" >"$fixture_dir/${failure_mode}.out" 2>&1; then
    echo "quiesce helper unexpectedly succeeded for ${failure_mode}" >&2
    exit 1
  fi
  if [[ "$failure_mode" == account-hpa || "$failure_mode" == bad-account-selector || "$failure_mode" == malformed-pod-item || "$failure_mode" == wrong-kind-pod-item || "$failure_mode" == mixed-pod-items || "$failure_mode" == pod-api-denied || "$failure_mode" == preexisting-closed-pod || "$failure_mode" == hpa || "$failure_mode" == hpa-denied || "$failure_mode" == hpa-missing-items || "$failure_mode" == hpa-malformed-items || "$failure_mode" == bad-selector ]]; then
    if grep -q ' scale deployment/' "$fixture_dir/calls-$failure_mode" ||
      grep -q ' patch service ' "$fixture_dir/calls-$failure_mode"; then
      echo "quiesce helper mutated workloads after ${failure_mode} preflight failure" >&2
      exit 1
    fi
  fi
  if [[ "$failure_mode" == endpoint-denied || "$failure_mode" == malformed-endpoint-item || "$failure_mode" == wrong-kind-endpoint-item || "$failure_mode" == account-scale-failure || "$failure_mode" == writer-pod-api-denied || "$failure_mode" == restore-failure || "$failure_mode" == scale-failure ]]; then
    for service in account-service game-session-service automation-scripting-service; do
      [[ "$(<"$fixture_dir/state-$failure_mode/$service")" == firemud-v2-migration-quiesced ]] || {
        echo "Service/$service admission must remain closed after ${failure_mode}" >&2
        exit 1
      }
    done
  fi
done
