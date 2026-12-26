"""Read original INITIAL Account ownership independently in installed Kind smoke."""

import json
import os
import re
import select
import subprocess
import time
from hashlib import sha256
from uuid import UUID, uuid4

from kind_native_backing import require, run
from kind_serial_hold import post_open_read_seconds

_DATABASE = "game_session_service"
_MAX_SQL_OUTPUT = 64 * 1024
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
    ON claim.canonical_tenant_id = t.tenant_id AND claim.target_namespace = :'workload'
JOIN game_session_fresh_tenant_association fresh
    USING (target_namespace, canonical_tenant_id, association_operation_id,
        association_request_id, association_kind)
WHERE i.original_request_id = :'request'::uuid AND i.account_id = :'account'::uuid
    AND t.target_ordinal = 0 AND t.tenant_id = :'tenant'::uuid
    AND t.playable_state_namespace_id = :'namespace'::uuid
    AND t.target_state IN ('NEVER_DISPATCHED', 'DISPATCH_POSSIBLE', 'OPEN_INSTALLED')
    AND fresh.association_kind = 'FRESH_SOURCE_BOUND'
    AND login.caller_context_id = i.original_caller_context_id
    AND login.expected_attempt_fence = i.original_attempt_fence
    AND (t.target_state = 'OPEN_INSTALLED' OR NOT login.abandoned)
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


class OpenSqlSession:
    """Run one caller's read-only statements in turn on one open psql, in place of ``run``.

    Every call sends its own transaction, so it reads current rows. A failed call ends the session.
    """

    def __init__(self):
        self._command = None
        self._process = None

    def __enter__(self):
        return self

    def __exit__(self, *_):
        self.close()

    def close(self):
        process, self._process, self._command = self._process, None, None
        if process is None:
            return
        process.kill()
        process.stdin.close()
        process.stdout.close()
        process.wait(timeout=5)

    def __call__(self, command, body, *, timeout):
        deadline = time.monotonic() + post_open_read_seconds(timeout)
        marker = uuid4().hex
        try:
            if self._process is None:
                self._process = subprocess.Popen(
                    command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, bufsize=0)
                self._command = list(command)
            require(self._command == list(command), "The open SQL session belongs to another read")
            self._process.stdin.write(f"{body}SELECT '{marker}';\n".encode("ascii"))
            end, raw = f"{marker}\n".encode("ascii"), b""
            while not raw.endswith(end):
                remaining = deadline - time.monotonic()
                require(remaining > 0 and len(raw) <= _MAX_SQL_OUTPUT, "The SQL reply did not arrive in its limits")
                if select.select([self._process.stdout], [], [], remaining)[0]:
                    chunk = os.read(self._process.stdout.fileno(), 65536)
                    require(chunk, "The open SQL session ended")
                    raw += chunk
            post_open_read_seconds(timeout)
            return raw[:-len(end)].decode("utf-8")
        except BaseException:
            self.close()
            raise


def _read_original_initial_account(scope, request_id, actor_grant, seconds, query=run):
    require(actor_grant["runId"] == scope.name and actor_grant["trustedGameSessionNamespace"] == "dev",
            "INITIAL Account read requires the current installed actor scope")
    target = actor_grant["expectedTarget"]
    variables = {
        "request": _uuid(request_id), "account": _uuid(actor_grant["canonicalAccountUuid"]),
        "tenant": _uuid(target["canonicalTenantUuid"]), "namespace": _uuid(target["playableStateNamespaceUuid"]),
        "workload": "dev",
    }
    command = list(scope.kubectl("exec", "-i", "postgres", "--", "psql", "-qAXt", "-U", "postgres",
                                 "-d", _DATABASE, "-v", "ON_ERROR_STOP=1"))
    for key, value in variables.items():
        command.extend(("-v", f"{key}={value}"))
    raw = query(command, "BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;\n" + _READ_CURRENT + "COMMIT;\n",
                timeout=seconds).strip()
    return decode_original_initial_account(raw)


def decode_original_initial_account(raw):
    """Check the one row of ``_READ_CURRENT`` against its own retained digests."""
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


def read_original_initial_account_context(scope, request_id, actor_grant, seconds, query=run):
    """Bind the challenge locator to the installed account, claim, control row and target."""
    owner, target, _ = _read_original_initial_account(scope, request_id, actor_grant, seconds, query)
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


def read_installed_original_new_receipt(scope, actor_grant, placement, seconds):
    """Read the exact provisional candidate and both binding-local acknowledgements."""
    from kind_installed_actor_assignment import _read_owner

    require(actor_grant["runId"] == scope.name and actor_grant["trustedGameSessionNamespace"] == "dev",
            "Original NEW read requires the current installed actor scope")
    target = actor_grant["expectedTarget"]
    return _read_owner(
        scope, _DATABASE, """
        SELECT json_build_object(
            'transitionId', t.transition_id, 'characterId', b.character_id,
            'candidateReadbackDigest', t.original_new_candidate_readback_digest,
            'accountMemberOperationId', am.operation_id,
            'issuerAcknowledgementDigest', ia.acknowledgement_digest)
        FROM game_session_service.game_session_canonical_binding_transition t
        JOIN game_session_service.game_session_canonical_gameplay_binding_inventory b
          ON b.transition_id = t.transition_id AND b.binding_ref = t.candidate_binding_ref
          AND b.binding_generation = t.candidate_binding_generation
        JOIN game_session_service.game_session_canonical_account_member_repair_operation am
          ON am.transition_id = t.transition_id AND am.binding_ref = b.binding_ref
          AND am.binding_generation = b.binding_generation AND am.account_id = b.account_id
          AND am.tenant_id = b.tenant_id AND am.account_index_fence = b.account_index_fence
        JOIN game_session_service.game_session_canonical_issuer_binding_local_acknowledgement ia
          ON ia.transition_id = t.transition_id AND ia.binding_ref = b.binding_ref
          AND ia.binding_generation = b.binding_generation AND ia.reservation_id = b.issuer_reservation_id
        WHERE t.status = 'PROVISIONAL' AND t.expected_prior_binding_ref IS NULL
          AND t.original_new_candidate_state = 'READBACK_CONFIRMED'
          AND t.original_new_candidate_readback_digest ~ '^sha256:[0-9a-f]{64}$'
          AND b.lifecycle = 'PROVISIONAL' AND b.playable_state_scope = 'SHARED'
          AND b.account_id = :'account'::uuid AND b.tenant_id = :'tenant'::uuid
          AND b.playable_state_namespace_id = :'namespace'::uuid AND b.game_instance_id = :'game'::uuid
          AND b.character_id = :'character'::uuid AND am.status = 'ACKNOWLEDGED'
          AND am.readback_member = am.member AND ia.acknowledgement_digest ~ '^sha256:[0-9a-f]{64}$';
        """, seconds, account=_uuid(actor_grant["canonicalAccountUuid"]),
        tenant=_uuid(target["canonicalTenantUuid"]), namespace=_uuid(target["playableStateNamespaceUuid"]),
        game=_uuid(target["gameInstanceId"]), character=_uuid(placement["actor"]["characterUuid"]),
    )



def provision_installed_capacity_evidence_budget(
    scope, backing, actor_grant, placement, require_custody, deadline_seconds,
):
    """Install and independently read one bounded budget for the exact provisional fixture tenant."""
    from kind_installed_actor_assignment import _read_owner

    require_custody()
    backing.check_scope()
    installed = json.loads((scope.root / "postgres-installation-receipt.json").read_bytes())
    require(
        installed["nodeUid"] == scope.node_uid and installed["namespaceUid"] == scope.namespace_uid
        and installed["gameSessionMigration"]["legacyDisposition"] == "VERIFIED",
        "Capacity budget requires the exact migrated installed fixture",
    )
    backing.check_pod("postgres", installed["podUid"], installed["image"])
    source = read_installed_original_new_receipt(scope, actor_grant, placement, deadline_seconds(8))
    tenant = _uuid(actor_grant["expectedTarget"]["canonicalTenantUuid"])
    transition = _uuid(source["transitionId"])
    digest = source["candidateReadbackDigest"]
    require(re.fullmatch(r"sha256:[0-9a-f]{64}", digest), "Capacity budget source digest is invalid")
    require_custody()
    run(
        backing.kube + [
            "exec", "-i", "postgres", "--", "psql", "-qAXt", "-U", "postgres", "-d", _DATABASE,
            "-v", "ON_ERROR_STOP=1", "-v", f"tenant={tenant}", "-v", f"transition={transition}",
            "-v", f"digest={digest}",
        ],
        """BEGIN;
        INSERT INTO game_session_service.game_session_capacity_evidence_budget
            (tenant_id, maximum_records, maximum_binding_bytes, maximum_retained_records)
        SELECT g.tenant_id, 1, 1048576, 1
        FROM game_session_service.game_session_canonical_tenant_gameplay_tag g
        JOIN game_session_service.game_session_canonical_binding_transition t ON t.tenant_id = g.tenant_id
        WHERE g.tenant_id = :'tenant'::uuid AND t.transition_id = :'transition'::uuid
            AND t.status = 'PROVISIONAL' AND t.admission_target_namespace = 'dev'
            AND t.original_new_candidate_readback_digest = :'digest'
        ON CONFLICT (tenant_id) DO NOTHING;
        COMMIT;
        """,
        timeout=deadline_seconds(8),
    )
    exact = _read_owner(
        scope, _DATABASE, """SELECT json_build_object(
            'tenantId', tenant_id, 'records', maximum_records, 'bytes', maximum_binding_bytes,
            'retained', maximum_retained_records)
        FROM game_session_service.game_session_capacity_evidence_budget
        WHERE tenant_id = :'tenant'::uuid;""",
        deadline_seconds(8), tenant=tenant,
    )
    require(
        exact == {"tenantId": tenant, "records": 1, "bytes": 1048576, "retained": 1}
        and source == read_installed_original_new_receipt(scope, actor_grant, placement, deadline_seconds(8)),
        "Installed capacity budget differs from the exact provisional fixture",
    )
    backing.check_pod("postgres", installed["podUid"], installed["image"])
    require_custody()
    return exact
