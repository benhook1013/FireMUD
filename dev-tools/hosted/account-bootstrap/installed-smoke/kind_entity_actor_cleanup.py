"""Fence the disposable installed fixture actor writer, retaining its actual rows."""

import hashlib
import json
import os
import stat
import time
from dataclasses import dataclass
from pathlib import Path

from kind_installed_actor_assignment import _read_owner
from kind_native_backing import require, run

ROLE = "entity_fixture_actor_writer"
DB = "entity_management_service"
TABLES = {
    "assignment": "entity_preseeded_actor_assignment_operations",
    "projection": "entity_preseeded_actor_runtime_projections",
    "character": "characters",
    "tenant": "entity_tenant_identities",
    "namespace": "entity_playable_state_namespace_scopes",
}

_IDENT = """
SELECT json_build_object('system', (pg_control_system()).system_identifier::text,
    'database', d.oid::bigint, 'role', r.oid::bigint)
FROM pg_database d, pg_roles r
WHERE d.datname=current_database() AND r.rolname='entity_fixture_actor_writer';
"""


@dataclass(frozen=True)
class _RetainedEntityCleanupScope:
    """Only the original run's private Kubernetes context; never a replacement discovery."""

    root: Path
    name: str
    node: str
    container_id: str
    node_uid: str
    namespace_uid: str

    def require_private_kubeconfig(self):
        kubeconfig = self.root / "kubeconfig"
        info = kubeconfig.lstat()
        require(stat.S_ISREG(info.st_mode) and stat.S_IMODE(info.st_mode) == 0o600
                and info.st_uid == os.geteuid() and kubeconfig.resolve() == kubeconfig,
                "Entity recovery requires the original private kubeconfig")
        return kubeconfig

    def kubectl(self, *args):
        return (
            "kubectl", "--kubeconfig", str(self.require_private_kubeconfig()),
            "--context", f"kind-{self.name}", "--namespace", "dev", *args,
        )


def _retained_cleanup_scope(root, scope_record, intent):
    require(scope_record["directory"] == str(root)
            and intent["fixture"] == scope_record["cluster"]
            and intent["nodeUid"] == scope_record["nodeUid"]
            and intent["namespaceUid"] == scope_record["namespaceUid"],
            "Entity recovery intent differs from the retained fixture")
    scope = _RetainedEntityCleanupScope(
        root, scope_record["cluster"], scope_record["node"], scope_record["containerId"],
        scope_record["nodeUid"], scope_record["namespaceUid"],
    )
    scope.require_private_kubeconfig()
    return scope


def recover_entity_cleanup_scope(root, scope_record, intent, deadline):
    """Reconstruct only an already-authenticated original cleanup target, then observe it."""
    scope = _retained_cleanup_scope(root, scope_record, intent)
    owner = intent.get("owner")
    require(isinstance(owner, dict) and set(owner) == {"postgres", "sql"},
            "Entity recovery lacks its retained PostgreSQL owner identity")
    # The same independent Docker, Kubernetes and PostgreSQL identity read used
    # by fence_entity, including the retained writer role; not a new grant.
    require(_identity(scope, deadline) == owner, "Entity recovery lost its exact installed owner")
    return scope


def observe_exited_postgres(root, scope_record, intent, deadline):
    """Observe that the exact original PostgreSQL process exited, so its proof can never be read.

    Only a positive terminated state of the pinned container counts. An absent, replaced or
    unreadable Pod returns no observation. This never describes the actor rows.
    """
    scope = _retained_cleanup_scope(root, scope_record, intent)
    pinned = intent["owner"]["postgres"]
    pod, container = _read_postgres(scope, deadline)
    terminated = container["state"].get("terminated")
    if (pod["metadata"]["uid"] != pinned["pod"] or container["restartCount"] != 0
            or container["containerID"] != pinned["container"] or not isinstance(terminated, dict)
            or type(terminated.get("exitCode")) is not int):
        return None
    return {"intent": intent, "disposition": "UNVERIFIED_POSTGRES_EXITED", "exitCode": terminated["exitCode"]}


def _read_postgres(scope, deadline):
    from kind_smoke_scope import _cleanup_node
    require(_cleanup_node({"cluster": scope.name, "node": scope.node, "containerId": scope.container_id})
            is not None, "Entity cleanup lost its disposable node")
    def get(*args):
        return json.loads(run(list(scope.kubectl("get", *args, "-o", "json")), timeout=deadline(8)))
    ns = get("namespace", "dev")
    node = get("node", scope.node)
    pod = get("pod", "postgres")
    require(ns["metadata"]["uid"] == scope.namespace_uid
            and node["metadata"]["uid"] == scope.node_uid
            and pod["spec"]["nodeName"] == scope.node
            and pod["metadata"].get("deletionTimestamp") is None,
            "Entity cleanup lost its exact disposable PostgreSQL scope")
    (container,) = pod["status"]["containerStatuses"]
    return pod, container


def _pod_pin(scope, deadline):
    pod, container = _read_postgres(scope, deadline)
    require(pod["status"]["phase"] == "Running",
            "Entity cleanup lost its exact disposable PostgreSQL scope")
    require(container["state"].get("running") is not None and container["restartCount"] == 0,
            "Entity cleanup PostgreSQL container is not the retained process")
    return {"pod": pod["metadata"]["uid"], "container": container["containerID"]}


def _identity(scope, deadline):
    pod = _pod_pin(scope, deadline)
    owner = _read_owner(scope, DB, _IDENT, deadline(8))
    require(pod == _pod_pin(scope, deadline), "Entity cleanup PostgreSQL identity changed")
    return {"postgres": pod, "sql": owner}


def make_intent(scope, grant, deadline):
    return {
        "schema": "firemud.installed-fixture-entity-state/v1",
        "fixture": scope.name,
        "nodeUid": scope.node_uid,
        "namespaceUid": scope.namespace_uid,
        "grant": grant,
        "owner": _identity(scope, deadline),
    }


# All explicit writer grants provisioned by stage_catalog_observers are revoked
# in the same transaction as NOLOGIN. Never alter another principal's ACL.
_FENCE = """
BEGIN;
DO $guard$
BEGIN
  IF NOT EXISTS (SELECT 1 FROM pg_roles WHERE rolname='entity_fixture_actor_writer'
      AND oid=:'role'::oid) OR current_database() <> 'entity_management_service'
      OR (SELECT oid FROM pg_database WHERE datname=current_database()) <> :'database'::oid
      OR (pg_control_system()).system_identifier::text <> :'system' THEN
      RAISE EXCEPTION 'fixture Entity owner role changed';
  END IF;
END $guard$;
ALTER ROLE entity_fixture_actor_writer NOLOGIN;
REVOKE CONNECT ON DATABASE entity_management_service FROM entity_fixture_actor_writer;
REVOKE USAGE ON SCHEMA entity_management_service FROM entity_fixture_actor_writer;
REVOKE SELECT,INSERT ON entity_management_service.entity_preseeded_actor_assignment_operations,
  entity_management_service.entity_playable_state_namespace_scopes,
  entity_management_service.entity_tenant_identities,
  entity_management_service.characters FROM entity_fixture_actor_writer;
REVOKE UPDATE (last_login_at) ON entity_management_service.characters FROM entity_fixture_actor_writer;
REVOKE UPDATE (status,character_uuid,completed_at) ON entity_management_service.entity_preseeded_actor_assignment_operations FROM entity_fixture_actor_writer;
REVOKE UPDATE (playable_state_namespace_id) ON entity_management_service.entity_playable_state_namespace_scopes FROM entity_fixture_actor_writer;
REVOKE UPDATE (entity_tenant_row_id) ON entity_management_service.entity_tenant_identities FROM entity_fixture_actor_writer;
REVOKE INSERT ON entity_management_service.entity_preseeded_actor_runtime_projections FROM entity_fixture_actor_writer;
REVOKE SELECT (assignment_uuid) ON entity_management_service.entity_ordinary_dev_assignment_refusals FROM entity_fixture_actor_writer;
REVOKE USAGE ON SEQUENCE entity_management_service.entity_runtime_entity_id_sequence,
  entity_management_service.characters_id_seq,
  entity_management_service.entity_tenant_identities_entity_tenant_row_id_seq FROM entity_fixture_actor_writer;
COMMIT;
"""

# Effective privileges include PUBLIC, ownership and inherited rights. System
# catalogs are not actor payload; check every non-system schema and its objects.
# PUBLIC may execute functions by default, so only count those in a usable schema.
_EFFECTIVE = """
WITH writer AS (
  SELECT * FROM pg_roles WHERE rolname='entity_fixture_actor_writer'
), schema_access AS (
  SELECT n.oid, n.nspname,
    has_schema_privilege(r.oid,n.oid,'CREATE') AS can_create,
    has_schema_privilege(r.oid,n.oid,'USAGE') AS can_use,
    n.nspname='public' AND n.nspowner<>r.oid
      AND EXISTS (SELECT FROM aclexplode(coalesce(n.nspacl,acldefault('n',n.nspowner))) a
                  WHERE a.grantee=0 AND a.privilege_type='USAGE')
      AND NOT EXISTS (SELECT FROM aclexplode(coalesce(n.nspacl,acldefault('n',n.nspowner))) a
                      WHERE a.grantee=r.oid) AS public_usage_only
  FROM pg_namespace n CROSS JOIN writer r
  WHERE n.nspname NOT IN ('pg_catalog','information_schema') AND left(n.nspname,3) <> 'pg_'
)
SELECT json_build_object(
  'sessions', (SELECT count(*) FROM pg_stat_activity WHERE usesysid=r.oid),
  'publicSchemaUsageViaPublic', EXISTS (
      SELECT FROM schema_access WHERE can_use AND public_usage_only AND NOT can_create),
  'closed', NOT(r.rolcanlogin OR r.rolsuper OR r.rolcreaterole OR r.rolcreatedb OR r.rolreplication
    OR r.rolbypassrls OR r.rolinherit)
    AND NOT EXISTS (SELECT FROM pg_auth_members WHERE member=r.oid)
    AND NOT has_database_privilege(r.oid,current_database(),'CONNECT,CREATE,TEMPORARY')
    AND NOT EXISTS (SELECT FROM schema_access WHERE can_create OR (can_use AND NOT public_usage_only))
    AND NOT EXISTS (SELECT FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
      WHERE n.nspname NOT IN ('pg_catalog','information_schema') AND left(n.nspname,3) <> 'pg_'
      AND CASE WHEN c.relkind='S' THEN has_sequence_privilege(r.oid,c.oid,'USAGE,SELECT,UPDATE')
        WHEN c.relkind IN ('r','p','v','m','f') THEN has_table_privilege(r.oid,c.oid,'SELECT,INSERT,UPDATE,DELETE,TRUNCATE,REFERENCES,TRIGGER,MAINTAIN')
          OR has_any_column_privilege(r.oid,c.oid,'SELECT,INSERT,UPDATE,REFERENCES')
        ELSE false END)
    AND NOT EXISTS (SELECT FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace
      WHERE n.nspname NOT IN ('pg_catalog','information_schema') AND left(n.nspname,3) <> 'pg_'
      AND has_schema_privilege(r.oid,n.oid,'USAGE') AND has_function_privilege(r.oid,p.oid,'EXECUTE')))
FROM writer r;
"""


def _rows_query():
    return "SELECT json_build_object(" + ",".join(
        f"'{key}', (SELECT coalesce(json_agg(to_jsonb(t)), '[]'::json) FROM "
        f"(SELECT * FROM {DB}.{table} LIMIT 2) t)"
        for key, table in TABLES.items()) + ");"


def validate_rows(grant, rows):
    require(set(rows) == set(TABLES) and all(isinstance(v, list) and len(v) <= 1 for v in rows.values()),
            "Entity cleanup found unexpected actor state")
    if not any(rows.values()):
        return "ABSENT"
    require(all(len(v) == 1 for v in rows.values()), "Entity cleanup found incomplete actor state")
    a, p, c, t, n = (rows[key][0] for key in ("assignment", "projection", "character", "tenant", "namespace"))
    target = grant["expectedTarget"]
    expected = {"assignment_uuid": grant["assignmentUuid"], "account_uuid": grant["canonicalAccountUuid"],
                "tenant_uuid": target["canonicalTenantUuid"], "realm_uuid": target["realmUuid"],
                "world_slug": target["worldSlug"], "realm_slug": target["realmSlug"],
                "game_instance_id": target["gameInstanceId"], "catalog_revision": target["catalogRevision"],
                "canonical_version_uuid": target["canonicalVersionUuid"],
                "frozen_policy_digest": target["frozenPolicyDigest"],
                "playable_state_namespace_id": target["playableStateNamespaceUuid"],
                "playable_state_scope": target["playableStateScope"], "intent_digest": grant["intentDigest"]}
    require(all(a.get(k) == v for k, v in expected.items()) and a["status"] == "ASSIGNED"
            and a["publication_evidence_format"] == "RUN_OWNED_FIXTURE",
            "Entity cleanup assignment differs from the retained actor intent")
    require(all(p.get(k) == a[k] for k in ("assignment_uuid", "tenant_uuid", "playable_state_namespace_id",
                                          "game_instance_id", "character_uuid", "intent_digest",
                                          "fixture_owner_proof_digest"))
            and p["projection_state"] == "CURRENT"
            and all(c.get(k) == a[k] for k in ("character_uuid", "account_uuid", "tenant_uuid",
                                               "playable_state_namespace_id", "playable_state_scope"))
            and t["canonical_tenant_uuid"] == a["tenant_uuid"]
            and all(n.get(k) == a[k] for k in ("tenant_uuid", "playable_state_namespace_id", "playable_state_scope")),
            "Entity cleanup companions differ from the retained actor assignment")
    require(isinstance(a["fixture_source_bytes"], str) and a["fixture_source_bytes"].startswith("\\x"),
            "Entity cleanup fixture source bytes are absent")
    source = json.loads(bytes.fromhex(a["fixture_source_bytes"][2:]))
    require(source["fixturePolicySealOperationId"] == target["fixturePolicySeal"]["operationUuid"]
            and source["fixturePolicySealEvidenceDigest"] == target["fixturePolicySeal"]["evidenceDigest"]
            and source["requestUuid"] == grant["assignmentUuid"]
            and source["canonicalAccountUuid"] == grant["canonicalAccountUuid"]
            and source["canonicalTenantUuid"] == target["canonicalTenantUuid"]
            and source["canonicalGameInstanceUuid"] == target["gameInstanceId"]
            and source["playableStateNamespaceUuid"] == target["playableStateNamespaceUuid"],
            "Entity cleanup fixture source differs from retained exact authorization")
    return "RETAINED_FENCED_ACTOR"


def fence_entity(scope, intent, deadline):
    require(intent["schema"] == "firemud.installed-fixture-entity-state/v1"
            and intent["fixture"] == scope.name and intent["nodeUid"] == scope.node_uid
            and intent["namespaceUid"] == scope.namespace_uid and _identity(scope, deadline) == intent["owner"],
            "Entity cleanup intent differs from the actual installed owner")
    command = list(scope.kubectl("exec", "-i", "postgres", "--", "psql", "-qAXt",
                                 "-U", "postgres", "-d", DB, "-v", "ON_ERROR_STOP=1"))
    # SQL variables are not expanded inside dollar-quoted blocks; the exact
    # retained integer OID is validated before rendering the guard.
    role = intent["owner"]["sql"]["role"]
    require(type(role) is int and 0 < role < 2**32, "Invalid retained Entity writer identity")
    db = intent["owner"]["sql"]["database"]
    system = intent["owner"]["sql"]["system"]
    require(type(db) is int and 0 < db < 2**32 and isinstance(system, str) and system.isascii()
            and system.isdecimal() and 0 < int(system) < 2**64, "Invalid retained Entity database identity")
    run(command, _FENCE.replace(":'role'", str(role)).replace(":'database'", str(db))
        .replace(":'system'", "'" + system + "'"), timeout=deadline(8))
    while True:
        observed = _read_owner(scope, DB, _EFFECTIVE, deadline(8))
        require(observed["closed"] is True and type(observed["publicSchemaUsageViaPublic"]) is bool,
                "Entity cleanup writer still has effective privileges")
        if observed["sessions"] == 0:
            break
        time.sleep(min(0.1, deadline(1)))
    # One independent repeatable-read, read-only snapshot after the fence.
    raw = run(command, "BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY;\nSET LOCAL TIME ZONE 'UTC';\n"
              + _rows_query() + "\nCOMMIT;", timeout=deadline(8)).strip()
    rows = json.loads(raw)
    disposition = validate_rows(intent["grant"], rows)
    require(_identity(scope, deadline) == intent["owner"]
            and _read_owner(scope, DB, _EFFECTIVE, deadline(8)) == observed,
            "Entity cleanup owner or fence changed after readback")
    return {"intent": intent, "disposition": disposition,
            "publicSchemaUsageViaPublic": observed["publicSchemaUsageViaPublic"],
            "rowDigest": "sha256:" + hashlib.sha256(json.dumps(rows, sort_keys=True,
                                                                separators=(",", ":")).encode()).hexdigest()}
