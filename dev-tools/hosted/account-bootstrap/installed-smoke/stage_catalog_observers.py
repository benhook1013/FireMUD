"""Install all three native catalog-only observers with their scoped SQL grants."""

import json
import re
import secrets
import subprocess
import sys
from uuid import UUID, uuid4

from native_catalog_support import (
    commands,
    create,
    get,
    postgres_pod,
    read_json,
    require,
    run,
    runtime_ref,
    save_receipt,
)


def stage_catalog_observers(repo, root, head):
    sys.path.insert(0, str(repo / "dev-tools/hosted/account-bootstrap"))
    try:
        from kind_fixed_demo_observers import FixedDemoObserverInput, stage_fixed_demo_observers
    finally:
        sys.path.pop(0)
    scope, kube, ctr = commands(root)
    node = scope["node"]
    cluster = scope["cluster"]
    backing = read_json(root / "postgres-installation-receipt.json")
    verified = read_json(root / "observer-migrations-receipt.json")
    require(
        verified["fresh"] and verified["postgresPodUid"] == backing["podUid"],
        "Observer migrations receipt differs from the installed Postgres pod",
    )
    postgres_pod(kube, backing)
    request_file = root / "catalog-request"
    if not request_file.exists():
        request_file.write_text(str(uuid4()) + "\n")
    request = UUID(request_file.read_text().strip())
    owners = {
        "automation": (
            "automation-scripting-service",
            "automationscripting",
            "Automation",
            "automation_scripting_service",
        ),
        "social": ("social-groups-service", "socialgroups", "Social", "social_groups_service"),
        "entity": ("entity-management-service", "entitymanagement", "Entity", "entity_management_service"),
    }
    pinned_images = {service: runtime_ref(root, ctr, service, head) for service, _, _, _ in owners.values()}
    pods = {}
    services = {}
    inputs = {}
    receipts = {}
    keys = root / "keys"

    def psql(db, sql):
        cmd = kube + [
            "exec",
            "-i",
            "postgres",
            "--",
            "psql",
            "-XqAt",
            "-U",
            "postgres",
            "-d",
            db,
            "-v",
            "ON_ERROR_STOP=1",
        ]
        result = subprocess.run(cmd, input=sql, text=True, capture_output=True, timeout=20, check=False)
        if result.returncode:
            raise RuntimeError(f"{db} PostgreSQL rejected the scoped owner operation")
        return result.stdout.strip()

    for label, (service, package, entry, db) in owners.items():
        folder = root / label
        folder.mkdir(mode=0o700, exist_ok=True)
        require(service in verified["ownerMigrations"], f"{service} owner migration receipt is missing")
        file = (
            repo
            / "services"
            / service
            / f"src/main/java/net/firedevops/firemud/{package}/runtimecatalog/FixedDemo{entry}SqlCoverage.java"
        )
        roster_block = file.read_text().split("private static final List<String> RELATIONS", 1)[1].split(");", 1)[0]
        roster = sorted(re.findall(r'"([a-z][a-z0-9_]*)"', roster_block))
        require(bool(roster) and len(set(roster)) == len(roster), f"{service} SQL coverage roster is invalid")
        role = f"{label}_fixed_demo_catalog"
        password = secrets.token_hex(24)
        snapshot = f"{label}_runtime_family_catalog_snapshot"
        tables = [*roster, f"{label}_runtime_family_classification", f"{label}_runtime_family_catalog_epoch", snapshot]
        gap_grant = (
            f"GRANT SELECT (gap_id, disposition, owner_consequence) ON {db}.automation_runtime_catalog_non_sql_gap TO {role};"
            if label == "automation"
            else ""
        )
        assignment_receipt_columns = (
            "assignment_uuid,intent_digest,account_uuid,account_uuid_provenance,"
            "account_identity_schema_version,account_identity_target_namespace,source_account_row_id,eligibility,"
            "eligibility_evaluated_at,membership_authority_generation,eligibility_evidence_digest,"
            "account_authority_snapshot_digest,account_purpose,account_currentness,published_owner_proof_digest,"
            "published_release_bundle_ref,tenant_uuid,realm_uuid,world_slug,realm_slug,game_instance_id,"
            "catalog_revision,canonical_version_uuid,publication_evidence_format,frozen_policy_digest,"
            "playable_state_namespace_id,playable_state_scope,entry_policy,actor_kind,status,character_uuid,"
            "display_name,completed_at"
        )
        receipt_grant = (
            f"GRANT SELECT ({assignment_receipt_columns}) ON {db}.entity_preseeded_actor_assignment_operations TO {role};"
            if label == "entity"
            else ""
        )
        postgres_pod(kube, backing)
        psql(
            db,
            f"""BEGIN;
        REVOKE CONNECT,TEMPORARY ON DATABASE {db} FROM PUBLIC;
        ALTER ROLE {db} NOLOGIN;
        CREATE ROLE {role} LOGIN PASSWORD '{password}' NOSUPERUSER NOCREATEROLE NOCREATEDB NOINHERIT NOREPLICATION NOBYPASSRLS;
        GRANT CONNECT ON DATABASE {db} TO {role};
        GRANT USAGE ON SCHEMA {db} TO {role};
        GRANT SELECT ON {",".join(f"{db}.{name}" for name in dict.fromkeys(tables))} TO {role};
        GRANT SELECT (installed_rank,version,type,script,checksum,success) ON {db}.flyway_schema_history_{db} TO {role};
        {gap_grant}
        {receipt_grant}
        GRANT INSERT ON {db}.{snapshot} TO {role};
        COMMIT;""",
        )
        identity = json.loads(
            psql(
                db,
                f"""SELECT json_build_object('database',d.datname,'databaseId',d.oid::bigint,
           'schemaId',n.oid::bigint,'schemaOwnerId',n.nspowner::bigint,'loginId',r.oid::bigint)
           FROM pg_database d,pg_namespace n,pg_roles r
           WHERE d.datname=current_database() AND n.nspname='{db}' AND r.rolname='{role}';""",
            )
        )
        params = ",".join(repr(name) for name in roster)
        relations = json.loads(
            psql(
                db,
                f"""SELECT json_object_agg(c.relname,c.oid::bigint ORDER BY c.relname)
           FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname='{db}' AND c.relname IN ({params});""",
            )
        )
        require(sorted(relations) == roster, f"{service} observed relation identities differ from its roster")
        effective = psql(
            db,
            f"""SELECT n.nspname||'.'||c.relname FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace
           WHERE c.oid<>'pg_catalog.pg_settings'::regclass AND c.relkind IN ('r','p','v','f','m')
           AND (has_table_privilege('{role}',c.oid,'INSERT,UPDATE,DELETE,TRUNCATE,TRIGGER,REFERENCES')
                OR has_any_column_privilege('{role}',c.oid,'INSERT,UPDATE,REFERENCES')) ORDER BY 1;""",
        )
        require(effective == db + "." + snapshot, f"{service} observer has an unexpected write privilege")
        require(
            psql(
                db,
                f"""SELECT NOT has_database_privilege('{role}',current_database(),'CREATE,TEMPORARY')
            AND NOT has_parameter_privilege('{role}','session_replication_role','SET')
            AND NOT EXISTS (SELECT FROM pg_namespace WHERE has_schema_privilege('{role}',oid,'CREATE'));""",
            )
            == "t",
            f"{service} observer has unexpected database or schema authority",
        )
        require(
            psql(
                db,
                "SELECT rolname FROM pg_roles WHERE rolcanlogin AND NOT rolsuper "
                "AND has_database_privilege(oid,current_database(),'CONNECT');",
            )
            == role,
            f"{service} database retains an unexpected owner login",
        )
        body = {
            "schema": "firemud-fixed-demo-catalog-observer/v1",
            "runId": cluster,
            "workload": service,
            "namespace": "dev",
            "catalogRequestId": str(request),
            "sqlSchema": db,
            "login": role,
            "relationIds": relations,
            **identity,
        }
        raw = json.dumps(body, sort_keys=True, separators=(",", ":")).encode()
        (folder / "installation.json").write_bytes(raw)
        inputs[service] = FixedDemoObserverInput(
            raw,
            {
                "ca.crt": (keys / "ca.crt").read_text(),
                "client.crt": (keys / f"{service}.crt").read_text(),
                "client.key": (keys / f"{service}.key").read_text(),
                "password": password,
            },
        )
        image = pinned_images[service]
        metadata = {"name": service, "namespace": "dev", "labels": {"firemud.dev/workload": service}}
        pods[service] = {
            "apiVersion": "v1",
            "kind": "Pod",
            "metadata": metadata,
            "spec": {
                "nodeName": node,
                "restartPolicy": "Never",
                "automountServiceAccountToken": False,
                "enableServiceLinks": False,
                "containers": [
                    {
                        "name": service,
                        "image": image,
                        "imagePullPolicy": "Never",
                        "ports": [{"name": "grpc", "protocol": "TCP", "containerPort": 6565}],
                        "securityContext": {"runAsUser": 10001, "runAsGroup": 10001},
                    }
                ],
            },
        }
        services[service] = {
            "apiVersion": "v1",
            "kind": "Service",
            "metadata": metadata,
            "spec": {"selector": metadata["labels"], "ports": [{"name": "grpc", "port": 6565, "targetPort": "grpc"}]},
        }
        receipts[service] = {"readOnlyRuntimeRoles": True, "soleWrite": effective, "pinnedRelations": len(relations)}
    stage = stage_fixed_demo_observers(pods, services, inputs, node, request, include_entity=True)
    objects = [*stage, *services.values(), *pods.values()]

    create(kube, objects, root / "authored-observer-stage.yaml")
    run(kube + ["wait", "--for=condition=Ready", *[f"pod/{name}" for name in pods], "--timeout=85s"], timeout=95)
    postgres_pod(kube, backing)
    for service in pods:
        pod = get(kube, "pod", service)
        require(
            pod["spec"]["nodeName"] == node
            and [container["image"] for container in pod["spec"]["containers"]] == [pinned_images[service]],
            f"{service} installed observer does not match its retained OCI runtime",
        )
        runtime_ref(root, ctr, service, head)
    return save_receipt(
        root,
        "catalog-observer-receipt.json",
        {
            "runId": cluster,
            "catalogRequestId": str(request),
            "owners": receipts,
            "ready": True,
        },
    )
