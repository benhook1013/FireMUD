"""Run and verify the restricted first-OPEN owners’ native lifecycle operations."""

import json
import re
import subprocess
from hashlib import sha256
from uuid import UUID

_WORLD_FIRST_OPEN_QUERY = """
SELECT jsonb_build_array(a.canonical_game_instance_id, a.canonical_tenant_id,
    a.canonical_realm_id, a.playable_state_namespace_id, a.canonical_version_id,
    a.game_session_tenant_id, a.game_session_game_instance_id, w.lifecycle_epoch,
    a.fixture_provenance_digest)
FROM world_management_service.world_canonical_instance_association a
JOIN world_management_service.world_instance w
    ON w.id = a.world_instance_id AND w.canonical_game_instance_id = a.canonical_game_instance_id
JOIN world_management_service.world_run_owned_fixture_activation activation
    ON activation.world_instance_id = w.id
    AND activation.canonical_game_instance_id = a.canonical_game_instance_id
    AND activation.result_lifecycle_epoch = w.lifecycle_epoch
    AND activation.result_row_version = w.row_version
JOIN world_management_service.world_runtime_required_owner_snapshot snapshot
    ON snapshot.canonical_game_instance_id = a.canonical_game_instance_id
    AND snapshot.target_namespace = a.canonical_target_namespace
JOIN world_management_service.world_runtime_installation_current current_installation
    ON current_installation.target_namespace = snapshot.target_namespace
    AND current_installation.revision = snapshot.registry_revision
    AND current_installation.artifact_digest = snapshot.artifact_digest
WHERE a.canonical_target_namespace = 'dev'
    AND a.control_plane_request_id = :'operation'
    AND a.canonical_authority_kind = 'RUN_OWNED_FIXTURE'
    AND w.status = 'ACTIVE'
    AND snapshot.artifact_digest = :'digest';
"""

_GAME_SESSION_FIRST_OPEN_QUERY = """
SELECT jsonb_build_array(c.canonical_game_instance_id, c.canonical_tenant_id,
    c.realm_id, c.playable_state_namespace_id, c.canonical_version_id,
    c.game_session_tenant_id, c.game_instance_id, c.active_lifecycle_epoch,
    c.fixture_provenance_digest)
FROM game_session_service.game_session_run_owned_fixture_runtime_completion c
JOIN game_session_service.game_session_canonical_initial_admission_attempt a
    USING (target_namespace, initial_admission_request_id)
JOIN game_session_service.gameplay_admission_pointer p
    ON p.id = a.pointer_id AND p.pointer_version = a.pointer_version
    AND p.target_namespace = c.target_namespace AND p.realm_id = c.realm_id
    AND p.canonical_game_instance_id = c.canonical_game_instance_id
    AND p.initial_admission_request_id = c.initial_admission_request_id
    AND p.initial_admission_request_digest = c.request_digest
    AND p.initial_admission_active_epoch = c.active_lifecycle_epoch
    AND p.initial_admission_hold_id = c.hold_id
    AND p.initial_admission_hold_fence = c.hold_fence
    AND p.initial_admission_hold_binding_digest = c.hold_binding_digest
JOIN game_session_service.gameplay_admission_pointer_event e
    ON e.id = a.audit_event_id AND e.pointer_version = a.pointer_version
    AND e.target_namespace = p.target_namespace AND e.realm_id = p.realm_id
    AND e.canonical_game_instance_id = p.canonical_game_instance_id
JOIN game_session_service.game_instances instance
    ON instance.id = c.game_instance_id AND instance.tenant_id = c.game_session_tenant_id
    AND instance.row_version = c.completed_running_row_version
WHERE c.target_namespace = 'dev'
    AND c.control_plane_request_id = :'operation'
    AND c.initial_admission_request_id = 'run-owned-fixture-' || :'operation'
    AND c.origin_kind = 'NO_PRIOR_POINTER'
    AND a.status = 'COMMITTED' AND a.commit_proof_digest IS NOT NULL
    AND p.admission_state = 'OPEN' AND e.admission_state = 'OPEN'
    AND instance.status = 'RUNNING';
"""


_WORLD_LAUNCH = """
SELECT jsonb_build_object('instance',a.canonical_game_instance_id,'tenant',a.canonical_tenant_id,'realm',
    a.canonical_realm_id,'playable_namespace',a.playable_state_namespace_id,'scope',a.playable_state_scope,
    'world_id',a.world_instance_id,'private_instance',a.private_game_instance_key,'epoch',activated.result_lifecycle_epoch,
    'revision',installed.registry_revision,'digest',installed.artifact_digest)
FROM world_management_service.world_canonical_instance_association a
JOIN world_management_service.world_run_owned_fixture_activation activated
    ON activated.world_instance_id=a.world_instance_id
    AND activated.canonical_game_instance_id=a.canonical_game_instance_id
JOIN world_management_service.world_runtime_required_owner_snapshot installed
    ON installed.canonical_game_instance_id=a.canonical_game_instance_id AND installed.target_namespace='dev'
WHERE a.canonical_target_namespace='dev' AND a.canonical_authority_kind='RUN_OWNED_FIXTURE'
    AND a.control_plane_request_id=:'operation' AND installed.artifact_digest=:'digest';
"""

_GAME_SESSION_LAUNCH = """
SELECT jsonb_build_object('runtime_version',c.completed_running_row_version,'pointer_version',attempt.pointer_version,
    'admission_request',c.initial_admission_request_id,'admission_digest',c.request_digest,
    'hold_id',c.hold_id,'hold_fence',c.hold_fence,'hold_binding_digest',c.hold_binding_digest,
    'admission_audit_event',attempt.audit_event_id)
FROM game_session_service.game_session_run_owned_fixture_runtime_completion c
JOIN game_session_service.game_session_canonical_initial_admission_attempt attempt
    USING (target_namespace,initial_admission_request_id)
WHERE c.target_namespace='dev' AND c.control_plane_request_id=:'operation'
    AND c.canonical_tenant_id=:'tenant'::uuid AND c.realm_id=:'realm'::uuid
    AND c.canonical_game_instance_id=:'instance'::uuid AND c.playable_state_namespace_id=:'playable_namespace'::uuid
    AND c.playable_state_scope=:'scope' AND c.active_lifecycle_epoch=:'epoch'::bigint
    AND attempt.status='COMMITTED' AND attempt.pointer_version>0;
"""

_WORLD_COMMITTED_ADMISSION_HOLD = """
SELECT h.status
FROM world_management_service.initial_admission_bind_hold h
JOIN world_management_service.world_instance w
    ON w.tenant_id=h.tenant_id AND w.game_instance_id=h.game_instance_id
WHERE w.id=:'world_id'::bigint AND w.canonical_game_instance_id=:'instance'::uuid
    AND w.canonical_authority_kind='RUN_OWNED_FIXTURE'
    AND h.canonical_target_namespace='dev' AND h.canonical_tenant_id=:'tenant'::uuid
    AND h.canonical_game_instance_id=:'instance'::uuid AND h.realm_uuid=:'realm'::uuid
    AND h.playable_state_namespace_uuid=:'playable_namespace'::uuid
    AND h.playable_state_scope=:'scope' AND h.active_lifecycle_epoch=:'epoch'::bigint
    AND h.initial_admission_request_id=:'admission_request' AND h.request_digest=:'admission_digest'
    AND h.hold_id=:'hold_id'::uuid AND h.hold_fence=:'hold_fence'::uuid
    AND h.hold_binding_digest=:'hold_binding_digest'
    AND h.owner_pointer_version=:'pointer_version'::bigint
    AND h.owner_pointer_audit_id=:'admission_audit_event'
    AND h.status='COMMITTED' AND h.terminal_at IS NOT NULL
    AND h.canonical_owner_proof_bytes IS NOT NULL AND h.canonical_owner_proof_digest IS NOT NULL;
"""


_DRAIN_ARGUMENTS = """
    'dev', :'tenant'::uuid, :'realm'::uuid, :'instance'::uuid, :'epoch'::bigint,
    :'runtime_version'::bigint, :'pointer_version'::bigint, :'request'::varchar
"""
_START_DRAIN = f"SELECT game_session_service.gs_begin_run_owned_fixture_draining({_DRAIN_ARGUMENTS});"
_READ_DRAIN = f"SELECT encode(game_session_service.gs_read_run_owned_fixture_draining({_DRAIN_ARGUMENTS}),'hex');"

_START_TERMINATION = """
SELECT status FROM world_management_service.world_begin_run_owned_fixture_termination(
    :'instance'::uuid, :'epoch'::bigint, :'request'::varchar, decode(:'drain','hex'));
"""

_READ_WORLD_SNAPSHOT = """
SELECT encode(convert_to(jsonb_build_object('schema','firemud.world-fixture-termination-owner-snapshot/v1',
    'namespace',target_namespace,'canonicalTenantId',canonical_tenant_id,'canonicalGameInstanceId',canonical_game_instance_id,
    'playableStateNamespaceId',playable_state_namespace_id,'playableStateScope',playable_state_scope,
    'lifecycleEpoch',lifecycle_epoch,'terminationRequestId',termination_request_id,'registryRevision',registry_revision,
    'artifactDigest',artifact_digest,'requiredOwners',required_owners)::text,'UTF8'),'hex')
FROM world_management_service.world_runtime_termination_owner_snapshot
WHERE target_namespace='dev' AND canonical_game_instance_id=:'instance'::uuid
    AND canonical_tenant_id=:'tenant'::uuid AND playable_state_namespace_id=:'playable_namespace'::uuid
    AND playable_state_scope=:'scope' AND lifecycle_epoch=:'terminating_epoch'::bigint
    AND termination_request_id=:'request' AND registry_revision=:'revision'::bigint AND artifact_digest=:'digest';
"""

_ACK_GAME_SESSION = """
SELECT game_session_service.gs_ack_run_owned_first_open_cleanup(
    'dev', :'instance'::uuid, decode(:'world_snapshot','hex'));
"""
_READ_GAME_SESSION_ACK = """
SELECT encode(game_session_service.gs_read_run_owned_first_open_cleanup_ack(
    'dev', :'instance'::uuid, decode(:'world_snapshot','hex')),'hex');
"""

_WORLD_OWNER_ARGUMENTS = """
    :'instance'::uuid, 'dev', :'tenant'::uuid, :'playable_namespace'::uuid, :'scope'::varchar,
    :'terminating_epoch'::bigint, :'request'::varchar, :'revision'::bigint, :'digest'::varchar
"""
_RECORD_GAME_SESSION_ACK = f"""
SELECT evidence_digest FROM world_management_service.world_runtime_record_termination_owner_ack(
    {_WORLD_OWNER_ARGUMENTS},'game-session-service',decode(:'gs_ack','hex'),:'gs_ack_digest'::varchar);
"""
_WORLD_CLEANUP = f"""
SELECT evidence_digest FROM world_management_service.world_cleanup_run_owned_fixed_preset(
    {_WORLD_OWNER_ARGUMENTS},:'world_id'::bigint,:'private_instance'::bigint);
"""
_WORLD_PLACEMENT_CLEANUP = f"""
SELECT encode(evidence_bytes,'hex') FROM world_management_service.world_cleanup_run_owned_fixed_preset(
    {_WORLD_OWNER_ARGUMENTS},:'world_id'::bigint,:'private_instance'::bigint);
"""
_READ_WORLD_PLACEMENT_CLEANUP = """
SET LOCAL TIME ZONE 'UTC';
SELECT jsonb_build_object(
    'ack', encode(a.evidence_bytes,'hex'), 'digest', a.evidence_digest,
    'locations', (SELECT coalesce(jsonb_agg(jsonb_build_object(
        'operationId', l.initial_location_operation_id,
        'locationRowDigest', 'sha256:' || encode(sha256(convert_to(to_jsonb(l)::text,'UTF8')),'hex')
    )), '[]'::jsonb) FROM world_management_service.character_location l
        WHERE l.world_instance_id=w.id OR l.canonical_game_instance_id=a.canonical_game_instance_id),
    'operations', (SELECT coalesce(jsonb_agg(jsonb_build_object(
        'operationId', o.operation_id, 'requestDigest', o.request_digest, 'resultDigest', o.result_digest,
        'outcome', o.outcome
    )), '[]'::jsonb) FROM world_management_service.world_canonical_initial_player_location_operation o
        WHERE o.world_instance_id=w.id OR o.canonical_game_instance_id=a.canonical_game_instance_id))
FROM world_management_service.world_runtime_termination_owner_ack a
JOIN world_management_service.world_instance w
    ON w.id=:'world_id'::bigint AND w.canonical_game_instance_id=a.canonical_game_instance_id
WHERE a.owner_id='world-management-service' AND a.target_namespace='dev'
    AND a.canonical_game_instance_id=:'instance'::uuid AND a.canonical_tenant_id=:'tenant'::uuid
    AND a.playable_state_namespace_id=:'playable_namespace'::uuid AND a.playable_state_scope=:'scope'
    AND a.lifecycle_epoch=:'terminating_epoch'::bigint AND a.termination_request_id=:'request'
    AND a.registry_revision=:'revision'::bigint AND a.artifact_digest=:'digest'
    AND NOT EXISTS (SELECT 1 FROM world_management_service.region_instance r
        WHERE r.tenant_id=w.tenant_id AND r.game_instance_id=w.game_instance_id)
    AND NOT EXISTS (SELECT 1 FROM world_management_service.zone_instance z
        WHERE z.tenant_id=w.tenant_id AND z.game_instance_id=w.game_instance_id)
    AND NOT EXISTS (SELECT 1 FROM world_management_service.room_instance r
        WHERE r.tenant_id=w.tenant_id AND r.game_instance_id=w.game_instance_id)
    AND NOT EXISTS (SELECT 1 FROM world_management_service.room_instance_exit e
        WHERE e.tenant_id=w.tenant_id AND e.game_instance_id=w.game_instance_id);
"""
_FINISH_WORLD = """
SELECT status FROM world_management_service.world_finish_run_owned_fixture_termination(
    :'instance'::uuid, :'terminating_epoch'::bigint, :'request'::varchar, :'revision'::bigint, :'digest'::varchar);
"""
_READ_TERMINAL = """
SELECT w.lifecycle_epoch
FROM world_management_service.world_fixture_termination_completion terminal
JOIN world_management_service.world_instance w ON w.id=terminal.world_instance_id
JOIN world_management_service.world_runtime_termination_owner_snapshot snapshot
    ON snapshot.canonical_game_instance_id=terminal.canonical_game_instance_id
WHERE w.canonical_authority_kind='RUN_OWNED_FIXTURE' AND w.status='TERMINATED'
    AND w.id=:'world_id'::bigint AND w.canonical_game_instance_id=:'instance'::uuid
    AND terminal.terminating_lifecycle_epoch=:'terminating_epoch'::bigint
    AND terminal.termination_request_id=:'request' AND w.termination_request_id=:'request'
    AND snapshot.registry_revision=:'revision'::bigint AND snapshot.artifact_digest=:'digest';
"""
_WORLD = "world-management-service"
_GAME_SESSION = "game-session-service"
_DIGEST = re.compile(r"sha256:[0-9a-f]{64}\Z")
_HEX = re.compile(r"(?:[0-9a-f]{2})+\Z")
_FAMILIES = {
    _WORLD: dict.fromkeys(("world_instance", "region_instance", "zone_instance", "room_instance", "room_instance_exit"),
                         "S3"),
    _GAME_SESSION: {
        "game_instances": "S3",
        "game_session_canonical_realm_catalog": "S1",
        "gameplay_admission_pointer": "S1",
        "gameplay_tenant_shared_playable_state_namespace": "S1",
    },
}
_CLEANUP = {
    _WORLD: (
        "world-cleanup-run-owned-fixed-preset/v1", "world-run-owned-fixed-preset-cleanup-ack/v1",
        "world-run-owned-fixed-preset-retain-provenance/v1",
    ),
    _GAME_SESSION: (
        "gs-cleanup-run-owned-first-open/v1", "gs-run-owned-first-open-cleanup-ack/v1",
        "gs-run-owned-first-open-retain-namespace-and-history/v1",
    ),
}


def read_committed_first_open(read_sql, operation_id: UUID, installation_digest: str):
    """Read from both pinned native stores, scoped by the operation and the held installation.

    The installer owns the authenticated read-only transport and current stores.
    A pending or foreign receipt supplies no terminal evidence.
    """
    if not isinstance(operation_id, UUID) or operation_id.int == 0:
        raise ValueError("First OPEN requires a nonnil fixture operation")
    if not re.fullmatch(r"sha256:[0-9a-f]{64}", installation_digest):
        raise ValueError("First OPEN requires the exact installation digest")
    operation = str(operation_id)
    world = read_sql(
        _WORLD, _WORLD_FIRST_OPEN_QUERY, {"operation": operation, "digest": installation_digest},
    )
    game_session = read_sql(_GAME_SESSION, _GAME_SESSION_FIRST_OPEN_QUERY, {"operation": operation})
    if not world or not game_session:
        return None
    world_identity = json.loads(world)
    game_session_identity = json.loads(game_session)
    if world_identity != game_session_identity:
        raise ValueError("World and Game Session first-OPEN identities differ")
    return operation, installation_digest, "committed"


def first_open_owner_families(owner, source_id, *, include_actor_placement=False):
    """Declare only the families covered by the restricted first-OPEN cleanup operations."""
    families = _FAMILIES[owner]
    operation, acknowledgement, retention = _CLEANUP[owner]
    if owner == _WORLD and include_actor_placement:
        families = {**families, "character_location": "S3"}
        operation = "world-cleanup-run-owned-fixed-preset/v2"
        acknowledgement = "world-run-owned-fixed-preset-cleanup-ack/v2"
        retention = "world-run-owned-fixed-preset-retain-fenced-placement/v2"
    return [
        {
            "familyId": family, "catalogSourceId": source_id, "replacementClass": replacement,
            "cleanupContract": {
                "operation": operation, "requestIdentity": "world-runtime-termination-snapshot/v1",
                "acknowledgement": acknowledgement, "retention": retention,
            },
        }
        for family, replacement in sorted(families.items())
    ]


def _verified_placement_cleanup(raw, expected_ack):
    current = json.loads(raw)
    ack = current["ack"]
    if (
        not _HEX.fullmatch(ack)
        or (expected_ack is not None and ack != expected_ack)
        or current["digest"] != "sha256:" + sha256(bytes.fromhex(ack)).hexdigest()
    ):
        raise ValueError("World placement cleanup acknowledgement bytes changed")
    evidence = json.loads(bytes.fromhex(ack))
    locations, operations = current["locations"], current["operations"]
    if not locations and not operations:
        expected = {"disposition": "ABSENT"}
    elif len(locations) == len(operations) == 1:
        location, operation = locations[0], operations[0]
        if operation["outcome"] != "APPLIED" or operation["operationId"] != location["operationId"]:
            raise ValueError("World placement cleanup retained a different original placement")
        expected = {
            "disposition": "RETAINED_FENCED_INITIAL_LOCATION",
            **location,
            "requestDigest": operation["requestDigest"], "resultDigest": operation["resultDigest"],
        }
    else:
        raise ValueError("World placement cleanup retained unexpected location history")
    if (
        evidence["schema"] != "world-run-owned-fixed-preset-cleanup-ack/v2"
        or evidence["characterLocation"] != expected
    ):
        raise ValueError("World placement cleanup acknowledgement differs from retained owner state")
    return expected["disposition"]


def terminate_installed_first_open(
    read_sql, execute_owner_sql, require_current, *, operation_id, digest, termination_request_id,
    placement_cleanup_result=None,
):
    """Terminate only the first-OPEN-only installation as its trusted run owner.

    Use separately authenticated native owner connections. Each write call returns only after
    commit. The caller must retain the sealed workload, verified first-OPEN storage mode and
    drained clients throughout. This does not perform or authorize physical disposal.
    """
    if not all(isinstance(value, UUID) and value.int for value in (operation_id, termination_request_id)):
        raise ValueError("Fixture termination requires two nonnil operation identities")
    if operation_id == termination_request_id or not _DIGEST.fullmatch(digest):
        raise ValueError("Fixture termination requires a distinct request and held installation digest")
    params = {"operation": str(operation_id), "digest": digest, "request": str(termination_request_id)}

    def read(owner, statement):
        require_current()
        value = read_sql(owner, statement, params)
        require_current()
        if not value:
            raise ValueError(f"Required native {owner} termination readback is unavailable")
        return value

    def write(owner, statement, expected):
        require_current()
        value = execute_owner_sql(owner, statement, params)
        require_current()
        if not expected(value):
            raise ValueError(f"Unexpected native {owner} termination result")
        return value

    world_identity = json.loads(read(_WORLD, _WORLD_LAUNCH))
    if world_identity["digest"] != digest or world_identity["scope"] != "SHARED":
        raise ValueError("The retained World launch differs from the held first-OPEN fixture")
    params.update(world_identity, terminating_epoch=world_identity["epoch"] + 1)
    params.update(json.loads(read(_GAME_SESSION, _GAME_SESSION_LAUNCH)))
    if read(_WORLD, _WORLD_COMMITTED_ADMISSION_HOLD) != "COMMITTED":
        raise ValueError("World has not settled the exact first-OPEN admission hold")
    write(_GAME_SESSION, _START_DRAIN, lambda value: value in {"t", "f"})
    params["drain"] = read(_GAME_SESSION, _READ_DRAIN)
    status = write(_WORLD, _START_TERMINATION, lambda value: value in {"TERMINATING", "TERMINATED"})
    world_ack = None
    proof_failure = None
    if status == "TERMINATING":
        params["world_snapshot"] = read(_WORLD, _READ_WORLD_SNAPSHOT)
        write(_GAME_SESSION, _ACK_GAME_SESSION, lambda value: value in {"t", "f"})
        params["gs_ack"] = read(_GAME_SESSION, _READ_GAME_SESSION_ACK)
        if not _HEX.fullmatch(params["gs_ack"]):
            raise ValueError("Game Session did not return the original committed acknowledgement bytes")
        params["gs_ack_digest"] = "sha256:" + sha256(bytes.fromhex(params["gs_ack"])).hexdigest()
        write(_WORLD, _RECORD_GAME_SESSION_ACK, lambda value: value == params["gs_ack_digest"])
        if placement_cleanup_result is not None:
            world_ack = write(_WORLD, _WORLD_PLACEMENT_CLEANUP, _HEX.fullmatch)
            try:
                write(_WORLD, _WORLD_PLACEMENT_CLEANUP, lambda value: value == world_ack)
            except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as failure:
                proof_failure = failure
        else:
            write(_WORLD, _WORLD_CLEANUP, _DIGEST.fullmatch)
        write(_WORLD, _FINISH_WORLD, lambda value: value == "TERMINATED")
    if read(_WORLD, _READ_TERMINAL) != str(params["terminating_epoch"] + 1):
        raise ValueError("The final World lifecycle epoch does not match the frozen termination")
    if placement_cleanup_result is not None:
        if proof_failure is None:
            try:
                disposition = _verified_placement_cleanup(read(_WORLD, _READ_WORLD_PLACEMENT_CLEANUP), world_ack)
                print(f"Installed World placement cleanup verified disposition={disposition} replay={world_ack is not None}")
            except (OSError, ValueError, RuntimeError, TypeError, KeyError, subprocess.SubprocessError) as failure:
                proof_failure = failure
        placement_cleanup_result(proof_failure)
    return str(termination_request_id), digest, "terminated"
