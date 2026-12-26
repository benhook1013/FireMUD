"""Install all three native catalog-only observers with their scoped SQL grants."""

import hashlib
import json
import os
import re
import secrets
import ssl
import subprocess
import sys
from uuid import UUID, uuid4

from kind_smoke_scope import ACTOR_OWNER_PATH, ENTITY_WRITER_PATH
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

_ACTOR_WRITER_ROLE = "entity_fixture_actor_writer"
_ENTITY_SCHEMA = "entity_management_service"


def provision_entity_actor_writer(psql, directory):
    password = secrets.token_hex(32)
    role = _ACTOR_WRITER_ROLE
    db = _ENTITY_SCHEMA
    assignment = f"{db}.entity_preseeded_actor_assignment_operations"
    namespace = f"{db}.entity_playable_state_namespace_scopes"
    tenant = f"{db}.entity_tenant_identities"
    characters = f"{db}.characters"
    # PostgreSQL needs one column UPDATE privilege even for a read-only assignment slot lock.
    psql(db, f"""BEGIN;
        CREATE ROLE {role} LOGIN PASSWORD '{password}' NOSUPERUSER NOCREATEROLE
            NOCREATEDB NOINHERIT NOREPLICATION NOBYPASSRLS;
        GRANT CONNECT ON DATABASE {db} TO {role};
        GRANT USAGE ON SCHEMA {db} TO {role};
        GRANT SELECT, INSERT ON {assignment}, {namespace}, {tenant}, {characters} TO {role};
        GRANT UPDATE (last_login_at) ON {characters} TO {role};
        GRANT UPDATE (status,character_uuid,completed_at) ON {assignment} TO {role};
        GRANT UPDATE (playable_state_namespace_id) ON {namespace} TO {role};
        GRANT UPDATE (entity_tenant_row_id) ON {tenant} TO {role};
        GRANT INSERT ON {db}.entity_preseeded_actor_runtime_projections TO {role};
        -- The assignment table's own trigger looks for an earlier refusal, with the writer's rights.
        GRANT SELECT (assignment_uuid) ON {db}.entity_ordinary_dev_assignment_refusals TO {role};
        GRANT USAGE ON SEQUENCE {db}.entity_runtime_entity_id_sequence, {db}.characters_id_seq,
            {db}.entity_tenant_identities_entity_tenant_row_id_seq TO {role};
        COMMIT;""")
    require(psql(db, f"""
        SELECT NOT (rolsuper OR rolcreaterole OR rolcreatedb OR rolreplication OR rolbypassrls OR rolinherit)
        AND NOT EXISTS (SELECT FROM pg_auth_members WHERE member = pg_roles.oid)
        AND NOT has_schema_privilege(rolname,'{db}','CREATE')
        AND NOT has_table_privilege(rolname,'{assignment}','DELETE,TRUNCATE,TRIGGER')
        AND NOT has_table_privilege(rolname,'{characters}','UPDATE,DELETE,TRUNCATE,TRIGGER')
        AND has_column_privilege(rolname,'{characters}','last_login_at','UPDATE')
        AND NOT EXISTS (
            SELECT FROM pg_attribute
            WHERE attrelid = '{characters}'::regclass AND attnum > 0 AND NOT attisdropped
              AND attname <> 'last_login_at'
              AND has_column_privilege(rolname,attrelid,attnum,'UPDATE'))
        AND NOT has_table_privilege(rolname,'{db}.entity_preseeded_actor_runtime_projections','UPDATE,DELETE,TRUNCATE')
        AND NOT has_column_privilege(rolname,'{assignment}','fixture_source_bytes','UPDATE')
        FROM pg_roles WHERE rolname='{role}';
        """) == "t", "Installed Entity writer exceeds the fixture SQL boundary")
    require(psql(db, f"""BEGIN;
        SET LOCAL ROLE {role};
        SELECT count(*) FROM (SELECT character_uuid FROM {characters} WHERE false FOR UPDATE) AS slot;
        ROLLBACK;""") == "0", "Installed Entity writer cannot lock the character assignment slot")
    with os.fdopen(os.open(directory / "writer.password",
                           os.O_CREAT | os.O_EXCL | os.O_WRONLY | os.O_NOFOLLOW, 0o400), "w") as secret:
        secret.write(password)


def stage_entity_actor_writer(pod):
    from kind_shared_backing import ACTOR_CAPABILITY_CLAIM, ENTITY_WRITER_CLAIM

    spec = pod["spec"]
    (container,) = spec["containers"]
    container["securityContext"]["runAsUser"] = os.getuid()
    for claim, path in ((ACTOR_CAPABILITY_CLAIM, ACTOR_OWNER_PATH), (ENTITY_WRITER_CLAIM, ENTITY_WRITER_PATH)):
        spec["volumes"].append({"name": claim, "persistentVolumeClaim": {"claimName": claim, "readOnly": True}})
        container["volumeMounts"].append({"name": claim, "mountPath": path, "readOnly": True})
    actor_env = {
        "FIREMUD_SMOKE_PRESEEDED_ACTOR_WRITER_ENABLED": "true",
        "FIREMUD_SMOKE_PRESEEDED_ACTOR_WRITER_LOGIN": _ACTOR_WRITER_ROLE,
        "FIREMUD_SMOKE_PRESEEDED_ACTOR_WRITER_PASSWORD_PATH": ENTITY_WRITER_PATH + "/writer.password",
        "FIREMUD_SMOKE_PRESEEDED_ACTOR_ASSIGNMENT_CAPABILITY_PATH": ACTOR_OWNER_PATH + "/capability.json",
        "FIREMUD_SERVICES_ACCOUNT_SERVICE": "account-service:6565",
        "FIREMUD_SERVICES_GAME_SESSION_SERVICE": "game-session-service:6565",
    }
    container["env"].extend({"name": key, "value": value} for key, value in actor_env.items())


def installed_entity_look_inputs(root, pod):
    identity = "entity-installed-look-source"
    mount = "/etc/firemud/installed-look"
    capability = "initial-admission-capability.json"
    receipt = "source-receipt.json"
    spec = pod["spec"]
    (container,) = spec["containers"]
    spec["volumes"].append({"name": identity, "configMap": {"name": identity, "defaultMode": 0o444}})
    container["volumeMounts"].extend(
        {"name": identity, "mountPath": f"{mount}/{file}", "subPath": file, "readOnly": True}
        for file in (capability, receipt)
    )
    leaf = ssl.PEM_cert_to_DER_cert((root / "keys/game-logic-service.crt").read_text())
    environment = {
        "FIREMUD_SMOKE_INSTALLED_CANONICAL_LOOK": "true",
        "FIREMUD_PRE_V1_GATE_WAIVERS_ENABLED": "false",
        "FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_PATH": f"{mount}/{capability}",
        "FIREMUD_SMOKE_AUTHORED_WORLD_SOURCE_RECEIPT_PATH": f"{mount}/{receipt}",
        "FIREMUD_SMOKE_GAME_LOGIC_LEAF_SHA256": hashlib.sha256(leaf).hexdigest(),
    }
    container["env"].extend({"name": name, "value": value} for name, value in environment.items())
    # stage_world retained the exact receipt observed on the run-owned Game Design volume.
    return {
        "apiVersion": "v1",
        "kind": "ConfigMap",
        "metadata": {"name": identity, "namespace": "dev"},
        "immutable": True,
        "data": {
            capability: (root / "capability.json").read_bytes().decode("utf-8"),
            receipt: (root / "authored-source-owner-receipt.json").read_bytes().decode("utf-8"),
        },
    }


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

    actor_writer_enabled = os.environ.get("FIREMUD_SMOKE_INSTALLED_ACTOR_ASSIGNMENT") == "true"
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
            "display_name,completed_at,fixture_source_bytes,fixture_owner_proof_digest"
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
        receipt = {"readOnlyRuntimeRoles": True, "soleWrite": effective, "pinnedRelations": len(relations)}
        if label == "entity" and actor_writer_enabled:
            provision_entity_actor_writer(psql, root / "actor-writer")
            receipt["readOnlyRuntimeRoles"] = False
            receipt["observerSoleWrite"] = receipt.pop("soleWrite")
            receipt["actorWriterRole"] = _ACTOR_WRITER_ROLE
        receipts[service] = receipt
    stage = stage_fixed_demo_observers(pods, services, inputs, node, request, include_entity=True)
    if actor_writer_enabled:
        stage_entity_actor_writer(pods["entity-management-service"])
    if os.environ.get("FIREMUD_SMOKE_INSTALLED_CANONICAL_LOOK") == "true":
        stage = (*stage, installed_entity_look_inputs(root, pods["entity-management-service"]))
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
