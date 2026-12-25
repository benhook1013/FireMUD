"""Issue one PRESEEDED action for the exact installed Demo account and committed target."""

import hashlib
import json
import os
import ssl
import struct
from uuid import UUID, uuid5

from kind_native_backing import require, run


def _read_owner(scope, database, query, timeout, **variables):
    command = list(scope.kubectl(
        "exec", "-i", "postgres", "--", "psql", "-qAXt", "-U", "postgres",
        "-d", database, "-v", "ON_ERROR_STOP=1",
    ))
    for key, value in variables.items():
        command.extend(("-v", f"{key}={value}"))
    raw = run(command, "BEGIN READ ONLY;\n" + query + "\nCOMMIT;\n", timeout=timeout).strip()
    require(len(raw.splitlines()) == 1, "Exactly one current installed actor source is required")
    return json.loads(raw)


def _intent_digest(assignment, account, target, name):
    fields = (
        "firemud.entity.preseeded-actor-assignment.v4.fixture", assignment, account, "PLAYER", name,
        target["canonicalTenantUuid"], target["realmUuid"], target["worldSlug"], target["realmSlug"],
        target["gameInstanceId"], str(target["catalogRevision"]), target["canonicalVersionUuid"],
        target["frozenPolicyDigest"], target["playableStateNamespaceUuid"],
        target["fixturePolicySeal"]["operationUuid"], target["fixturePolicySeal"]["evidenceDigest"],
        "SHARED", "PRESEEDED_ONLY",
    )
    digest = hashlib.sha256()
    for field in fields:
        raw = field.encode("utf-8")
        digest.update(struct.pack(">I", len(raw)))
        digest.update(raw)
    return digest.hexdigest()


def authorize_installed_fixture_actor(scope, deadline_seconds, *, publish_intent):
    initial = json.loads((scope.root / "capability.json").read_bytes())
    operation = str(UUID(initial["operationId"]))
    require(
        initial["runId"] == scope.name and initial["composeProjectName"] == scope.name,
        "Fixture actor provisioning requires the exact installed scope",
    )
    target = _read_owner(scope, "game_session_service", """SELECT jsonb_build_object(
        'canonicalTenantUuid', a.canonical_tenant_id, 'realmUuid', a.realm_id, 'worldSlug', a.world_slug,
        'realmSlug', c.realm_slug, 'gameInstanceId', a.canonical_game_instance_id,
        'catalogRevision', c.catalog_revision, 'canonicalVersionUuid', a.canonical_version_id,
        'frozenPolicyDigest', substring(c.fixture_policy_seal_evidence_digest from 8),
        'playableStateNamespaceUuid', a.playable_state_namespace_id,
        'playableStateScope', 'PLAYABLE_STATE_SCOPE_SHARED',
        'fixturePolicySeal', jsonb_build_object('operationUuid', c.fixture_policy_seal_operation_id,
            'evidenceDigest', c.fixture_policy_seal_evidence_digest))
      FROM game_session_service.game_session_canonical_initial_admission_attempt a
      JOIN game_session_service.game_session_canonical_realm_catalog c USING (target_namespace,realm_id)
      WHERE a.target_namespace = 'dev' AND a.initial_admission_request_id = :'request'
        AND a.status = 'COMMITTED' AND a.pointer_version = 1
        AND a.canonical_tenant_id = c.canonical_tenant_id AND a.world_slug = c.world_slug
        AND a.expected_catalog_revision = c.catalog_revision AND c.visible AND c.public_production
        AND a.playable_state_namespace_id = c.playable_state_namespace_id
        AND a.playable_state_scope = 'SHARED' AND c.state_scope = 'SHARED'
        AND c.character_creation_policy = 'PRESEEDED_ONLY'
        AND c.fixture_policy_seal_operation_id = :'operation'::UUID;""",
        deadline_seconds(8), request="run-owned-fixture-" + operation, operation=operation)
    account = str(UUID(_read_owner(
        scope, "account_service",
        """SELECT to_json(account_uuid) FROM account_service.accounts
           WHERE email='demo@example.com' AND email_verified AND lifecycle_state='active';""",
        deadline_seconds(8))))
    assignment = str(uuid5(UUID(operation), f"firemud:installed-preseeded-actor:{account}"))
    display_name = "Demo Player"
    trust_root = ssl.PEM_cert_to_DER_cert((scope.root / "keys/ca.crt").read_text())
    grant = {
        "schema": "firemud.run-owned-preseeded-actor-assignment.v4",
        "runId": scope.name,
        "composeProjectName": scope.name,
        "action": "INSTALLED_FIXTURE_PRESEEDED_ACTOR_ASSIGNMENT",
        "trustedGameSessionUriSan": "spiffe://firemud/ns/dev/sa/game-session-service",
        "trustedGameSessionNamespace": "dev",
        "assignmentUuid": assignment,
        "canonicalAccountUuid": account,
        "expectedTarget": target,
        "corePayload": {"actorKind": "PLAYER", "displayName": display_name},
        "intentDigest": _intent_digest(assignment, account, target, display_name),
        "entityServerTrustRootSha256": hashlib.sha256(trust_root).hexdigest(),
    }
    raw = json.dumps(grant, sort_keys=True, separators=(",", ":")).encode("ascii")
    # Ownership changes irrevocably before the capability can authorize any write.
    from kind_entity_actor_cleanup import make_intent

    publish_intent(scope.root / "entity-actor-state-intent.json", make_intent(scope, grant, deadline_seconds))
    path = scope.root / "actor-owner/capability.json"
    with os.fdopen(os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY | os.O_NOFOLLOW, 0o444), "wb") as output:
        output.write(raw)
        output.flush()
        os.fchmod(output.fileno(), 0o444)
        os.fsync(output.fileno())
    return grant


def read_installed_fixture_actor(scope, grant, deadline_seconds):
    assignment, account = grant["assignmentUuid"], grant["canonicalAccountUuid"]
    actor = _read_owner(
        scope, "entity_management_service", """SELECT jsonb_build_object(
            'characterUuid', a.character_uuid, 'runtimeEntityId', p.runtime_entity_id,
            'fixtureOwnerProofDigest', a.fixture_owner_proof_digest)
        FROM entity_management_service.entity_preseeded_actor_assignment_operations a
        JOIN entity_management_service.entity_preseeded_actor_runtime_projections p
          USING (assignment_uuid,character_uuid,intent_digest)
        WHERE a.assignment_uuid = :'assignment'::UUID AND a.account_uuid = :'account'::UUID
          AND a.status = 'ASSIGNED' AND a.intent_digest = :'intent'
          AND a.fixture_owner_proof_digest = p.fixture_owner_proof_digest
          AND p.projection_state = 'CURRENT';""",
        deadline_seconds(8), assignment=assignment, account=account, intent=grant["intentDigest"])
    location = _read_owner(
        scope, "world_management_service", """SELECT jsonb_build_object(
            'operationId', op.operation_id, 'requestDigest', op.request_digest,
            'resultDigest', op.result_digest, 'runtimeRoomId', cl.runtime_room_instance_id)
        FROM world_management_service.character_location cl
        JOIN world_management_service.world_canonical_initial_player_location_operation op
          ON op.operation_id = cl.initial_location_operation_id AND op.world_instance_id = cl.world_instance_id
        WHERE cl.entity_assignment_operation_id = :'assignment'::UUID
          AND cl.canonical_account_id = :'account'::UUID AND cl.character_id = :'character'::UUID
          AND cl.entity_assignment_digest = :'intent' AND op.outcome = 'APPLIED'
          AND cl.runtime_room_instance_id = cl.initial_runtime_room_instance_id;""",
        deadline_seconds(8), assignment=assignment, account=account, intent=grant["intentDigest"],
        character=actor["characterUuid"])
    return {"assignmentUuid": assignment, "actor": actor, "location": location}
