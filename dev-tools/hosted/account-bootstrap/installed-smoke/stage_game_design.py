"""Install the native Game Design authored-source owner in the private scope."""

import json
import secrets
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
    run,
    runtime_ref,
)


def stage_game_design(repo, root, head):
    sys.path.insert(0, str(repo / "dev-tools/hosted/account-bootstrap"))
    try:
        from kind_coordination_tls import PRIMARY_HOST, REDIS_PORT
        from kind_shared_backing import declarations
    finally:
        sys.path.pop(0)
    scope, kube, ctr = commands(root)
    keys = root / "keys"
    capability = read_json(root / "capability.json")
    name = "game-design-service"
    namespace = NAMESPACE
    run_name = scope["cluster"]
    node = scope["node"]
    database = "game_design_service"

    def obj(api, kind, key, **fields):
        return {"apiVersion": api, "kind": kind, "metadata": {"name": key, "namespace": namespace}, **fields}

    require(
        capability["runId"] == capability["composeProjectName"] == run_name,
        "Game Design capability differs from its native scope",
    )
    postgres_pod(kube, read_json(root / "postgres-installation-receipt.json"))
    runtime_ref_value = runtime_ref(root, ctr, name, head)
    if not run(kube + ["get", "configmap", "initial-admission-capability", "--ignore-not-found", "-o", "name"]):
        create(
            kube,
            [
                obj(
                    "v1",
                    "ConfigMap",
                    "initial-admission-capability",
                    immutable=True,
                    data={"initial-admission-capability.json": (root / "capability.json").read_text()},
                )
            ],
            root / "authored-game-design-stage-0.yaml",
        )
    live_capability = get(kube, "configmap", "initial-admission-capability")
    require(
        live_capability["immutable"]
        and json.loads(live_capability["data"]["initial-admission-capability.json"]) == capability,
        "Installed capability differs from the native scope",
    )
    [(pv, pvc)] = [
        (pv, pvc) for pv, pvc in declarations(namespace, node) if pvc["metadata"]["name"] == "authored-world-source"
    ]
    run(
        [
            *DOCKER_ARGV_PREFIX,
            "exec",
            scope["containerId"],
            "install",
            "-d",
            "-m",
            "0750",
            "-o",
            "10001",
            "-g",
            "10001",
            SOURCE_DIR,
        ]
    )
    bound_pv = get(kube, "pv", pv["metadata"]["name"])
    bound_pvc = get(kube, "pvc", pvc["metadata"]["name"])
    require(
        bound_pv["spec"]["local"] == pv["spec"]["local"]
        and bound_pv["spec"]["claimRef"]["uid"] == bound_pvc["metadata"]["uid"]
        and bound_pvc["spec"]["volumeName"] == pv["metadata"]["name"]
        and bound_pvc["status"]["phase"] == "Bound",
        "Installed authored-source volume does not match its held claim",
    )

    password = read_json(root / "database-credentials.json")["owners"][database]
    confidential = {
        "postgres-password": password,
        "legacy-jwt": secrets.token_urlsafe(48),
        "asset-access": secrets.token_hex(12),
        "asset-secret": secrets.token_hex(24),
    }

    readback_pins = {
        "game-session.crt": (keys / "game-session-service.crt").read_text(),
        "world-management.crt": (keys / "world-management-service.crt").read_text(),
    }
    env = {
        "SPRING_PROFILES_ACTIVE": "installed-play-kind,dev",
        "SERVICE_SCHEMA": database,
        "SPRING_FLYWAY_TABLE": "flyway_schema_history_" + database,
        "FIREMUD_DATABASE_ENABLED": "true",
        "FIREMUD_POSTGRES_DATABASE": database,
        "FIREMUD_POSTGRES_DB": database,
        "FIREMUD_POSTGRES_HOST": "postgres",
        "FIREMUD_POSTGRES_USERNAME": database,
        "FIREMUD_POSTGRES_USER": database,
        "FIREMUD_REDIS_HOST": "redis-cache",
        "FIREMUD_REDIS_CACHE_HOST": "redis-cache",
        "FIREMUD_REDIS_COORD_HOST": PRIMARY_HOST,
        "FIREMUD_REDIS_COORD_PORT": str(REDIS_PORT),
        "GRPC_SERVER_TLS_ENABLED": "true",
        "FIREMUD_GRPC_PLAINTEXT": "false",
        "FIREMUD_GRPC_WORKLOAD_NAMESPACE": namespace,
        "FIREMUD_GRPC_CERT_CHAIN_PATH": "/app/certs/client.crt",
        "FIREMUD_GRPC_PRIVATE_KEY_PATH": "/app/certs/client.key",
        "FIREMUD_GRPC_CA_CERT_PATH": "/app/certs/ca.crt",
        "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED": "true",
        "FIREMUD_SMOKE_SEED_DEMO_RUNTIME_ENABLED": "true",
        "FIREMUD_SMOKE_RUN_ID": capability["runId"],
        "FIREMUD_SMOKE_COMPOSE_PROJECT_NAME": capability["composeProjectName"],
        "FIREMUD_SMOKE_GAME_SESSION_LEAF_CERT_PATH": "/app/source-reader-pins/game-session.crt",
        "FIREMUD_SMOKE_WORLD_MANAGEMENT_LEAF_CERT_PATH": "/app/source-reader-pins/world-management.crt",
        "ASSET_STORE_ENDPOINT": "http://minio.dev.svc.cluster.local:9000",
        "ASSET_STORE_BUCKET": "firemud-run-owned-assets",
        "ASSET_STORE_REGION": "us-east-1",
        "SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE": "4",
    }
    secret_env = {
        "FIREMUD_POSTGRES_PASSWORD": "postgres-password",
        "FIREMUD_AUTH_JWT_SECRET": "legacy-jwt",
        "ASSET_STORE_ACCESS_KEY": "asset-access",
        "ASSET_STORE_SECRET_KEY": "asset-secret",
    }
    rows = [{"name": key, "value": value} for key, value in env.items()]
    rows.extend(
        {"name": key, "valueFrom": {"secretKeyRef": {"name": name, "key": value}}} for key, value in secret_env.items()
    )
    volumes = [
        {
            "name": "tls",
            "secret": {
                "secretName": f"{name}-tls",
                "defaultMode": 0o440,
                "items": [{"key": key, "path": key} for key in ("client.crt", "client.key", "ca.crt")],
            },
        },
        {"name": "readers", "configMap": {"name": "authored-source-readers", "defaultMode": 0o444}},
        {"name": "capability", "configMap": {"name": "initial-admission-capability", "defaultMode": 0o444}},
        {"name": "source", "persistentVolumeClaim": {"claimName": "authored-world-source"}},
    ]
    mounts = [
        *(
            {"name": "tls", "mountPath": "/app/certs/" + filename, "readOnly": True, "subPath": filename}
            for filename in ("client.crt", "client.key", "ca.crt")
        ),
        *(
            {
                "name": "readers",
                "mountPath": "/app/source-reader-pins/" + filename,
                "readOnly": True,
                "subPath": filename,
            }
            for filename in ("game-session.crt", "world-management.crt")
        ),
        {
            "name": "capability",
            "mountPath": "/app/run-owned-initial-admission-capability.json",
            "readOnly": True,
            "subPath": "initial-admission-capability.json",
        },
        {"name": "source", "mountPath": "/app/run-owned-authored-world-source"},
    ]
    labels = {"firemud.dev/workload": name}
    container = {
        "name": name,
        "image": runtime_ref_value,
        "imagePullPolicy": "Never",
        "env": rows,
        "volumeMounts": mounts,
        "ports": [{"name": "grpc", "containerPort": 6565}, {"name": "http", "containerPort": 8080}],
        "readinessProbe": {"httpGet": {"path": "/actuator/health/readiness", "port": 8080}, "periodSeconds": 3},
        # World inherits this container template. Reserve only the fixture startup share on the CI node.
        "resources": {"requests": {"cpu": "150m"}, "limits": {"memory": "960Mi", "cpu": "2"}},
        "securityContext": {
            "runAsUser": 10001,
            "runAsGroup": 10001,
            "allowPrivilegeEscalation": False,
            "capabilities": {"drop": ["ALL"]},
        },
    }
    pod = {
        "nodeName": node,
        "serviceAccountName": name,
        "automountServiceAccountToken": False,
        "enableServiceLinks": False,
        "securityContext": {"fsGroup": 10001},
        "containers": [container],
        "volumes": volumes,
    }
    create(
        kube,
        [
            obj("v1", "ServiceAccount", name, automountServiceAccountToken=False),
            obj("v1", "Secret", name, immutable=True, stringData=confidential),
            obj("v1", "ConfigMap", "authored-source-readers", immutable=True, data=readback_pins),
            obj(
                "apps/v1",
                "Deployment",
                name,
                spec={
                    "replicas": 1,
                    "selector": {"matchLabels": labels},
                    "strategy": {"type": "Recreate"},
                    "template": {"metadata": {"labels": labels}, "spec": pod},
                },
            ),
            obj(
                "v1",
                "Service",
                name,
                spec={"selector": labels, "ports": [{"name": "grpc", "port": 6565, "targetPort": 6565}]},
            ),
        ],
        root / "authored-game-design-stage-1.yaml",
    )

    return get(kube, "deploy", name)
