"""Install the native Game Logic process and observe its backing readiness."""

import hashlib
import json
import secrets
import ssl

from kind_coordination_tls import PRIMARY_HOST, REDIS_PORT
from native_catalog_support import commands, postgres_pod, require, runtime_ref
from native_owner_migrations import GAME_LOGIC_MIGRATION, GAME_LOGIC_MIGRATION_RECEIPT, GAME_LOGIC_SCHEMA

GAME_LOGIC = "game-logic-service"
GAME_LOGIC_STAGE_RECEIPT = "game-logic-stage-receipt.json"


def stage_game_logic(backing, head):
    root = backing.artifacts
    backing.check_scope()
    _, kube, ctr = commands(root)
    image = runtime_ref(root, ctr, GAME_LOGIC, head)
    postgres = json.loads((root / "postgres-installation-receipt.json").read_bytes())
    migration_bytes = (root / GAME_LOGIC_MIGRATION_RECEIPT).read_bytes()
    migration = json.loads(migration_bytes)
    require(
        GAME_LOGIC_SCHEMA in postgres["owners"]
        and migration == {
            "fresh": True,
            "postgresPodUid": postgres["podUid"],
            "ownerMigrations": {GAME_LOGIC: GAME_LOGIC_MIGRATION},
        },
        "Game Logic migration differs from the installed PostgreSQL owner",
    )
    postgres_pod(kube, postgres)
    password = json.loads((root / "database-credentials.json").read_bytes())["owners"][GAME_LOGIC_SCHEMA]

    def obj(kind, name=GAME_LOGIC, **fields):
        return {"apiVersion": "v1", "kind": kind, "metadata": {"name": name, "namespace": "dev"}, **fields}

    environment = {
        "SPRING_PROFILES_ACTIVE": "installed-play-kind,dev",
        "SERVICE_SCHEMA": GAME_LOGIC_SCHEMA,
        "SPRING_FLYWAY_TABLE": "flyway_schema_history_" + GAME_LOGIC_SCHEMA,
        "FIREMUD_POSTGRES_HOST": "postgres",
        "FIREMUD_POSTGRES_DATABASE": GAME_LOGIC_SCHEMA,
        "FIREMUD_POSTGRES_USERNAME": GAME_LOGIC_SCHEMA,
        "FIREMUD_REDIS_HOST": "redis-cache",
        "FIREMUD_REDIS_CACHE_HOST": "redis-cache",
        "FIREMUD_REDIS_COORD_HOST": PRIMARY_HOST,
        "FIREMUD_REDIS_COORD_PORT": str(REDIS_PORT),
        "GRPC_SERVER_TLS_ENABLED": "true",
        "GRPC_SERVER_CLIENT_AUTH": "REQUIRE",
        "FIREMUD_GRPC_PLAINTEXT": "false",
        "FIREMUD_GRPC_WORKLOAD_NAMESPACE": "dev",
        "FIREMUD_GRPC_CERT_CHAIN_PATH": "/app/certs/client.crt",
        "FIREMUD_GRPC_PRIVATE_KEY_PATH": "/app/certs/client.key",
        "FIREMUD_GRPC_CA_CERT_PATH": "/app/certs/ca.crt",
        "FIREMUD_SERVICES_WORLD_MANAGEMENT_SERVICE": "world-management-service:6565",
        "FIREMUD_SERVICES_ENTITY_MANAGEMENT_SERVICE": "entity-management-service:6565",
        "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED": "true",
        "FIREMUD_SMOKE_INSTALLED_CANONICAL_LOOK": "true",
        "FIREMUD_SMOKE_GAME_SESSION_LEAF_SHA256": hashlib.sha256(
            ssl.PEM_cert_to_DER_cert((root / "keys/game-session-service.crt").read_text())
        ).hexdigest(),
        "FIREMUD_PRE_V1_GATE_WAIVERS_ENABLED": "false",
        # The ordinary dependency probe calls legacy numeric room APIs. The fixed
        # Entity observer serves its bounded owner readers, so readiness here
        # establishes process and backing availability only.
        "MANAGEMENT_ENDPOINT_HEALTH_GROUP_READINESS_INCLUDE": "readinessState,db,redis",
    }
    env = [{"name": name, "value": value} for name, value in environment.items()]
    env.extend(
        {"name": name, "valueFrom": {"secretKeyRef": {"name": GAME_LOGIC, "key": key}}}
        for name, key in (
            ("FIREMUD_POSTGRES_PASSWORD", "postgres-password"),
            ("FIREMUD_AUTH_JWT_SECRET", "legacy-jwt"),
        )
    )
    ports = [("grpc", 6565), ("http", 8080)]
    labels = {"firemud.dev/workload": GAME_LOGIC}
    pod = obj(
        "Pod",
        spec={
            "nodeName": backing.node,
            "serviceAccountName": GAME_LOGIC,
            "restartPolicy": "Never",
            "automountServiceAccountToken": False,
            "enableServiceLinks": False,
            "securityContext": {"fsGroup": 10001},
            "containers": [{
                "name": GAME_LOGIC,
                "image": image,
                "imagePullPolicy": "Never",
                "env": env,
                "ports": [{"name": name, "containerPort": port} for name, port in ports],
                "readinessProbe": {
                    "httpGet": {"path": "/actuator/health/readiness", "port": 8080},
                    "periodSeconds": 3,
                },
                "resources": {"requests": {"cpu": "100m"}, "limits": {"memory": "640Mi", "cpu": "1"}},
                "securityContext": {
                    "runAsUser": 10001,
                    "runAsGroup": 10001,
                    "runAsNonRoot": True,
                    "allowPrivilegeEscalation": False,
                    "capabilities": {"drop": ["ALL"]},
                },
                "volumeMounts": [{"name": "tls", "mountPath": "/app/certs", "readOnly": True}],
            }],
            "volumes": [{"name": "tls", "secret": {"secretName": GAME_LOGIC + "-tls", "defaultMode": 0o440}}],
        },
    )
    pod["metadata"]["labels"] = labels
    installed = backing.create(
        (
            obj("ServiceAccount", automountServiceAccountToken=False),
            obj("Secret", immutable=True, stringData={
                "postgres-password": password,
                "legacy-jwt": secrets.token_urlsafe(48),
            }),
            obj("ConfigMap", GAME_LOGIC + "-migration", immutable=True, data={
                GAME_LOGIC_MIGRATION_RECEIPT: migration_bytes.decode("utf-8"),
            }),
            obj("Service", spec={
                "selector": labels,
                "ports": [{"name": name, "port": port, "targetPort": port} for name, port in ports],
            }),
            pod,
        ),
        root / "authored-game-logic-stage.yaml",
    )
    pod_uid = installed["Pod", GAME_LOGIC]
    live = backing.ready_pod(GAME_LOGIC, pod_uid, image)
    [status] = live["status"]["containerStatuses"]
    postgres_pod(kube, postgres)
    backing.check_scope()
    return backing.receipt(GAME_LOGIC_STAGE_RECEIPT, {
        "podUid": pod_uid,
        "containerId": status["containerID"],
        "postgresPodUid": postgres["podUid"],
        "migrationConfigMapUid": installed["ConfigMap", GAME_LOGIC + "-migration"],
    })
