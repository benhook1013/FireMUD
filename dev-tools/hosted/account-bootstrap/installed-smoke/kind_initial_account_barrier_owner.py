"""Read original INITIAL Account ownership independently in installed Kind smoke."""

import json
from hashlib import sha256
from uuid import UUID

from kind_native_backing import require, run

_DATABASE = "game_session_service"
_NO_ACTIVE = "NO_ACTIVE_ACCOUNT_WIDE_FLOW"
_READ_CURRENT = """
SET LOCAL search_path = game_session_service, pg_catalog;
SELECT json_build_object(
    'owner', json_build_object(
        'initializerId', i.initializer_id, 'originalRequestId', i.original_request_id,
        'originalCallerContextId', i.original_caller_context_id,
        'originalAttemptFence', i.original_attempt_fence, 'accountId', i.account_id,
        'accountLoginEvidenceDigest', i.account_login_evidence_digest,
        'sourceControlState', i.source_control_state, 'sourceControlEpoch', i.source_control_epoch::text,
        'inventorySnapshotRevision', i.inventory_snapshot_revision::text,
        'sourceControlDigest', i.source_control_digest),
    'target', json_build_object(
        'targetOrdinal', t.target_ordinal, 'tenantId', t.tenant_id,
        'playableStateNamespaceId', t.playable_state_namespace_id,
        'tenantGameplayTag', tag.tenant_gameplay_tag, 'workloadNamespace', claim.target_namespace,
        'allocationVersion', tag.allocation_version),
    'installation', json_build_object(
        'state', t.target_state, 'installedFieldsDigest', t.installed_fields_digest,
        'completed', t.completed_at IS NOT NULL))
FROM game_session_canonical_initial_account_barrier_initializer i
JOIN game_session_canonical_initial_account_barrier_target t
    USING (initializer_id, original_request_id, account_id)
JOIN game_session_initial_gameplay_login_journal login ON login.request_id = i.original_request_id
JOIN game_session_canonical_account_coverage_control control ON control.account_id = i.account_id
JOIN game_session_canonical_tenant_gameplay_tag tag ON tag.tenant_id = t.tenant_id
JOIN game_session_tenant_canonical_claim claim
    ON claim.canonical_tenant_id = t.tenant_id AND claim.target_namespace = 'dev'
JOIN game_session_fresh_tenant_association fresh
    USING (target_namespace, canonical_tenant_id, association_operation_id,
        association_request_id, association_kind)
WHERE i.original_request_id = :'request'::uuid AND i.account_id = :'account'::uuid
    AND t.target_ordinal = 0 AND t.tenant_id = :'tenant'::uuid
    AND t.playable_state_namespace_id = :'namespace'::uuid
    AND t.target_state IN ('NEVER_DISPATCHED', 'DISPATCH_POSSIBLE', 'OPEN_INSTALLED')
    AND fresh.association_kind = 'FRESH_SOURCE_BOUND'
    AND login.caller_context_id = i.original_caller_context_id
    AND login.expected_attempt_fence = i.original_attempt_fence AND NOT login.abandoned
    AND login.verified_token_jti IS NOT NULL AND login.verified_token_sha256 IS NOT NULL
    AND login.verified_token_generation IS NOT NULL AND login.verified_issuance_fence IS NOT NULL
    AND control.state = 'NO_ACTIVE_ACCOUNT_WIDE_FLOW' AND i.source_control_state = control.state
    AND control.last_operation_fence = i.source_control_epoch
    AND control.current_operation_id IS NULL AND control.current_fence_intent_id IS NULL
    AND control.current_operation_fence IS NULL AND control.account_admission_fence IS NULL
    AND control.historical_account_admission_fence IS NULL AND control.coverage_fence IS NULL
    AND control.inventory_snapshot_revision IS NULL AND control.coverage_generation IS NULL;
"""


def _digest(value):
    # All string operands here are UUIDs, decimal integers, or fixed ASCII tokens.
    canonical = json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=True)
    return "sha256:" + sha256(canonical.encode("ascii")).hexdigest()


def _uuid(value):
    parsed = UUID(value)
    require(parsed.int != 0 and str(parsed) == value, "INITIAL observation needs canonical UUID scope")
    return value


def _read_original_initial_account(scope, request_id, actor_grant, seconds):
    require(actor_grant["runId"] == scope.name and actor_grant["trustedGameSessionNamespace"] == "dev",
            "INITIAL Account read requires the current installed actor scope")
    target = actor_grant["expectedTarget"]
    variables = {
        "request": _uuid(request_id), "account": _uuid(actor_grant["canonicalAccountUuid"]),
        "tenant": _uuid(target["canonicalTenantUuid"]), "namespace": _uuid(target["playableStateNamespaceUuid"]),
    }
    command = list(scope.kubectl("exec", "-i", "postgres", "--", "psql", "-qAXt", "-U", "postgres",
                                 "-d", _DATABASE, "-v", "ON_ERROR_STOP=1"))
    for key, value in variables.items():
        command.extend(("-v", f"{key}={value}"))
    raw = run(command, "BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;\n" + _READ_CURRENT + "COMMIT;\n",
              timeout=seconds).strip()
    require(len(raw.splitlines()) == 1, "No exact current installed INITIAL Account owner")
    row = json.loads(raw)
    owner = row["owner"]
    target = row["target"]
    control = {
        "accountId": owner["accountId"], "state": _NO_ACTIVE, "lastOperationFence": owner["sourceControlEpoch"],
        "currentOperationId": None, "currentFenceIntentId": None, "currentOperationFence": None,
        "accountAdmissionFence": None, "historicalAccountAdmissionFence": None, "coverageFence": None,
        "inventorySnapshotRevision": None, "coverageGeneration": None,
    }
    require(owner["sourceControlDigest"] == _digest(control), "Installed Account control digest differs")
    require(target["tenantGameplayTag"] == f"g{target['allocationVersion']}-{target['tenantId'].replace('-', '')}",
            "Installed INITIAL target tag differs from its retained tenant assignment")
    owner["targetDigest"] = _digest({**owner, "tenantId": target["tenantId"],
                                    "playableStateNamespaceId": target["playableStateNamespaceId"]})
    owner["ownerKind"] = "INITIAL_ACCOUNT_BARRIER"
    return owner, target, row["installation"]


def read_original_initial_account_context(scope, request_id, actor_grant, seconds):
    """Bind the challenge locator to the installed account, claim, control row and target."""
    owner, target, _ = _read_original_initial_account(scope, request_id, actor_grant, seconds)
    return owner, target


def read_installed_initial_account_receipt(scope, request_id, actor_grant, seconds):
    """Read the exact completed target after the player response."""
    owner, target, installation = _read_original_initial_account(scope, request_id, actor_grant, seconds)
    digest = installation["installedFieldsDigest"]
    require(installation["state"] == "OPEN_INSTALLED" and installation["completed"] is True
            and isinstance(digest, str) and len(digest) == 71 and digest.startswith("sha256:")
            and all(digit in "0123456789abcdef" for digit in digest[7:]),
            "The exact INITIAL Account target did not complete")
    return {
        "initializerId": owner["initializerId"],
        "requestId": owner["originalRequestId"],
        "tenantId": target["tenantId"],
        "playableStateNamespaceId": target["playableStateNamespaceId"],
        "installedFieldsDigest": digest,
    }
