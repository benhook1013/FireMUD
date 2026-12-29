#!/usr/bin/env bash
# Restore configuration only. The recovery controller owns workload release.
set -euo pipefail

BACKUP_NAME=${1:?"Usage: restore-cluster.sh <backup-name> [target-namespace]"}
NAMESPACE=${2:-${FIREMUD_K8S_NAMESPACE:-firemud}}
if [[ ! "$NAMESPACE" =~ ^[a-z0-9]([-a-z0-9]*[a-z0-9])?$ || ${#NAMESPACE} -gt 63 ]]; then
  echo "Invalid restore namespace, so nothing was changed" >&2
  exit 1
fi

# An empty namespace by itself is no fence. Require an unscoped zero-pod quota
# observed by the quota controller, and leave it in place even after success.
quarantined() {
  local quota pods wanted
  quota=$(kubectl get resourcequota firemud-restore-quarantine -n "$NAMESPACE" \
    -o 'jsonpath={.spec.hard.pods}/{.status.hard.pods}/{.status.used.pods}/{.spec.scopes}/{.spec.scopeSelector}/{.metadata.deletionTimestamp}') || return 1
  [[ "$quota" == "0/0/0///" ]] || return 1
  pods=$(kubectl get pods -n "$NAMESPACE" -o name) || return 1
  [[ -z "$pods" ]] || return 1
  wanted=$(kubectl get deployment account-service -n "$NAMESPACE" --ignore-not-found -o 'jsonpath={.spec.replicas}') || return 1
  [[ -z "$wanted" || "$wanted" == "0" ]]
}

if ! quarantined; then
  echo "Cannot verify the zero-pod quarantine and stopped Account in $NAMESPACE, so nothing was changed" >&2
  exit 1
fi

# Exclude all workload controllers, pods, credentials and cluster resources.
mapping=()
if [[ "$NAMESPACE" != firemud ]]; then
  mapping=(--namespace-mappings "firemud:$NAMESPACE")
fi
# Name this exact request before creation; --wait can exit zero on a failed restore.
restore_name="firemud-config-bootstrap-$(python3 -c 'import uuid; print(uuid.uuid4().hex)')"
velero restore create "$restore_name" --from-backup "$BACKUP_NAME" --include-namespaces firemud "${mapping[@]}" \
  --include-resources configmaps --include-cluster-resources=false --wait

if ! quarantined; then
  echo "Cannot confirm quarantine after restore in $NAMESPACE. Stop recovery and check the target" >&2
  exit 1
fi
# Velero 1.19.0 wait observes terminal failure as well as completion. Read back
# the exact newly named restore using the same Velero namespace configuration.
if ! velero restore get "$restore_name" -o json | python3 -c '
import json
import sys

try:
    restore = json.load(sys.stdin)
    completed = (
        restore["metadata"]["name"] == sys.argv[1]
        and restore["spec"]["backupName"] == sys.argv[2]
        and not restore["metadata"].get("deletionTimestamp")
        and restore["status"]["phase"] == "Completed"
    )
except (ValueError, KeyError, TypeError, AttributeError):
    completed = False
sys.exit(0 if completed else 1)
' "$restore_name" "$BACKUP_NAME"; then
  echo "Cannot confirm completed Velero configuration bootstrap. Keep quarantine in place and check the restore" >&2
  exit 1
fi
echo "Velero configuration bootstrap finished in $NAMESPACE. Keep workloads stopped for recovery"
