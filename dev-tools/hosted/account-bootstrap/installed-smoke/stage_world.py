"""Boot native World against the authored-source receipt and private socket backing."""

import hashlib
import json
import os
import secrets
import ssl
import sys

from kind_smoke_scope import DOCKER_ARGV_PREFIX
from native_catalog_support import (
    NAMESPACE,
    SOURCE_DIR,
    commands,
    create,
    get,
    postgres_pod,
    read_json,
    require,
    run_bytes,
    runtime_ref,
)


def stage_world(repo, root, head):
    sys.path.insert(0, str(repo / "dev-tools/hosted/account-bootstrap"))
    try:
        from kind_world_socket_backing import WORLD_SOCKET_PATH, with_world_socket_backing
    finally:
        sys.path.pop(0)
    scope, kube, ctr = commands(root)
    namespace = NAMESPACE
    cluster = scope["cluster"]
    node = scope["node"]
    name = "world-management-service"
    database = "world_management_service"

    def obj(api, kind, **fields):
        return {"apiVersion": api, "kind": kind, "metadata": {"name": name, "namespace": namespace}, **fields}

    installed_db = read_json(root / "postgres-installation-receipt.json")
    postgres_pod(kube, installed_db)
    migrations = read_json(root / "fresh-owner-migration-receipt.json")
    require(
        migrations["fresh"]
        and migrations["postgresPodUid"] == installed_db["podUid"]
        and migrations["ownerMigrations"].get(name) == "1070.10",
        "World owner migration receipt differs from the installed Postgres pod",
    )
    runtime_ref_value = runtime_ref(root, ctr, "world", head)
    claim = get(kube, "pvc", "authored-world-source")
    volume = get(kube, "pv", claim["spec"]["volumeName"])
    require(
        claim["status"]["phase"] == "Bound"
        and volume["spec"]["local"]["path"] == SOURCE_DIR
        and volume["spec"]["claimRef"]["uid"] == claim["metadata"]["uid"],
        "World authored-source volume does not match the held claim",
    )
    gds_pods = get(kube, "pods", "-l", "firemud.dev/workload=game-design-service")["items"]
    [gds_pod] = [pod for pod in gds_pods if not pod["metadata"].get("deletionTimestamp")]
    require(
        gds_pod["spec"]["nodeName"] == node
        and any(
            condition["type"] == "Ready" and condition["status"] == "True"
            for condition in gds_pod["status"].get("conditions", [])
        ),
        "Native Game Design owner is not ready on the held node",
    )
    gds_ref = runtime_ref(root, ctr, "game-design-service", head)
    require(
        [container["image"] for container in gds_pod["spec"]["containers"]] == [gds_ref],
        "Game Design owner pod does not match its retained OCI runtime",
    )
    source_path = SOURCE_DIR + "/source-receipt.json"
    source_bytes = run_bytes([*DOCKER_ARGV_PREFIX, "exec", scope["containerId"], "cat", source_path])
    source_receipt = json.loads(source_bytes)
    capability = read_json(root / "capability.json")
    source_pins = {
        "schema": "firemud.run-owned-authored-world-source-receipt.v1",
        "ownerService": "game-design-service",
        "runId": cluster,
        "composeProjectName": cluster,
        "fixtureOperationId": capability["operationId"],
        **{
            key: capability[key]
            for key in (
                "gameSessionLeafSha256",
                "gameSessionUriSan",
                "worldManagementLeafSha256",
                "worldManagementUriSan",
                "caCertificateSha256",
            )
        },
    }
    require(
        all(source_receipt.get(key) == value for key, value in source_pins.items()),
        "Installed authored-source receipt differs from the native capability",
    )
    backing = read_json(root / "world-backing-receipt.json")
    require(
        get(kube, "pv", "dev-world-installation-hold")["metadata"]["uid"] == backing["pvUid"]
        and get(kube, "pvc", "world-installation-hold")["metadata"]["uid"] == backing["claimUid"]
        and scope["nodeUid"] == backing["nodeUid"],
        "World socket backing differs from the installed object receipts",
    )
    (root / "authored-source-owner-receipt.json").write_bytes(source_bytes)
    password = read_json(root / "database-credentials.json")["owners"][database]
    gds = get(kube, "deploy", "game-design-service")["spec"]["template"]["spec"]
    [source_container] = gds["containers"]
    retained = {
        "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED",
        "FIREMUD_SMOKE_RUN_ID",
        "FIREMUD_SMOKE_COMPOSE_PROJECT_NAME",
        "FIREMUD_DATABASE_ENABLED",
        "FIREMUD_AUTH_JWT_SECRET",
    }
    for entry in source_container["env"]:
        key = entry["name"]
        if (
            key in retained
            or key.startswith(("FIREMUD_POSTGRES_", "FIREMUD_REDIS_", "FIREMUD_GRPC_", "GRPC_SERVER_"))
            or key in {"SERVICE_SCHEMA", "SPRING_FLYWAY_TABLE", "SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE"}
        ):
            value = entry.get("value", "")
            if value in {"game_design_service", "flyway_schema_history_game_design_service"}:
                entry["value"] = value.replace("game_design_service", database)
            if "valueFrom" in entry:
                entry["valueFrom"]["secretKeyRef"]["name"] = name
        else:
            entry.clear()
    env = [entry for entry in source_container["env"] if entry]
    extra = {
        "SPRING_PROFILES_ACTIVE": "installed-play-kind,dev,run-owned-kind-world-installation,run-owned-kind-runtime-catalog",
        "SPRING_APPLICATION_JSON": json.dumps(
            {
                "firemud": {
                    "world": {"kind-installation": {"socket": WORLD_SOCKET_PATH, "late-pin": True}},
                    "smoke": {"kind-runtime-catalog": {"enabled": True}},
                }
            }
        ),
        "FIREMUD_SERVICES_GAME_DESIGN_SERVICE": "game-design-service:6565",
        "FIREMUD_SERVICES_GAME_SESSION_SERVICE": "game-session-service:6565",
        "FIREMUD_SERVICES_ENTITY_MANAGEMENT_SERVICE": "entity-management-service:6565",
        "FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_PATH": "/app/run-owned-initial-admission-capability.json",
        "FIREMUD_SMOKE_AUTHORED_WORLD_SOURCE_RECEIPT_PATH": "/app/run-owned-authored-world-source/source-receipt.json",
    }
    if os.environ.get("FIREMUD_SMOKE_INSTALLED_ACTOR_ASSIGNMENT") == "true":
        extra["FIREMUD_SMOKE_INSTALLED_ACTOR_ASSIGNMENT"] = "true"
    if os.environ.get("FIREMUD_SMOKE_INSTALLED_CANONICAL_LOOK") == "true":
        if extra.get("FIREMUD_SMOKE_INSTALLED_ACTOR_ASSIGNMENT") != "true":
            raise ValueError("Installed LOOK requires installed actor placement")
        leaf = ssl.PEM_cert_to_DER_cert((root / "keys/game-logic-service.crt").read_text())
        extra["FIREMUD_SMOKE_GAME_LOGIC_LEAF_SHA256"] = hashlib.sha256(leaf).hexdigest()
        extra["FIREMUD_SMOKE_INSTALLED_CANONICAL_LOOK"] = "true"
    env.extend({"name": key, "value": value} for key, value in extra.items())
    source_container.update(name=name, image=runtime_ref_value, env=env)
    source_container["securityContext"].update(
        runAsNonRoot=True, runAsUser=backing["ownerUid"], runAsGroup=backing["ownerUid"]
    )
    gds["securityContext"].update(fsGroup=backing["ownerUid"], supplementalGroups=[10001])
    source_container["volumeMounts"] = [
        entry for entry in source_container["volumeMounts"] if entry["name"] != "readers"
    ]
    volumes = [entry for entry in gds["volumes"] if entry["name"] != "readers"]
    [source_mount] = [entry for entry in source_container["volumeMounts"] if entry["name"] == "source"]
    source_mount["readOnly"] = True
    for entry in volumes:
        if entry["name"] == "tls":
            entry["secret"]["secretName"] = f"{name}-tls"
        if entry["name"] == "source":
            entry["persistentVolumeClaim"]["readOnly"] = True
    gds.pop("serviceAccount", None)
    gds.update(serviceAccountName=name, restartPolicy="Never", volumes=volumes)
    labels = {"firemud.dev/workload": name}
    pod = obj("v1", "Pod", spec=gds)
    pod["metadata"]["labels"] = labels
    pod = with_world_socket_backing(pod, namespace, enabled=True)
    require(
        all(item["valueFrom"]["secretKeyRef"]["name"] == name for item in env if "valueFrom" in item),
        "World container inherited the wrong secret reference",
    )
    confidential = {"postgres-password": password, "legacy-jwt": secrets.token_urlsafe(48)}

    create(
        kube,
        [
            obj("v1", "ServiceAccount", automountServiceAccountToken=False),
            obj("v1", "Secret", immutable=True, stringData=confidential),
            pod,
            obj(
                "v1",
                "Service",
                spec={"selector": labels, "ports": [{"name": "grpc", "port": 6565, "targetPort": 6565}]},
            ),
        ],
        root / "authored-world-workload-stage.yaml",
    )

    return get(kube, "pod", name)
