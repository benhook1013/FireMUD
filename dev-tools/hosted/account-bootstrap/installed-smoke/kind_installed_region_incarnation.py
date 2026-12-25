"""Read the observable inputs to installed first-region incarnation qualification."""

import json
import re
import subprocess
from dataclasses import dataclass
from functools import partial
from hashlib import sha256
from uuid import UUID

from kind_installed_actor_assignment import _read_owner, read_installed_fixture_actor
from kind_installed_issuer_hold import IssuerDeploymentObservation
from kind_live_coordination_owner import read_installed_issuer_deployment
from kind_native_backing import require
from kind_serial_hold import parallel_current_reads
from kind_smoke_legacy_migration import verify_runtime_migration
from kind_smoke_scope import RetainedPod

_GAME_SESSION_SOURCE = """
SELECT jsonb_build_object(
    'tenantKey', a.game_session_tenant_id, 'instanceKey', a.game_instance_id,
    'activeWorldEpoch', a.active_lifecycle_epoch, 'pointerVersion', a.pointer_version,
    'holdId', a.hold_id, 'holdFence', a.hold_fence, 'holdBindingDigest', a.hold_binding_digest,
    'requestDigest', a.request_digest,
    'ownerProofDigest', a.commit_proof_digest, 'auditEventId', a.audit_event_id)
FROM game_session_service.game_session_canonical_initial_admission_attempt a
JOIN game_session_service.game_session_canonical_realm_catalog c USING (target_namespace, realm_id)
JOIN game_session_service.gameplay_admission_pointer p ON p.id = a.pointer_id
WHERE a.target_namespace = 'dev' AND a.status = 'COMMITTED'
    AND a.initial_admission_request_id = :'request' AND a.canonical_tenant_id = :'tenant'::uuid
    AND a.realm_id = :'realm'::uuid AND a.world_slug = :'world' AND c.realm_slug = :'realm_slug'
    AND a.canonical_game_instance_id = :'instance'::uuid AND a.canonical_version_id = :'version'::uuid
    AND a.playable_state_namespace_id = :'state_namespace'::uuid AND a.playable_state_scope = 'SHARED'
    AND c.canonical_tenant_id = a.canonical_tenant_id AND c.world_slug = a.world_slug
    AND c.playable_state_namespace_id = a.playable_state_namespace_id AND c.state_scope = 'SHARED'
    AND c.visible AND c.public_production AND c.character_creation_policy = 'PRESEEDED_ONLY'
    AND c.catalog_revision = a.expected_catalog_revision AND c.catalog_revision = :'catalog'::bigint
    AND c.fixture_policy_seal_operation_id = :'seal'::uuid AND c.fixture_policy_seal_evidence_digest = :'seal_digest'
    AND p.pointer_version = a.pointer_version AND p.tenant_id = a.game_session_tenant_id
    AND p.game_instance_id = a.game_instance_id AND p.canonical_game_instance_id = a.canonical_game_instance_id
    AND p.canonical_version_id = a.canonical_version_id AND p.runtime_version_id = a.runtime_version_id
    AND p.admission_state = 'OPEN' AND p.visible AND p.public_production_realm AND p.state_scope = 'SHARED'
    AND p.character_creation_policy = 'PRESEEDED_ONLY'
    AND p.initial_admission_request_id = a.initial_admission_request_id
    AND p.initial_admission_request_digest = a.request_digest
    AND p.initial_admission_active_epoch = a.active_lifecycle_epoch
    AND p.initial_admission_hold_id = a.hold_id AND p.initial_admission_hold_fence = a.hold_fence
    AND p.initial_admission_hold_binding_digest = a.hold_binding_digest;
"""

_WORLD_REGION = """
SELECT jsonb_build_object(
    'characterId', cl.character_id, 'placementOperationId', op.operation_id,
    'placementRequestDigest', op.request_digest, 'placementResultDigest', op.result_digest,
    'canonicalRegionId', ri.canonical_region_instance_id, 'operationalRegionId', ri.operational_region_id,
    'worldInstanceKey', w.id, 'runtimeRoomKey', r.room_instance_row_id, 'lifecycleRowVersion', w.row_version)
FROM world_management_service.character_location cl
JOIN world_management_service.world_canonical_initial_player_location_operation op
    ON op.operation_id = cl.initial_location_operation_id AND op.world_instance_id = cl.world_instance_id
    AND op.canonical_tenant_id = cl.canonical_tenant_id
    AND op.canonical_game_instance_id = cl.canonical_game_instance_id
    AND op.playable_state_namespace_id = cl.playable_state_namespace_id
JOIN world_management_service.world_canonical_instance_association a
    ON a.world_instance_id = cl.world_instance_id AND a.canonical_game_instance_id = cl.canonical_game_instance_id
JOIN world_management_service.world_instance w ON w.id = a.world_instance_id
JOIN world_management_service.world_run_owned_fixture_activation ac ON ac.world_instance_id = w.id
JOIN world_management_service.initial_admission_bind_hold h ON h.hold_id = cl.initial_admission_hold_id
JOIN world_management_service.room_instance r
    ON r.room_instance_row_id = cl.runtime_room_instance_id
JOIN world_management_service.region_instance ri ON ri.id = r.region_instance_id AND ri.world_instance_id = w.id
WHERE cl.canonical_tenant_id = :'tenant'::uuid AND cl.canonical_game_instance_id = :'instance'::uuid
    AND cl.playable_state_namespace_id = :'state_namespace'::uuid AND cl.playable_state_scope = 'SHARED'
    AND cl.canonical_version_id = :'version'::uuid AND cl.realm_id = :'realm'::uuid AND cl.world_slug = :'world'
    AND cl.canonical_account_id = :'account'::uuid AND cl.character_id = :'character'::uuid
    AND cl.entity_assignment_operation_id = :'assignment'::uuid AND cl.entity_assignment_digest = :'intent'
    AND cl.initial_location_operation_id = :'placement'::uuid AND op.outcome = 'APPLIED'
    AND cl.initial_location_request_digest = op.request_digest AND op.result_digest = :'placement_result'
    AND cl.initial_runtime_room_instance_id = cl.runtime_room_instance_id
    AND cl.initial_admission_request_id = :'request' AND cl.initial_admission_request_digest = :'request_digest'
    AND cl.initial_admission_hold_id = :'hold'::uuid AND cl.initial_admission_hold_fence = :'hold_fence'::uuid
    AND cl.initial_admission_owner_proof_digest = substring(:'owner_proof' from 8)
    AND cl.pointer_audit_id = :'audit' AND cl.pointer_version = :'pointer'::bigint
    AND cl.active_lifecycle_epoch = :'epoch'::bigint AND w.lifecycle_epoch = cl.active_lifecycle_epoch
    AND cl.catalog_revision = :'catalog'::bigint
    AND h.status = 'COMMITTED' AND h.hold_fence = cl.initial_admission_hold_fence
    AND h.initial_admission_request_id = cl.initial_admission_request_id
    AND h.request_digest = cl.initial_admission_request_digest
    AND h.hold_binding_digest = :'hold_digest'
    AND h.canonical_owner_proof_digest = 'sha256:' || encode(sha256(h.canonical_owner_proof_bytes), 'hex')
    AND h.owner_proof_digest = cl.initial_admission_owner_proof_digest
    AND h.owner_pointer_audit_id = cl.pointer_audit_id AND h.owner_pointer_version = cl.pointer_version
    AND a.schema_version = 3 AND a.canonical_authority_kind = 'RUN_OWNED_FIXTURE'
    AND a.canonical_tenant_id = cl.canonical_tenant_id AND a.canonical_realm_id = cl.realm_id
    AND a.canonical_version_id = cl.canonical_version_id AND a.playable_state_namespace_id = cl.playable_state_namespace_id
    AND a.canonical_target_namespace = 'dev' AND a.catalog_revision = cl.catalog_revision
    AND a.control_plane_request_id = :'seal' AND a.fixture_provenance_digest = :'seal_digest'
    AND w.canonical_authority_kind = 'RUN_OWNED_FIXTURE' AND w.status = 'ACTIVE'
    AND w.canonical_game_instance_id = cl.canonical_game_instance_id
    AND w.tenant_id = a.local_tenant_key AND w.game_instance_id = a.private_game_instance_key
    AND r.tenant_id = w.tenant_id AND r.game_instance_id = w.game_instance_id
    AND ri.tenant_id = w.tenant_id AND ri.game_instance_id = w.game_instance_id
    AND ac.canonical_game_instance_id = w.canonical_game_instance_id
    AND ac.fixture_binding_sha256 = w.run_owned_fixture_binding_sha256
    AND ac.result_lifecycle_epoch = w.lifecycle_epoch AND ac.result_row_version = w.row_version
    AND ri.operational_region_id <> ri.canonical_region_instance_id
    AND ri.operational_region_id = :'region'::uuid
    AND convert_from(op.request_bytes, 'UTF8')::jsonb->'fixtureInitialRoom' = jsonb_build_object(
        'worldInstanceId', w.id::text, 'roomTemplateId', cl.initial_room_template_id::text,
        'roomRowId', r.id::text, 'runtimeRoomInstanceId', r.room_instance_row_id::text,
        'canonicalRegionId', ri.canonical_region_instance_id::text, 'operationalRegionId', ri.operational_region_id::text);
"""

# Scope these legacy families to the entire private instance. An unqualified region field must
# not hide older command or effect lineage. This first-region observation refuses any such history.
_DURABLE_WORK = """
WITH instance_batches AS (
    SELECT tick_batch_id FROM game_session_service.tick_batch
    WHERE tenant_id = :'tenant_key'::bigint AND game_instance_id = :'instance_key'::bigint
)
SELECT jsonb_build_object(
    'commands', EXISTS (
        SELECT FROM game_session_service.gameplay_command
        WHERE tenant_id = :'tenant_key'::bigint AND game_instance_id = :'instance_key'::bigint),
    'batches', EXISTS (SELECT FROM instance_batches),
    'effects', EXISTS (
        SELECT FROM game_session_service.tick_effect e JOIN instance_batches b USING (tick_batch_id)),
    'remoteCommands', EXISTS (
        SELECT FROM game_session_service.remote_command_coordinator
        WHERE tenant_id = :'tenant_key'::bigint
            AND :'instance_key'::bigint IN (origin_game_instance_id, target_game_instance_id)),
    'remoteFollowups', EXISTS (
        SELECT FROM game_session_service.remote_followup
        WHERE tenant_id = :'tenant_key'::bigint
            AND :'instance_key'::bigint IN (origin_game_instance_id, target_game_instance_id)),
    'remoteResults', EXISTS (
        SELECT FROM game_session_service.remote_followup_result
        WHERE tenant_id = :'tenant_key'::bigint
            AND :'instance_key'::bigint IN (origin_game_instance_id, target_game_instance_id)),
    'legacyRegionStatus', EXISTS (
        SELECT FROM game_session_service.runtime_region_status
        WHERE tenant_id = :'tenant_key'::bigint AND game_instance_id = :'instance_key'::bigint),
    'pausedCanonicalRegion', EXISTS (
        SELECT FROM game_session_service.game_session_region_runtime_status
        WHERE tenant_id = :'tenant'::uuid AND game_instance_id = :'instance'::uuid
            AND region_id = :'region'::uuid AND paused),
    'frozenRegionTransfer', EXISTS (
        SELECT FROM game_session_service.game_session_region_owner_transfer
        WHERE tenant_id = :'tenant'::uuid AND game_instance_id = :'instance'::uuid
            AND region_id = :'region'::uuid AND state = 'FROZEN'));
"""


@dataclass(frozen=True)
class RegionObservation:
    """Native facts only. Recovery, non-reset policy and volatile-work qualification are separate."""

    tenant_id: str
    game_instance_id: str
    region_id: str
    tenant_region_tag: str
    game_session_source: tuple
    world_region: tuple
    durable_work: tuple
    postgres_genesis: tuple
    coordination_key_types: tuple[tuple[str, str], ...]
    cache_process: str
    cache_key_types: tuple[tuple[str, str], ...]
    coordination: IssuerDeploymentObservation
    redis_recovery_exclusion: tuple


def _uuid(value):
    parsed = UUID(value)
    require(parsed.int and str(parsed) == value, "Region observation requires a canonical nonnil UUID")
    return parsed


def _legacy_tick_keys(tenant_key, instance_key):
    require(
        all(type(key) is int and 0 < key <= 2**63 - 1 for key in (tenant_key, instance_key)),
        "Legacy work inventory needs exact positive local identifiers",
    )
    for role in ("queue", "pending", "command-index", "command-index-ready", "mutation-lock", "lock"):
        key = f"gamesession:tick:{role}:{tenant_key}:{instance_key}".encode("ascii")
        # The default RedisTemplate uses JDK String serialization; both locks use StringRedisTemplate.
        wire = key if role in ("lock", "mutation-lock") else b"\xac\xed\x00\x05\x74" + len(key).to_bytes(2, "big") + key
        yield role, wire


def _read_cache_work(scope, retained_cache, deadline_seconds, tenant_key, instance_key):
    require(
        retained_cache.name == "redis-cache"
        and retained_cache == RetainedPod.read(scope, "redis-cache", cap_timeout=deadline_seconds),
        "Legacy work inventory lost the exact installed cache",
    )

    def redis_cli(*arguments, input_bytes=None):
        command = scope.kubectl(
            "exec", "-i", "pod/redis-cache", "-c", "redis-cache", "--",
            "redis-cli", "-e", "--raw", "-h", "127.0.0.1", "-n", "0", *arguments,
        )
        result = subprocess.run(
            command, input=input_bytes or b"", capture_output=True, check=False, timeout=deadline_seconds(5),
        )
        deadline_seconds(5)
        require(not result.returncode and len(result.stdout) <= 4096, "Installed cache observation failed")
        return result.stdout

    def process_id():
        matches = re.findall(rb"(?m)^run_id:([0-9a-f]{40})\r?$", redis_cli("INFO", "SERVER"))
        require(len(matches) == 1, "Installed cache did not identify its process")
        return matches[0].decode("ascii")

    process = process_id()

    def read_type(key):
        observed = redis_cli("-x", "TYPE", input_bytes=key).strip()
        require(
            observed in (b"none", b"list", b"hash", b"string", b"set", b"zset", b"stream"),
            "Installed cache returned an invalid key type",
        )
        return observed.decode("ascii")

    types = parallel_current_reads(**{
        role: partial(read_type, key) for role, key in _legacy_tick_keys(tenant_key, instance_key)
    })
    require(
        process_id() == process
        and retained_cache == RetainedPod.read(scope, "redis-cache", cap_timeout=deadline_seconds),
        "Installed cache process changed during the legacy work read",
    )
    return process, tuple(types.items())


def _region_registry(resources):
    content = {}
    for script_name in (
        "region-lease-acquire", "region-lease-acquire-bounded", "region-lease-read",
        "region-lease-renew", "region-timeline-initialize", "region-session-binding-bridge",
        "original-new-final-admission",
    ):
        name = f"game-session-{script_name}"
        descriptor = (resources / "redis/scripts" / (name + ".json")).read_bytes()
        fields = json.loads(descriptor)
        path = f"redis/lua/{name}.lua"
        script = sha256((resources / path).read_bytes()).hexdigest()
        require(
            fields["resourcePath"] == path and fields["sha256"] == script
            and fields["owner"] == "game-session-service" and fields["role"] == "COORDINATION"
            and fields["principal"] == "gamesession_coord_app",
            "Installed region script registry differs from the packaged source",
        )
        content[name] = [sha256(descriptor).hexdigest(), script]
    encoded = json.dumps(content, sort_keys=True, separators=(",", ":")).encode("ascii")
    return "sha256:" + sha256(encoded).hexdigest()


def _read_migration_genesis(scope, backing, retained_redis, deadline_seconds):
    installed = json.loads((scope.root / "postgres-installation-receipt.json").read_bytes())
    migration = installed["gameSessionMigration"]
    require(
        installed["nodeUid"] == scope.node_uid and installed["namespaceUid"] == scope.namespace_uid
        and migration["legacyDisposition"] == "VERIFIED"
        and migration["redisRunId"] == retained_redis.primary_run_id
        and type(migration["fenceChecks"]) is int and migration["fenceChecks"] > 0,
        "Installed region lacks a fenced first-migration lineage",
    )
    postgres = backing.check_pod("postgres", installed["podUid"], installed["image"])
    [current] = postgres["status"]["containerStatuses"]
    pv = backing.get("pv", installed["volumeName"])
    claim = backing.get("pvc", pv["spec"]["claimRef"]["name"])
    require(
        pv["metadata"]["uid"] == installed["pvUid"] == migration["postgresStorageUid"]
        and not pv["metadata"].get("deletionTimestamp")
        and pv["spec"]["local"]["path"] == installed["nodePath"]
        and pv["spec"]["claimRef"]["namespace"] == "dev"
        and pv["spec"]["claimRef"]["uid"] == claim["metadata"]["uid"] == installed["claimUid"]
        and not claim["metadata"].get("deletionTimestamp")
        and claim["spec"]["volumeName"] == installed["volumeName"]
        and any(
            volume.get("persistentVolumeClaim", {}).get("claimName") == claim["metadata"]["name"]
            for volume in postgres["spec"]["volumes"]
        ),
        "Installed PostgreSQL migrated storage is no longer bound",
    )
    verify_runtime_migration(backing.kube, migration, installed)
    in_recovery = _read_owner(
        scope, "game_session_service", "SELECT to_json(pg_is_in_recovery());", deadline_seconds(5),
    )
    require(in_recovery is False, "Installed PostgreSQL owner is in recovery")
    return (
        installed["podUid"], current["containerID"], installed["pvUid"], installed["claimUid"],
        migration["postgresSystemIdentifier"], migration["postgresDatabaseOid"], migration["redisRunId"],
    )


def read_installed_region_observation(
    scope, backing, coordination_owner, actor_intent, requested_scope, *,
    retained_cache: RetainedPod, repo, require_custody, deadline_seconds,
):
    """Read one exact joined fixture region while the existing host custody remains held."""
    tenant, game, region = (_uuid(requested_scope[name]) for name in ("tenantId", "gameInstanceId", "regionId"))
    tag = f"r1-{tenant.hex}-{game.hex}-{region.hex}"
    target = actor_intent["expectedTarget"]
    seal = target["fixturePolicySeal"]
    operation = str(_uuid(seal["operationUuid"]))
    coord_scope = coordination_owner.protection.scope
    require(
        set(requested_scope) == {"tenantId", "gameInstanceId", "regionId", "tenantRegionTag"}
        and requested_scope["tenantRegionTag"] == tag
        and target["canonicalTenantUuid"] == str(tenant) and target["gameInstanceId"] == str(game)
        and actor_intent["runId"] == actor_intent["composeProjectName"] == scope.name == backing.cluster
        and actor_intent["trustedGameSessionNamespace"] == "dev"
        and coord_scope.run_id == scope.name and coord_scope.namespace == "dev"
        and str(coord_scope.namespace_uid) == scope.namespace_uid == backing.namespace_uid
        and str(coord_scope.cluster_uid) == backing.cluster_uid
        and coordination_owner.node_uid == scope.node_uid == backing.node_uid
        and coordination_owner.read_installed_region_custody is not None,
        "Region observation differs from the held installed scope",
    )
    selector = {
        "tenant": str(tenant), "instance": str(game), "region": str(region),
        "realm": target["realmUuid"], "world": target["worldSlug"], "realm_slug": target["realmSlug"],
        "state_namespace": target["playableStateNamespaceUuid"], "version": target["canonicalVersionUuid"],
        "catalog": target["catalogRevision"], "request": f"run-owned-fixture-{operation}",
        "seal": operation, "seal_digest": seal["evidenceDigest"],
    }

    def read_scope():
        require_custody()
        sources = parallel_current_reads(
            route=lambda: _read_owner(
                scope, "game_session_service", _GAME_SESSION_SOURCE, deadline_seconds(8), **selector,
            ),
            actor=lambda: read_installed_fixture_actor(scope, actor_intent, deadline_seconds),
        )
        route, actor = sources["route"], sources["actor"]
        location = actor["location"]
        world = _read_owner(
            scope, "world_management_service", _WORLD_REGION, deadline_seconds(8), **selector,
            account=actor_intent["canonicalAccountUuid"], assignment=actor["assignmentUuid"],
            character=actor["actor"]["characterUuid"], intent=actor_intent["intentDigest"],
            placement=location["operationId"], placement_result=location["resultDigest"],
            hold=route["holdId"], hold_fence=route["holdFence"],
            hold_digest=route["holdBindingDigest"], owner_proof=route["ownerProofDigest"],
            epoch=route["activeWorldEpoch"], request_digest=route["requestDigest"],
            pointer=route["pointerVersion"], audit=route["auditEventId"],
        )
        require(
            str(_uuid(world["canonicalRegionId"])) != str(region)
            and world["operationalRegionId"] == str(region)
            and world["placementRequestDigest"] == location["requestDigest"]
            and world["runtimeRoomKey"] == location["runtimeRoomId"],
            "Current World topology differs from the placed actor",
        )
        work = _read_owner(
            scope, "game_session_service", _DURABLE_WORK, deadline_seconds(8),
            tenant_key=route["tenantKey"], instance_key=route["instanceKey"],
            tenant=str(tenant), instance=str(game), region=str(region),
        )
        require(all(present is False for present in work.values()), "Installed runtime has prior durable work")
        require_custody()
        return route, world, work, actor["actor"]["runtimeEntityId"]

    backing.check_scope()
    before = read_scope()
    resources = repo / "services/game-session-service/src/main/resources"
    registry = _region_registry(resources)
    coordination = read_installed_issuer_deployment(backing, coordination_owner, registry)
    route, world, work, runtime_entity_id = before
    postgres_genesis = _read_migration_genesis(
        scope, backing, coordination_owner.retained_aof, deadline_seconds,
    )
    require_custody()
    key_types, recovery = coordination_owner.read_installed_region_custody(
        (tenant, game, region), runtime_entity_id,
    )
    cache_process, cache_types = _read_cache_work(
        scope, retained_cache, deadline_seconds, route["tenantKey"], route["instanceKey"],
    )
    require_custody()
    require(coordination == read_installed_issuer_deployment(backing, coordination_owner, registry),
            "Installed Coordination deployment changed during scoped Redis work readback")
    require(before == read_scope(), "Installed region owner facts changed during Coordination readback")
    require(
        postgres_genesis == _read_migration_genesis(scope, backing, coordination_owner.retained_aof, deadline_seconds),
        "Installed migration lineage changed during scoped work readback",
    )
    backing.check_scope()
    return RegionObservation(
        str(tenant), str(game), str(region), tag, tuple(sorted(route.items())),
        tuple(sorted(world.items())), tuple(sorted(work.items())), postgres_genesis, key_types,
        cache_process, cache_types, coordination, recovery,
    )
