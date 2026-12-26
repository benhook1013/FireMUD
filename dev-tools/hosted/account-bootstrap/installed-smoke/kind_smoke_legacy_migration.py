"""Qualify the empty Game Session cohort in the normal installed Smoke scope."""

import hashlib
import json
import re
import secrets
import time
from copy import deepcopy
from uuid import uuid4

from kind_coordination_tls import MIGRATION_OBSERVER, PRIMARY_HOST, REDIS_PORT, REDIS_ROOT, REPLICA_HOST
from kind_endpoint_readback import _verify_endpoint_slice
from kind_native_backing import require, run
from kind_play_mutation_fence import FenceIdentity, denial_probe, render_fence, verify_fence
from kind_smoke_fence_http import read_fence_status
from kind_smoke_migration_driver import run_fenced_migration

DB = "game_session_service"
STORAGE_USER = "gs_storage_owner"
_CREDENTIALS = "game-session-legacy-migration"
# Match the Game Session and shared Saga scripts in the migration driver's exact inventory.
_EXPECTED_SQL_MIGRATIONS = 141
_PG_OBSERVATION = """
BEGIN READ ONLY;
SELECT json_build_object(
    'systemIdentifier', system_identifier::text,
    'databaseOid', (SELECT oid::bigint FROM pg_database WHERE datname=current_database()),
    'serverAddress', inet_server_addr()::text, 'serverPort', inet_server_port(),
    'listenAddresses', current_setting('listen_addresses'), 'hbaFile', current_setting('hba_file'),
    'unixSocketDirectories', current_setting('unix_socket_directories'),
    'roles', (SELECT json_agg(rolname ORDER BY rolname) FROM pg_roles WHERE rolcanlogin),
    'hba', (SELECT json_agg(json_build_object('type', type, 'database', database, 'user', user_name,
                     'address', address, 'authMethod', auth_method, 'error', error)
                     ORDER BY rule_number NULLS LAST, line_number) FROM pg_hba_file_rules),
    'unexpectedClients', (SELECT count(*) FROM pg_stat_activity
       WHERE backend_type='client backend' AND datname=current_database()
       AND application_name NOT IN ('gs-fence-observer','gs-fence-readiness','gs-canonical-gameplay-migration-driver')))
FROM pg_control_system();
COMMIT;
"""
_DATABASE_DISPOSITION = f"""
SELECT system_identifier, (SELECT oid FROM pg_database WHERE datname=current_database()),
       (SELECT disposition_state FROM {DB}.game_session_canonical_binding_legacy_disposition WHERE singleton_id=1),
       (SELECT count(*) FROM {DB}.flyway_schema_history_{DB} WHERE type='SQL' AND success)
FROM pg_control_system();
""".strip()


def _json(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=False)


def _digest(content):
    return "sha256:" + hashlib.sha256(content).hexdigest()


def postgres_read(backing, statement, *, cap_timeout=None):
    return run(
        backing.kube
        + [
            "exec",
            "-i",
            "postgres",
            "-c",
            "postgres",
            "--",
            "sh",
            "-ec",
            (
                'export PGPASSWORD="$POSTGRES_PASSWORD" PGAPPNAME=gs-fence-observer; exec psql -XqAt '
                "-h /var/run/postgresql -U gs_storage_owner -d game_session_service -v ON_ERROR_STOP=1"
            ),
        ],
        statement + "\n",
        timeout=12 if cap_timeout is None else cap_timeout(12),
    ).strip()


def _postgres_observation(backing, *, cap_timeout=None):
    values = json.loads(postgres_read(backing, _PG_OBSERVATION, cap_timeout=cap_timeout))
    require(values.pop("unexpectedClients") == 0, "A PostgreSQL client outside the migration cohort is connected")
    roles, hba = values.pop("roles"), values.pop("hba")
    require(
        roles == [STORAGE_USER] and hba and all(row["error"] is None for row in hba),
        "The migration PostgreSQL listener or login inventory is not exclusive",
    )
    require(
        values["listenAddresses"] == "" and values["serverAddress"] is None and values["serverPort"] is None,
        "Migration PostgreSQL unexpectedly accepts a network connection",
    )
    return {**values, "rolesDigest": _digest(_json(roles).encode()), "hbaRulesDigest": _digest(_json(hba).encode())}


def _redis_read(backing, observer_password, *args, cap_timeout=None):
    return run(
        backing.kube
        + [
            "exec",
            "-i",
            PRIMARY_HOST,
            "--",
            "sh",
            "-ec",
            'IFS= read -r REDISCLI_AUTH; export REDISCLI_AUTH; exec redis-cli --raw "$@"',
            "redis",
            "--tls",
            "--cacert",
            f"{REDIS_ROOT}/ca.crt",
            "--sni",
            PRIMARY_HOST,
            "-h",
            PRIMARY_HOST,
            "-p",
            str(REDIS_PORT),
            "--user",
            MIGRATION_OBSERVER,
            *args,
        ],
        observer_password + "\n",
        timeout=12 if cap_timeout is None else cap_timeout(12),
    ).strip()


def _redis_writers(clients):
    """The connections that could have written. One that never sent a command is a health check opening the port."""
    rows = [dict(field.split("=", 1) for field in line.split() if "=" in field) for line in clients.splitlines()]
    return [
        row
        for row in rows
        if row.get("user") != MIGRATION_OBSERVER
        and not ("S" in row.get("flags", "") and row.get("user") == "coord_replica")
        and not (row.get("user") == "default" and row.get("cmd") == "NULL")
    ]


def _redis_observation(backing, installation, observer_password, *, cap_timeout=None):
    def read(*args):
        return _redis_read(backing, observer_password, *args, cap_timeout=cap_timeout)

    require(
        read("CONFIG", "GET", "port").splitlines() == ["port", "0"]
        and read("CONFIG", "GET", "tls-port").splitlines() == ["tls-port", str(REDIS_PORT)]
        and "cluster_enabled:0" in read("INFO", "cluster").splitlines()
        and read("DBSIZE") == "0",
        "The migration Redis listener is no longer an empty TLS cohort",
    )
    require(
        not _redis_writers(read("CLIENT", "LIST")),
        "A Redis writer is connected before migration completes",
    )
    raw = read("INFO", "server")
    runs = [row.split(":", 1)[1] for row in raw.splitlines() if row.startswith("run_id:")]
    require(len(runs) == 1 and re.fullmatch(r"[0-9a-f]{40}", runs[0]), "Redis did not report an exact run identity")
    hashes = run(
        backing.kube
        + [
            "exec",
            PRIMARY_HOST,
            "--",
            "sha256sum",
            f"{REDIS_ROOT}/ca.crt",
            f"{REDIS_ROOT}/users.acl",
        ],
        timeout=12 if cap_timeout is None else cap_timeout(12),
    )
    trust = "sha256:" + installation.transport.ca_sha256
    acl = _digest(installation.transport.redis_files["users.acl"])
    require(
        hashes.split() == [trust[7:], f"{REDIS_ROOT}/ca.crt", acl[7:], f"{REDIS_ROOT}/users.acl"],
        "Migration Redis trust or ACL changed",
    )
    return {"runId": runs[0], "tlsEnabled": True, "tlsPort": REDIS_PORT, "trustCaSha256": trust}


def _live_pods(backing, *, cap_timeout=None):
    options = {} if cap_timeout is None else {"cap_timeout": cap_timeout}
    pods = backing.get_list("pods", **options)
    require(not pods["metadata"].get("continue"), "Incomplete migration Pod inventory")
    pins = {}
    for pod in pods["items"]:
        metadata, spec, status = pod["metadata"], pod["spec"], pod["status"]
        require(
            metadata["namespace"] == "dev"
            and not metadata.get("deletionTimestamp")
            and spec["nodeName"] == backing.node
            and status["phase"] == "Running",
            "Migration backing Pod is inactive or changed scope",
        )
        containers = {
            item["name"]: (item["containerID"], item["imageID"], item["restartCount"])
            for item in status["containerStatuses"]
            if item["ready"] and item["state"].get("running")
        }
        require(len(containers) == len(spec["containers"]), "Migration backing container is not ready")
        pins[metadata["name"]] = {"uid": metadata["uid"], "spec": spec, "containers": containers}
    require(
        set(pins) == {"postgres", PRIMARY_HOST, REPLICA_HOST},
        "A workload outside the migration backing started in the fixture",
    )
    return pins


def _require_storage_current(backing, redis, postgres_volume, *, cap_timeout=None):
    options = {} if cap_timeout is None else {"cap_timeout": cap_timeout}
    volumes = {"authentic-postgres": postgres_volume, **redis.receipt["backing"]}
    refs = [resource for claim, value in volumes.items() for resource in (f"pvc/{claim}", f"pv/{value['volumeName']}")]
    rows = json.loads(run(backing.kube + ["get", *refs, "-o", "json"],
                          timeout=12 if cap_timeout is None else cap_timeout(12)))["items"]
    pins = {(row["kind"], row["metadata"]["name"]): row for row in rows}
    require(len(pins) == 2 * len(volumes), "Incomplete migration volume and claim readback")
    for claim, expected in volumes.items():
        pv = pins["PersistentVolume", expected["volumeName"]]
        pvc = pins["PersistentVolumeClaim", claim]
        require(
            pv["metadata"]["uid"] == expected["pvUid"]
            and pvc["metadata"]["uid"] == expected["claimUid"]
            and not pv["metadata"].get("deletionTimestamp")
            and not pvc["metadata"].get("deletionTimestamp")
            and pv["spec"]["claimRef"]["uid"] == expected["claimUid"]
            and pv["spec"]["local"]["path"] == expected["nodePath"]
            and pvc["spec"]["volumeName"] == expected["volumeName"]
            and pv["status"]["phase"] == pvc["status"]["phase"] == "Bound",
            "Migration persistent backing changed under fence",
        )
    service = backing.get("service", PRIMARY_HOST, **options)
    require(
        service["metadata"]["uid"] == redis.endpoint["serviceUid"]
        and service["spec"]["clusterIP"] == redis.endpoint["clusterIp"],
        "Migration Redis Service identity changed under fence",
    )
    slices = backing.get_list("endpointslices", **options)
    candidates = [
        row
        for row in slices["items"]
        if row["metadata"].get("labels", {}).get("kubernetes.io/service-name") == PRIMARY_HOST
    ]
    require(
        not slices["metadata"].get("continue")
        and len(candidates) == 1
        and candidates[0]["metadata"]["uid"] == redis.endpoint_slice_uid,
        "Migration Redis EndpointSlice identity changed under fence",
    )
    _verify_endpoint_slice(candidates[0], "dev", PRIMARY_HOST, redis.endpoint, backing.node, PRIMARY_HOST, True)


def _release_migration_fence(backing, fence, identities, probe):
    for resource, pin in zip(
        ("validatingadmissionpolicybindings", "validatingadmissionpolicies"), reversed(identities)
    ):
        endpoint = f"/apis/admissionregistration.k8s.io/v1/{resource}/{fence[0]['metadata']['name']}"
        run(
            backing.kube + ["delete", "--raw", endpoint, "-f", "-"],
            _json(
                {
                    "apiVersion": "v1",
                    "kind": "DeleteOptions",
                    "preconditions": {"uid": pin.uid},
                }
            ),
        )
    for _ in range(20):
        response = read_fence_status(backing.artifacts, probe)
        if (
            response.get("apiVersion") == "v1"
            and response.get("kind") == "ConfigMap"
            and response["metadata"]["namespace"] == "dev"
            and response["metadata"]["name"] == denial_probe(fence[0])["metadata"]["name"]
        ):
            return
        time.sleep(0.5)
    raise RuntimeError("The verified migration fence did not release its API exclusion")


def migrate_game_session(scope, backing, redis, observer_password, postgres_volume):
    # The installation probe writes only expiring canaries. No app exists yet.
    for _ in range(20):
        if _redis_read(backing, observer_password, "DBSIZE") == "0":
            break
        time.sleep(1)
    pods = _live_pods(backing)
    require(
        pods[PRIMARY_HOST]["uid"] == redis.members[PRIMARY_HOST].pod_uid
        and pods[REPLICA_HOST]["uid"] == redis.members[REPLICA_HOST].pod_uid,
        "Migration does not use the installed Coordination pair",
    )
    pg = _postgres_observation(backing)
    cache = _redis_observation(backing, redis, observer_password)
    primary = redis.members[PRIMARY_HOST].claim
    storage = {
        "kubernetesClusterUid": backing.cluster_uid,
        "kubernetesNamespaceUid": backing.namespace_uid,
        "producerPodUid": pods["postgres"]["uid"],
        "producerContainerId": pods["postgres"]["containers"]["postgres"][0],
        "producerNodeUid": backing.node_uid,
        "postgresSystemIdentifier": pg["systemIdentifier"],
        "postgresDatabaseOid": pg["databaseOid"],
        "postgresStorageUid": postgres_volume["pvUid"],
        "redisRunId": cache["runId"],
        "redisStorageUid": primary.volume_uid,
    }
    volumes = [postgres_volume["volumeName"], *(row["volumeName"] for row in redis.receipt["backing"].values())]
    name = backing.cluster + "-legacy-migration"
    fence = render_fence(name, backing.node, volumes)
    resources = ("validatingadmissionpolicy", "validatingadmissionpolicybinding")
    pins = backing.create(fence)
    observed = tuple(backing.get(resource, name) for resource in resources)
    identities = tuple(
        FenceIdentity(pins[obj["kind"], name], actual["metadata"].get("generation"))
        for obj, actual in zip(fence, observed)
    )
    probe = _json(denial_probe(fence[0])).encode()

    def require_fence(cap_timeout=None):
        options = {} if cap_timeout is None else {"cap_timeout": cap_timeout}
        backing.check_scope(**options)
        require(_live_pods(backing, **options) == pods, "Migration workload identity changed under fence")
        _require_storage_current(backing, redis, postgres_volume, **options)
        verify_fence(
            fence,
            tuple(backing.get(resource, name, **options) for resource in resources),
            *identities,
            read_fence_status(scope.root, probe, remaining=cap_timeout),
        )

    for attempt in range(20):
        try:
            require_fence()
            break
        except ValueError:
            if attempt == 19:
                raise
            time.sleep(0.5)

    initialization = {
        "schema": "firemud.gs.migration-driver/v1",
        "kind": "initialize",
        "operation": "migrate-empty-cohort",
        "cohortId": str(uuid4()),
        "legacyWriterFence": str(uuid4()),
        "storageIdentity": storage,
        "fenceDigest": _digest(
            _json({"fence": fence, "uids": [pin.uid for pin in identities], "pods": pods, "storage": storage}).encode()
        ),
        "redisHost": PRIMARY_HOST,
        "redisPort": REDIS_PORT,
    }
    count = run_fenced_migration(
        scope,
        "pod/postgres",
        initialization,
        require_fence=require_fence,
        observe_postgres=lambda cap_timeout: _postgres_observation(backing, cap_timeout=cap_timeout),
        observe_redis=lambda cap_timeout: _redis_observation(backing, redis, observer_password, cap_timeout=cap_timeout),
    )
    receipt = postgres_read(backing, _DATABASE_DISPOSITION)
    expected = f"{pg['systemIdentifier']}|{pg['databaseOid']}|VERIFIED|{_EXPECTED_SQL_MIGRATIONS}"
    require(
        receipt == expected and _redis_observation(backing, redis, observer_password) == cache,
        "Installed migration did not retain the exact VERIFIED database and Redis",
    )
    require_fence()
    _release_migration_fence(backing, fence, identities, probe)
    return {
        "postgresSystemIdentifier": pg["systemIdentifier"],
        "postgresDatabaseOid": pg["databaseOid"],
        "postgresStorageUid": postgres_volume["pvUid"],
        "redisRunId": cache["runId"],
        "fenceChecks": count,
        "legacyDisposition": "VERIFIED",
    }


def migration_postgres_pod(runtime_pod, driver_image):
    """The runtime's own PostgreSQL Pod with a Unix socket only, plus the one-shot migration driver."""
    credential = {"name": _CREDENTIALS, "key": "password"}
    pod = deepcopy(runtime_pod)
    spec = pod["spec"]
    [postgres] = spec["containers"]
    postgres["args"] = ["postgres", "-c", "listen_addresses=", "-c", "unix_socket_directories=/var/run/postgresql"]
    postgres["env"] = [item for item in postgres["env"] if item["name"] == "PGDATA"] + [
        {"name": "POSTGRES_USER", "value": STORAGE_USER},
        {"name": "POSTGRES_DB", "value": DB},
        {"name": "POSTGRES_INITDB_ARGS", "value": "--auth-local=scram-sha-256 --auth-host=scram-sha-256"},
        {"name": "POSTGRES_PASSWORD", "valueFrom": {"secretKeyRef": credential}},
    ]
    postgres["readinessProbe"]["exec"]["command"] = [
        "sh",
        "-ec",
        (
            'test "$(cat /proc/1/comm)" = postgres && export PGPASSWORD="$POSTGRES_PASSWORD" '
            "PGAPPNAME=gs-fence-readiness && exec psql -XqAt -h /var/run/postgresql "
            '-U gs_storage_owner -d game_session_service -v ON_ERROR_STOP=1 -c "SELECT 1"'
        ),
    ]
    socket = {"name": "migration-socket", "mountPath": "/var/run/postgresql"}
    postgres["volumeMounts"].append(socket)
    spec["volumes"] += [
        {"name": socket["name"], "emptyDir": {}},
        {
            "name": "migration-inputs",
            "secret": {
                "secretName": _CREDENTIALS,
                "items": [
                    {"key": "password", "path": "password"},
                    {"key": "redis-password", "path": "redis/password"},
                    {"key": "ca.crt", "path": "redis/ca.crt"},
                ],
            },
        },
    ]
    spec["containers"].append(
        {
            "name": "driver",
            "image": driver_image,
            "imagePullPolicy": "Never",
            "command": ["sleep", "600"],
            "securityContext": {
                "runAsUser": 999,
                "runAsGroup": 999,
                "runAsNonRoot": True,
                "allowPrivilegeEscalation": False,
                "capabilities": {"drop": ["ALL"]},
            },
            "env": [
                {"name": key, "value": value}
                for key, value in (
                    ("FIREMUD_POSTGRES_DB", DB),
                    ("FIREMUD_POSTGRES_USER", STORAGE_USER),
                    ("SERVICE_SCHEMA", DB),
                    ("FIREMUD_REDIS_USERNAME", MIGRATION_OBSERVER),
                )
            ],
            "volumeMounts": [
                {**socket, "readOnly": True},
                {"name": "migration-inputs", "mountPath": "/run/gs-owner", "readOnly": True},
            ],
        }
    )
    return pod


def stage_game_session_migration(scope, backing, redis, observer_password, image, runtime_pod, volume, admin_password):
    """Start the socket-only database on the very claim later used by the runtime."""
    password = secrets.token_hex(32)
    pod = migration_postgres_pod(runtime_pod, image["runtimeRef"])
    ids = backing.create(
        (
            {
                "apiVersion": "v1",
                "kind": "Secret",
                "metadata": {"name": _CREDENTIALS, "namespace": "dev"},
                "immutable": True,
                "stringData": {
                    "password": password,
                    "redis-password": observer_password,
                    "ca.crt": redis.transport.redis_files["ca.crt"].decode("ascii"),
                },
            },
            pod,
        )
    )
    run(backing.kube + ["wait", "--for=condition=Ready", "pod/postgres", "--timeout=85s"], timeout=100)
    pins = _live_pods(backing)["postgres"]
    platform = pins["containers"]["driver"][1].rsplit("@", 1)[-1]
    require(
        pins["uid"] == ids["Pod", "postgres"]
        and platform in {image["configDigest"], image["platformDigest"], image["indexDigest"]},
        "Migration driver Pod does not match the checked-out driver image",
    )
    migration = migrate_game_session(scope, backing, redis, observer_password, volume)

    # The driver exited and the independent VERIFIED readback released this run's hold.
    # Create the existing runtime administrator before replacing the socket-only Pod.
    postgres_read(
        backing,
        "CREATE ROLE postgres LOGIN SUPERUSER PASSWORD '"
        + admin_password
        + "'; CREATE DATABASE firemud OWNER postgres; ALTER ROLE gs_storage_owner NOLOGIN;",
    )
    run(
        backing.kube + ["delete", "--raw", "/api/v1/namespaces/dev/pods/postgres", "-f", "-"],
        _json(
            {
                "apiVersion": "v1",
                "kind": "DeleteOptions",
                "preconditions": {"uid": pins["uid"]},
            }
        ),
    )
    run(backing.kube + ["wait", "--for=delete", "pod/postgres", "--timeout=55s"], timeout=60)
    return migration


def verify_runtime_migration(kube, migration, volume):
    expected = (
        f"{migration['postgresSystemIdentifier']}|{migration['postgresDatabaseOid']}"
        f"|VERIFIED|{_EXPECTED_SQL_MIGRATIONS}"
    )
    state = run(
        kube + ["exec", "-i", "postgres", "--", "psql", "-XqAt", "-U", "postgres", "-d", DB, "-v", "ON_ERROR_STOP=1"],
        _DATABASE_DISPOSITION + "\n",
    ).strip()
    require(
        volume["pvUid"] == migration["postgresStorageUid"] and state == expected,
        "The runtime PostgreSQL Pod did not inherit the exact VERIFIED migration storage",
    )
