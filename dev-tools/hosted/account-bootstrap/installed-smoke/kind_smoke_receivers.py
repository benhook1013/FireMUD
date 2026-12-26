import hashlib
import json
import os
import re
import runpy
import secrets
import subprocess
import sys
import time
from pathlib import Path
from uuid import UUID

repo, home = (Path(value).resolve(strict=True) for value in sys.argv[1:3])
name = json.loads((home / "scope.json").read_bytes())["cluster"]
node = name + "-control-plane"
kube = ["kubectl", "--kubeconfig", str(home / "kubeconfig"), "--context", f"kind-{name}", "--request-timeout=25s"]
docker = ["docker", "-H", "unix:///var/run/docker.sock"]
sys.path.insert(0, str(repo / "dev-tools/hosted/account-bootstrap"))

from kind_account_api_projection import AccountApiProjectionStage
from kind_account_validator_inventory import kind_account_receiver_access, render_staged_account_trust
from kind_application_manifest import RECEIVER_COMMAND, RECEIVER_IDENTITY_ENV, RECEIVER_MARKER, RECEIVER_MOUNT
from kind_coordination_tls import PRIMARY_HOST, REDIS_PORT, receiver_coordination_reference
from kind_first_open_storage import (
    FIRST_OPEN_READINESS_COMMAND,
    first_open_storage_environment,
    stage_first_open_game_session_storage,
)
from kind_installed_issuer_layout import (
    ADMISSION_DATABASE_CREDENTIALS,
    ISSUER_DATABASE_SECRET,
    admission_database_reference,
    installed_account_capacity_policy,
    issuer_database_reference,
)
from kind_installed_play_manifest import (
    _stage_account,
    installed_fixture_websocket_environment,
    installed_signer_environment,
    stage_installed_fixture_websocket,
)
from kind_login_coordination_hold import HOLD_ENABLED, HOLD_SOCKET, SOCKET_PATH, mount_coordination_owner
from kind_receiver_deployments import _mount_catalog_output, catalog_capture_environment, stage_protected_pod_uid
from kind_receiver_lineage import (
    ACCOUNT_DATABASE_SECRET,
    ReceiverPin,
    account_database_reference,
    verify_receiver_lineages,
)
from kind_receiver_staging import exact_staged_receiver, receiver_pod_cohort, wait_for_staged_receivers
from kind_shared_backing import ACCOUNT_SIGNER_READER_GID, ACTOR_CAPABILITY_CLAIM, CATALOG_OUTPUT_CLAIM
from kind_shared_backing import declarations as shared_backing_declarations
from kind_smoke_catalog_provenance import PRIOR_ABSENCE_PROBE
from kind_smoke_scope import ACTOR_OWNER_PATH

os.umask(0o077)
fixture = runpy.run_path(str(repo / "dev-tools/smoke/pre-v1-signer-fixtures.py"))
ns = "dev"
trust_name = os.environ.get("PLAY_OWNED_ACCOUNT_TRUST_CONFIG", "installed-account-api-trust-current-world-owner")
marker_name = RECEIVER_MARKER
services = ("account-service", "game-session-service")
stage = AccountApiProjectionStage(
    ns,
    "account-service",
    "account-service",
    "https://kubernetes.default.svc.cluster.local",
    # Kubelet replaces a token once 80% of its life has passed, and Account refuses a
    # Kubernetes read that spans the change. At 600 seconds that fell in the one-time
    # signer delivery, eight to nine and a half minutes after the Pod starts.
    3600,
    "account-api-token",
    "account-api-trust",
    trust_name,
)
roots = home / "keys"
jwks_uri = "https://account-service:443/.well-known/jwks.json"
issuer_bootstrap_enabled = os.environ.get("FIREMUD_SMOKE_INSTALLED_ISSUER_BOOTSTRAP") == "true"
actor_assignment_enabled = os.environ.get("FIREMUD_SMOKE_INSTALLED_ACTOR_ASSIGNMENT") == "true"
entitlement_proof_enabled = os.environ.get("FIREMUD_SMOKE_INSTALLED_CANONICAL_ENTITLEMENT_PROOF") == "true"
initial_account_barrier_enabled = os.environ.get("FIREMUD_SMOKE_INSTALLED_INITIAL_ACCOUNT_BARRIER") == "true"
original_new_enabled = os.environ.get("FIREMUD_SMOKE_INSTALLED_ORIGINAL_NEW_PROVISIONAL") == "true"
final_admission_enabled = os.environ.get("FIREMUD_SMOKE_INSTALLED_ORIGINAL_NEW_FINAL") == "true"
capacity_birth_enabled = os.environ.get("FIREMUD_SMOKE_INSTALLED_ACCOUNT_CAPACITY_BIRTH_ENABLED") == "true"
AUTHORED_SOURCE = "/app/run-owned-authored-world-source"
ACCOUNT_AUTHORED_SOURCE = "account-authored-world-source"


def run(command, raw=None, *, timeout=25):
    result = subprocess.run(command, input=raw, text=True, capture_output=True, check=False, timeout=timeout)
    if result.returncode:
        raise RuntimeError(f"Fixture {command[0]} failed with exit status {result.returncode}")
    return result.stdout


def get(*args, timeout=25):
    return json.loads(run(kube + ["get", *args, "-o", "json"], timeout=timeout))


def obj(api, kind, obj_name, *, namespaced=True, **fields):
    return {
        "apiVersion": api,
        "kind": kind,
        "metadata": {"name": obj_name, **({"namespace": ns} if namespaced else {})},
        **fields,
    }


def apply(*objects):
    stages = tuple(home.glob("authored-receiver-stage-*.yaml"))
    pulse = "".join("---\n" + json.dumps(item, sort_keys=True) + "\n" for item in objects)
    (home / f"authored-receiver-stage-{len(stages)}.yaml").write_text(pulse)
    return run(kube + ["create", "-f", "-"], pulse)


def read(name):
    return (roots / name).read_text()


def leaf_inputs(workload):
    return fixture["spki_sha256"](roots / f"{workload}.crt")


def encoded(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"))


def apply_receivers():
    if final_admission_enabled and not (
        original_new_enabled and capacity_birth_enabled
        and os.environ.get("FIREMUD_SMOKE_INSTALLED_CANONICAL_LOOK") == "true"
    ):
        raise ValueError("Installed final admission requires provisional owners, Account capacity and LOOK")
    if original_new_enabled and not (
        issuer_bootstrap_enabled and actor_assignment_enabled and entitlement_proof_enabled
        and initial_account_barrier_enabled
    ):
        raise ValueError("Installed provisional admission needs the prior actor and Account owners")
    if capacity_birth_enabled and (not actor_assignment_enabled or not re.fullmatch(r"firemud-play-[0-9a-f]{8}", name)):
        raise ValueError("Account capacity birth requires the exact installed actor fixture")
    capacity_policy = installed_account_capacity_policy(os.environ) if capacity_birth_enabled else {}
    images = {
        service: json.loads(
            (
                home / ("game-session" if service == "game-session-service" else service) / "coherent-image-pin.json"
            ).read_bytes()
        )["runtimeRef"]
        for service in services
    }
    (home / "images.json").write_text(json.dumps(images))
    backing = get("namespace", "kube-system")["metadata"]["uid"]
    namespace = get("namespace", ns)["metadata"]["uid"]
    scope = {
        "configRevision": "installed-first-open-v1",
        "environmentId": "dev",
        "clusterId": "firemud-play-" + name.rsplit("-", 1)[1],
        "namespace": ns,
        "expectedClusterIncarnationUid": backing,
        "expectedNamespaceUid": namespace,
    }
    (home / "account-signer-scope.json").write_text(json.dumps(scope))
    materializer = "account-jwt-materializer"
    harness = "account-jwt-readiness-harness"
    bind = {
        **scope,
        "expectedPeerUri": f"spiffe://firemud/ns/dev/sa/{materializer}",
        "peerSpkiSha256Pins": fixture["spki_sha256"](roots / materializer / "tls.crt"),
        "enabled": "true",
    }
    bind["bindingDigest"] = fixture["materializer_binding_digest"](bind)
    readiness = {
        "digestVersion": "account-jwt-readiness-trust-binding/v1",
        **scope,
        "expectedPeerUri": f"spiffe://firemud/ns/dev/sa/{harness}",
        "peerSpkiSha256Pins": [fixture["spki_sha256"](roots / harness / "tls.crt")],
        "validatorId": "account-service",
        "validatorInstanceId": name,
        "validUntilEpochSecond": int(time.time()) + 3600,
    }
    readiness_file = {k: v for k, v in readiness.items() if k != "digestVersion"}
    readiness_file.update(
        peerSpkiSha256Pins=readiness["peerSpkiSha256Pins"][0],
        enabled="true",
        bindingDigest=fixture["sha256_hex"](fixture["canonical_json"](readiness)),
    )
    properties = lambda fields: "".join(f"{key}={value}\n" for key, value in fields.items())
    capability = (home / "capability.json").read_bytes()
    enable = installed_signer_environment(capability, leaf_inputs("account-service"))
    der = subprocess.check_output(
        ["openssl", "x509", "-in", str(roots / "firemud-play-websocket-smoke/tls.crt"), "-outform", "DER"],
        timeout=10,
    )
    fixture_leaf = hashlib.sha256(der).hexdigest()
    enable["game-session-service"].update(installed_fixture_websocket_environment(fixture_leaf))
    accounts = {
        "materializer-binding": properties(bind),
        "readiness-binding": properties(readiness_file),
        "request-digest": (
            "firemud-account-credential-request-digest-keyring-v1\n"
            f"active fixture-1 {(int(time.time()) + 3600) * 1000} {fixture['b64url_raw'](secrets.token_bytes(32))}\n"
        ),
        "response-envelope": (
            "firemud-account-response-envelope-keyring-v1\n"
            f"active fixture-1 {fixture['b64url_raw'](secrets.token_bytes(32))}\n"
        ),
    }
    objects = [
        obj("v1", "ServiceAccount", "account-service", automountServiceAccountToken=False),
        obj("v1", "ConfigMap", "jwt-jwks", data={"jwks.json": '{"keys":[]}'}),
    ]
    if actor_assignment_enabled:
        source = (home / "authored-source-owner-receipt.json").read_bytes()
        if not 0 < len(source) <= 16 * 1024:
            raise ValueError("Expected the bounded Game Design fixture receipt for Account")
        objects.append(obj("v1", "ConfigMap", ACCOUNT_AUTHORED_SOURCE, immutable=True, data={
            "source-receipt.json": source.decode("utf-8"),
        }))
    passwords = json.loads((home / "database-credentials.json").read_bytes())["owners"]
    protected = json.loads((home / "coordination/private-client-inputs.json").read_bytes())["app"]
    request = UUID((home / "catalog-request").read_text().strip())
    for pv, claim in shared_backing_declarations(ns, node, catalog_output=True):
        if claim["metadata"]["name"] in {CATALOG_OUTPUT_CLAIM, "pre-v1-jwt-secret"}:
            directory = pv["spec"]["local"]["path"]
            uid = str(os.getuid()) if claim["metadata"]["name"] == CATALOG_OUTPUT_CLAIM else "0"
            gid = "10001" if uid != "0" else str(ACCOUNT_SIGNER_READER_GID)
            run(
                docker
                + [
                    "exec",
                    node,
                    "install",
                    "-d",
                    "-m",
                    "0700" if uid != "0" else "0750",
                    "-o",
                    uid,
                    "-g",
                    gid,
                    directory,
                ]
            )
            live_pv = get("pv", pv["metadata"]["name"])
            live_claim = get("-n", ns, "pvc", claim["metadata"]["name"])
            assert live_claim["status"]["phase"] == "Bound"
            assert live_claim["spec"]["volumeName"] == live_pv["metadata"]["name"]
            assert live_pv["spec"]["claimRef"]["uid"] == live_claim["metadata"]["uid"]
            assert live_pv["spec"]["local"] == pv["spec"]["local"]
    literal_environments = {}
    for workload in services:
        is_account = workload == "account-service"
        labels = {"firemud.dev/workload": workload}
        db = workload.replace("-", "_")
        profiles = [{"tokenProfile": "game-session-account-delegation", "audience": "account-service"}]
        if is_account:
            profiles = [
                {"tokenProfile": "control-ui", "audience": "control-ui"},
                *profiles,
                {"tokenProfile": "player-bootstrap", "audience": "player-bootstrap"},
            ]
        verifier = encoded({"algorithm": "RS256", "jwksUri": jwks_uri, "maxCacheAgeSeconds": 60, "profiles": profiles})
        env = dict(
            **enable[workload],
            SERVICE_SCHEMA=db,
            SPRING_FLYWAY_TABLE=f"flyway_schema_history_{db}",
            FIREMUD_DATABASE_ENABLED="true",
            FIREMUD_POSTGRES_DATABASE=db,
            FIREMUD_POSTGRES_DB=db,
            FIREMUD_POSTGRES_HOST="postgres",
            FIREMUD_POSTGRES_USERNAME=db,
            FIREMUD_POSTGRES_USER=db,
            FIREMUD_REDIS_HOST="redis-cache",
            FIREMUD_REDIS_CACHE_HOST="redis-cache",
            FIREMUD_REDIS_COORD_HOST=PRIMARY_HOST,
            FIREMUD_REDIS_COORD_PORT=str(REDIS_PORT),
            GRPC_SERVER_TLS_ENABLED="true",
            GRPC_SERVER_CLIENT_AUTH="REQUIRE",
            FIREMUD_GRPC_PLAINTEXT="false",
            FIREMUD_GRPC_CERT_CHAIN_PATH="/app/certs/client.crt",
            FIREMUD_GRPC_PRIVATE_KEY_PATH="/app/certs/client.key",
            FIREMUD_GRPC_CA_CERT_PATH="/app/certs/ca.crt",
            FIREMUD_JWT_VERIFIER_CONFIG=verifier,
            SPRING_DATASOURCE_HIKARI_MAXIMUM_POOL_SIZE="4",
        )
        if is_account:
            env.update(
                FIREMUD_ACCOUNT_PUBLIC_JWKS_API_BINDING_PATH="/etc/firemud/account-jwt-api/binding.json",
                FIREMUD_ACCOUNT_JWT_SIGNER_MATERIALIZATION_ENABLED="true",
                FIREMUD_ACCOUNT_JWT_SIGNER_MATERIALIZATION_PROTECTED_BINDING_PATH="/etc/firemud/account-jwt-materializer/binding.properties",
                FIREMUD_ACCOUNT_JWT_READINESS_VALIDATION_ENABLED="true",
                FIREMUD_ACCOUNT_JWT_READINESS_VALIDATION_PROTECTED_BINDING_PATH="/etc/firemud/account-jwt-readiness/binding.properties",
            )
        else:
            env["FIREMUD_SERVICES_ACCOUNT_SERVICE"] = "account-service:6565"
            if actor_assignment_enabled:
                env["FIREMUD_SMOKE_INSTALLED_ACTOR_ASSIGNMENT"] = "true"
                if entitlement_proof_enabled:
                    env["FIREMUD_SMOKE_INSTALLED_CANONICAL_ENTITLEMENT_PROOF"] = "true"
                    if initial_account_barrier_enabled:
                        env["FIREMUD_SMOKE_INSTALLED_INITIAL_ACCOUNT_BARRIER"] = "true"
                        if original_new_enabled:
                            env["FIREMUD_SMOKE_INSTALLED_ORIGINAL_NEW_PROVISIONAL"] = "true"
                            if final_admission_enabled:
                                env["FIREMUD_SMOKE_INSTALLED_ORIGINAL_NEW_FINAL"] = "true"
                                env["FIREMUD_SMOKE_INSTALLED_CANONICAL_LOOK"] = "true"
                                env["FIREMUD_SERVICES_GAME_LOGIC_SERVICE"] = "game-logic-service:6565"
        references = receiver_coordination_reference(workload)
        cred = references["valueFrom"]["secretKeyRef"]
        objects.append(
            obj(
                "v1",
                "Secret",
                cred["name"],
                immutable=True,
                stringData={cred["key"]: protected[workload][references["name"]]},
            )
        )
        env.update({key: value for key, value in protected[workload].items() if key != references["name"]})
        env["FIREMUD_REDIS_CACHE_HOST"] = "redis-cache"
        if is_account:
            account_database = account_database_reference()
            objects.append(obj(
                "v1", "Secret", ACCOUNT_DATABASE_SECRET, immutable=True,
                stringData={"password": passwords[db]},
            ))
            env.update(
                FIREMUD_ACCOUNT_GAMEPLAY_LOGIN_ENABLED="true",
                FIREMUD_PRE_V1_SIGNER_READER_GID=str(ACCOUNT_SIGNER_READER_GID),
                FIREMUD_SMOKE_SEED_DEMO_ACCOUNT_ENABLED="true",
                FIREMUD_ACCOUNT_PUBLIC_JWKS_READ_ENABLED="true",
                FIREMUD_ACCOUNT_GAMEPLAY_LOGIN_REGISTRY_CLEANUP_MARGIN_MILLIS="60000",
                FIREMUD_ACCOUNT_CANONICAL_REALM_ADMISSION_ENABLED="true",
                FIREMUD_ACCOUNT_GAMEPLAY_LOGIN_REQUEST_DIGEST_KEYRING_PATH="/var/run/secrets/firemud/request-digest",
                FIREMUD_ACCOUNT_RESPONSE_ENVELOPE_KEYRING_PATH="/var/run/secrets/firemud/response-envelope",
            )
            if actor_assignment_enabled:
                env.update(
                    FIREMUD_ACCOUNT_ACTOR_STAGING_ELIGIBILITY_ENABLED="true",
                    FIREMUD_SMOKE_AUTHORED_WORLD_SOURCE_RECEIPT_PATH=AUTHORED_SOURCE + "/source-receipt.json",
                    FIREMUD_SERVICES_GAME_DESIGN_SERVICE="game-design-service:6565",
                    FIREMUD_SERVICES_GAME_SESSION_SERVICE="game-session-service:6565",
                )
            if capacity_birth_enabled:
                env["FIREMUD_SMOKE_INSTALLED_ACCOUNT_CAPACITY_BIRTH_ENABLED"] = "true"
                env.update(capacity_policy)
        else:
            env.update(first_open_storage_environment())
            env.update(
                FIREMUD_GAME_SESSION_AUTHENTICATED_GAMEPLAY_ENABLED="true",
                FIREMUD_GAME_SESSION_INITIAL_GAMEPLAY_LOGIN_PROTECTED_SOURCES_ENABLED="true",
                FIREMUD_GAME_SESSION_ACCOUNT_PUBLIC_JWKS_ENABLED="true",
                FIREMUD_GAME_SESSION_ACCOUNT_PUBLIC_JWKS_MAXIMUM_CACHE_AGE_MILLIS="60000",
                **{HOLD_ENABLED: "true", HOLD_SOCKET: SOCKET_PATH},
            )
            env.update(
                {entry["name"]: entry["value"] for entry in catalog_capture_environment(request, first_open_only=True)}
            )
            env.update(
                FIREMUD_CANONICAL_GAME_INSTANCE_LAUNCH_ASSOCIATION_OWNER_READ_ENABLED="true",
                FIREMUD_CANONICAL_GAMEPLAY_ROSTER_OWNER_READ_ENABLED="true",
                FIREMUD_SMOKE_AUTHORED_WORLD_SOURCE_RECEIPT_PATH=AUTHORED_SOURCE + "/source-receipt.json",
            )
            for owner in (
                "world-management",
                "entity-management",
                "automation-scripting",
                "social-groups",
                "game-design",
            ):
                env[f"FIREMUD_SERVICES_{owner.upper().replace('-', '_')}_SERVICE"] = owner + "-service:6565"
        issuer_references = []
        if not is_account and issuer_bootstrap_enabled:
            secret = obj(
                "v1",
                "Secret",
                ISSUER_DATABASE_SECRET,
                immutable=True,
                stringData={"password": (home / "game-session/issuer-runtime.password").read_text().strip()},
            )
            run(kube + ["create", "-f", "-"], encoded(secret))
            env.update(
                FIREMUD_SMOKE_ISSUER_BOOTSTRAP_ENABLED="true",
                FIREMUD_SMOKE_ISSUER_LAYOUT_PATH=str(Path(SOCKET_PATH).with_name("issuer-layout.json")),
                FIREMUD_SMOKE_ISSUER_LAYOUT_SHA256=hashlib.sha256(
                    (home / "coordination-hold/issuer-layout.json").read_bytes()
                ).hexdigest(),
            )
            issuer_references.append(issuer_database_reference())
            for selector, variable, role in ADMISSION_DATABASE_CREDENTIALS:
                if env.get(selector) != "true":
                    continue
                reference = admission_database_reference(variable, role)
                secret_name = reference["valueFrom"]["secretKeyRef"]["name"]
                password = (home / f"game-session/{role}-runtime.password").read_text().strip()
                secret = obj("v1", "Secret", secret_name, immutable=True, stringData={"password": password})
                run(kube + ["create", "-f", "-"], encoded(secret))
                issuer_references.append(reference)
        literals = [{"name": k, "value": v} for k, v in env.items()]
        env_rows = [
            *RECEIVER_IDENTITY_ENV, *literals, references,
            *([account_database] if is_account else []), *issuer_references,
        ]
        literal_environments[workload] = literals
        volumes = [
            {
                "name": "tls",
                "secret": {
                    "secretName": f"{workload}-tls",
                    "defaultMode": 0o440,
                    "items": [{"key": k, "path": k} for k in ("client.crt", "client.key", "ca.crt")],
                },
            },
            {"name": "capability", "configMap": {"name": "initial-admission-capability", "defaultMode": 0o444}},
        ]
        mounts = [
            {"name": "tls", "mountPath": "/app/certs", "readOnly": True},
            {
                "name": "capability",
                "mountPath": "/app/run-owned-initial-admission-capability.json",
                "readOnly": True,
                "subPath": "initial-admission-capability.json",
            },
        ]
        if not is_account or actor_assignment_enabled:
            source_volume = (
                {"configMap": {"name": ACCOUNT_AUTHORED_SOURCE, "defaultMode": 0o444}} if is_account
                else {"persistentVolumeClaim": {"claimName": "authored-world-source", "readOnly": True}}
            )
            volumes.append({"name": "source", **source_volume})
            mounts.append({"name": "source", "mountPath": AUTHORED_SOURCE, "readOnly": True})
        if not is_account and actor_assignment_enabled:
            volumes.append({
                "name": ACTOR_CAPABILITY_CLAIM,
                "persistentVolumeClaim": {"claimName": ACTOR_CAPABILITY_CLAIM, "readOnly": True},
            })
            mounts.append({
                "name": ACTOR_CAPABILITY_CLAIM, "mountPath": ACTOR_OWNER_PATH, "readOnly": True,
            })
        container = {
            "name": workload,
            "image": images[workload],
            "imagePullPolicy": "Never",
            "restartPolicy": "Never",
            "env": env_rows,
            "volumeMounts": mounts,
            "ports": [{"name": "grpc", "containerPort": 6565}],
            "readinessProbe": {
                **(
                    {"tcpSocket": {"port": 6565}}
                    if is_account
                    else {"exec": {"command": list(FIRST_OPEN_READINESS_COMMAND)}}
                ),
                "periodSeconds": 2,
            },
            "resources": {"limits": {"memory": "960Mi", "cpu": "2"}, "requests": {"memory": "260Mi", "cpu": "150m"}},
            "securityContext": {
                "runAsUser": 0 if is_account else os.getuid(),
                "runAsGroup": 0 if is_account else 10001,
                "allowPrivilegeEscalation": False,
            },
        }
        spec = {
            "nodeName": node,
            "automountServiceAccountToken": False,
            "enableServiceLinks": False,
            "restartPolicy": "Always",
            "securityContext": {"fsGroup": ACCOUNT_SIGNER_READER_GID if is_account else 10001},
            "containers": [container],
            "volumes": volumes,
        }
        if is_account:
            for path in (
                "/pre-v1-fixtures/account-jwt-api",
                "/pre-v1-fixtures/api-token",
                "/pre-v1/pre-v1-account-entrypoint.sh",
            ):
                v = "obsolete-" + str(len(mounts))
                mounts.append({"name": v, "mountPath": path, "readOnly": True})
                volumes.append({"name": v, "emptyDir": {}})
            container["command"] = ["/bin/bash", "/pre-v1/pre-v1-account-entrypoint.sh"]
            volumes.append(
                {"name": "signer-bundle", "persistentVolumeClaim": {"claimName": "pre-v1-jwt-secret", "readOnly": True}}
            )
            mounts.append({"name": "signer-bundle", "mountPath": "/var/run/secrets/firemud/jwt", "readOnly": True})
            for setting, value in accounts.items():
                file = "binding.properties" if "binding" in setting else "keyring"
                objects.append(obj("v1", "Secret", setting, immutable=True, stringData={file: value}))
                volumes.append({"name": setting, "secret": {"secretName": setting, "defaultMode": 0o440}})
                path = setting if file == "binding.properties" else f"keyrings/{setting}"
                mounts.append({"name": setting, "mountPath": f"/pre-v1-fixtures/{path}", "readOnly": True})
        else:
            container["command"] = RECEIVER_COMMAND
            volumes.append({"name": RECEIVER_MARKER, "configMap": {"name": marker_name, "optional": True}})
            mounts.append({"name": RECEIVER_MARKER, "mountPath": RECEIVER_MOUNT, "readOnly": True})
            stage_protected_pod_uid(spec)
            _mount_catalog_output(spec, container)
            volumes.append({"name": "jwks", "configMap": {"name": "jwt-jwks", "defaultMode": 0o444}})
            mounts.append({"name": "jwks", "mountPath": "/var/run/secrets/firemud/jwks", "readOnly": True})
        deployment = obj(
            "apps/v1",
            "Deployment",
            workload,
            spec={
                "replicas": 1,
                "selector": {"matchLabels": labels},
                "template": {"metadata": {"labels": labels}, "spec": spec},
                "strategy": {"type": "Recreate"},
            },
        )
        if is_account:
            volumes.append({"name": "jwks", "configMap": {"name": "jwt-jwks", "defaultMode": 0o444}})
            mounts.append({"name": "jwks", "mountPath": "/var/run/secrets/firemud/jwks", "readOnly": True})
            _stage_account(deployment, stage)
        else:
            password = (home / "game-session/first-open-runtime.password").read_bytes().rstrip(b"\n")
            objects.append(stage_first_open_game_session_storage(deployment, password))
            mount_coordination_owner(deployment, os.getuid())
            objects.append(stage_installed_fixture_websocket(deployment, capability, fixture_leaf))
            container["ports"].append({"name": "fixture-wss", "containerPort": 8444})
        objects.extend(
            (
                deployment,
                obj(
                    "v1",
                    "Service",
                    workload,
                    spec={
                        "selector": labels,
                        "ports": [
                            {"name": "grpc", "port": 6565, "targetPort": 6565},
                            *([] if is_account else [{"name": "fixture-wss", "port": 8444, "targetPort": 8444}]),
                        ],
                    },
                ),
            )
        )
    (home / "env-digests.json").write_text(
        json.dumps(
            {
                service: hashlib.sha256(encoded(env).encode()).hexdigest()
                for service, env in literal_environments.items()
            }
        )
    )
    print(apply(*objects), end="")


def qualify_lineages(staged):
    if set(staged) != set(services):
        raise ValueError("Exact staged receiver pins are required")
    images = json.loads((home / "images.json").read_text())
    expected_envs = json.loads((home / "env-digests.json").read_text())
    scope = json.loads((home / "account-signer-scope.json").read_text())
    anchor, host = get("namespace", ns), get("node", node)
    node_container = json.loads(run(docker + ["inspect", "--type", "container", node]))[0]
    namespace_uid, node_uid = anchor["metadata"]["uid"], host["metadata"]["uid"]

    def observations(deadline=None):
        def observe(*args):
            if deadline is None:
                return get(*args)
            remaining = deadline - time.monotonic()
            request_ms = int(min(remaining, 25) * 1000)
            if request_ms <= 0:
                raise TimeoutError("Staged receiver observation deadline elapsed")
            command = [arg for arg in kube if not arg.startswith("--request-timeout=")]
            command += [f"--request-timeout={request_ms}ms", "get", *args, "-o", "json"]
            return json.loads(subprocess.check_output(command, timeout=min(remaining, 25)))

        result = {}
        for workload in services:
            dep = observe("-n", ns, "deployment", workload)
            if deadline is None:
                label = "firemud.dev/workload=" + workload
            else:
                match = dep["spec"]["selector"]["matchLabels"]
                label = ",".join(f"{key}={value}" for key, value in sorted(match.items()))
            (rset,) = [
                rs
                for rs in observe("-n", ns, "rs", "-l", label)["items"]
                if rs["spec"]["replicas"] == 1 and not rs["metadata"].get("deletionTimestamp")
            ]
            pods = receiver_pod_cohort(observe("-n", ns, "pods", "-l", label)["items"], strict=deadline is not None)
            result[workload] = dep, rset, pods
        return result

    found = wait_for_staged_receivers(
        observations, staged, exact_staged_receiver, seconds=15,
    )
    pins = {}
    for workload, (dep, rset, (pod,)) in found.items():
        (container,) = pod["status"]["containerStatuses"]
        pins[workload] = ReceiverPin(
            dep["metadata"]["uid"],
            dep["metadata"]["generation"],
            rset["metadata"]["name"],
            rset["metadata"]["uid"],
            dep["spec"]["selector"]["matchLabels"],
            rset["metadata"]["labels"]["pod-template-hash"],
            1,
            images[workload],
            expected_envs[workload],
            {pod["metadata"]["uid"]: (pod["status"]["podIP"], container["containerID"])},
            coordination_credential=True,
            first_open_credential=(workload == "game-session-service"),
            issuer_credential=(workload == "game-session-service" and issuer_bootstrap_enabled),
            initial_account_credential=(workload == "game-session-service" and initial_account_barrier_enabled),
            original_new_credential=(workload == "game-session-service" and original_new_enabled),
            final_admission_credential=(workload == "game-session-service" and final_admission_enabled),
            account_database_credential=(workload == "account-service"),
        )
    expected_deployments = frozenset(pin.deployment_uid for pin in pins.values())

    def held(namespace, host, deployment_uids):
        # The test owns the named isolated Kind process and the only administrator credentials.
        # The app has only its narrowly scoped projected TokenRequest role.
        current = json.loads(run(docker + ["inspect", "--type", "container", node]))[0]
        return (
            namespace == namespace_uid
            and host == node_uid
            and deployment_uids == expected_deployments
            and current["Id"] == node_container["Id"]
            and current["State"]["Running"]
        )

    def verify():
        return verify_receiver_lineages(
            ns,
            namespace_uid,
            get("namespace", ns),
            node,
            node_uid,
            get("node", node),
            pins,
            observations(),
            require_mutation_exclusion=held,
        )

    data = get("-n", ns, "configmap", "kube-root-ca.crt")["data"]["ca.crt"].encode()
    api = {
        **scope,
        "version": "account-jwt-jwks-api-binding/v1",
        "enabled": "true",
        "apiServerUrl": "https://kubernetes.default.svc:443",
        "tlsServerName": "kubernetes.default.svc",
        "servingCaPath": "/etc/firemud/account-jwt-api/serving-ca.pem",
        "servingCaSha256": hashlib.sha256(data).hexdigest(),
        "bearerTokenPath": "/var/run/secrets/firemud/account-jwt-api-token/token",
        "expectedApiUsername": "system:serviceaccount:dev:account-service",
    }
    api["bindingDigest"] = fixture["api_binding_digest"](api)
    verify()
    roles = kind_account_receiver_access(stage, pins, verify)
    for role in roles:
        meta = role["metadata"]
        api_target = ["-n", ns, role["kind"].lower(), meta["name"]]
        raw = run(kube + ["get", *api_target, "--ignore-not-found", "-o", "json"])
        if not raw:
            print(apply(role), end="")
            continue
        live = json.loads(raw)
        assert live["metadata"]["name"] == meta["name"]
        assert live["metadata"].get("namespace") == meta.get("namespace")
        if role["kind"] == "Role":
            meta.update(resourceVersion=live["metadata"]["resourceVersion"], uid=live["metadata"]["uid"])
            raw = "---\n" + json.dumps(role, sort_keys=True) + "\n"
            (home / "authored-receiver-rbac-replacement.yaml").write_text(raw)
            print(run(kube + ["replace", "-f", "-"], raw), end="")
        else:
            assert all(live[key] == value for key, value in role.items() if key != "metadata")
    trust, _trust_plan = render_staged_account_trust(
        stage,
        api,
        data,
        protected_api_digest=api["bindingDigest"],
        cluster_uid=scope["expectedClusterIncarnationUid"],
        namespace_uid=namespace_uid,
        receiver_pins=pins,
        leaf_spki_pins={workload: leaf_inputs(workload) for workload in services},
        jwks_uri=jwks_uri,
        verify_current_receivers=verify,
    )
    actual = verify()
    (gs,) = actual.staged_game_session.values()
    # Kubelet can widen local-volume filesystem group bits at mount time. Before
    # releasing the authentic staged process, restore the authored private mode
    # on the exact matching inode and re-observe the same real Pod.
    claim = get("-n", ns, "pvc", CATALOG_OUTPUT_CLAIM)
    volume = get("pv", claim["spec"]["volumeName"])
    catalog_native = "/var/lib/firemud-fixture/dev/runtime-catalog-output"
    catalog_mount = "/run/firemud-kind-runtime-catalog"
    assert volume["spec"]["local"]["path"] == catalog_native
    assert volume["spec"]["claimRef"]["uid"] == claim["metadata"]["uid"]
    assert claim["status"]["phase"] == "Bound"
    node_prefix = docker + ["exec", node]
    pod_prefix = kube + ["-n", ns, "exec", gs.name, "--"]
    stat = ["stat", "-c", "%d:%i:%u:%g:%a:%F"]
    original = run(node_prefix + stat + [catalog_native]).strip()
    assert original == run(pod_prefix + stat + [catalog_mount]).strip()
    owner, group, mode, entry_type = original.split(":")[2:]
    assert (owner, group, entry_type) == (str(os.getuid()), "10001", "directory")
    assert mode in {"2770", "2700", "700"}
    absence = run(node_prefix + ["sh", "-c", PRIOR_ABSENCE_PROBE, "catalog-absence", catalog_native])
    run(node_prefix + ["chmod", "00700", catalog_native])
    private = run(node_prefix + stat + [catalog_native]).strip()
    assert private == run(pod_prefix + stat + [catalog_mount]).strip()
    assert private.split(":")[:4] == original.split(":")[:4]
    assert private.split(":")[4:] == ["700", "directory"]
    assert verify().staged_game_session == actual.staged_game_session
    (home / "game-session-catalog-private-mount.json").write_text(
        json.dumps(
            {
                "podUid": gs.uid,
                "claimUid": claim["metadata"]["uid"],
                "volumeUid": volume["metadata"]["uid"],
                "mode": "0700",
                "priorAbsenceObserved": absence == "absent-directory-entry\n",
                "fixture": name,
                "runId": os.environ.get("GITHUB_RUN_ID"),
                "runAttempt": os.environ.get("GITHUB_RUN_ATTEMPT"),
                "containerIdentityDigest": "sha256:" + hashlib.sha256(
                    pins["game-session-service"].pods[gs.uid][1].encode("ascii")
                ).hexdigest(),
                "device": private.split(":")[0],
                "inode": private.split(":")[1],
            }
        )
    )
    print(apply(trust), end="")
    (home / "lineages.json").write_text(
        json.dumps(
            {
                service: {
                    "deployment_uid": pin.deployment_uid,
                    "replica_set_uid": pin.replica_set_uid,
                    "pods": pin.pods,
                    "image": pin.image,
                    "env_digest": pin.literal_env_sha256,
                    **({"readiness_command": list(gs.readiness_command)} if service == "game-session-service" else {}),
                }
                for service, pin in pins.items()
            },
            indent=2,
        )
    )


def release_game_session():
    """Release the pinned receiver once real Account prepublication is mounted."""
    pins = json.loads((home / "lineages.json").read_bytes())

    def pinned_pod(workload):
        pin = pins[workload]
        [(pod_uid, (pod_ip, container_id))] = pin["pods"].items()
        [pod] = [
            live
            for live in get("-n", ns, "pods", "-l", f"firemud.dev/workload={workload}")["items"]
            if live["metadata"]["uid"] == pod_uid
        ]
        [container] = pod["status"]["containerStatuses"]
        [replica] = pod["metadata"]["ownerReferences"]
        deployment = get("-n", ns, "deployment", workload)
        assert deployment["metadata"]["uid"] == pin["deployment_uid"]
        assert replica["uid"] == pin["replica_set_uid"] and replica["controller"]
        assert pod["status"]["podIP"] == pod_ip and not pod["metadata"].get("deletionTimestamp")
        assert pod["spec"]["nodeName"] == node and pod["spec"]["containers"][0]["image"] == pin["image"]
        assert container["containerID"] == container_id and container["state"].get("running") is not None
        return pod

    account = pinned_pod("account-service")
    gs = pinned_pod("game-session-service")
    assert account["status"]["containerStatuses"][0]["ready"]
    published = get("-n", ns, "configmap", "jwt-jwks")["data"]["jwks.json"]
    assert json.loads(published)["keys"], "Account has not prepublished its real fixture signer"
    pod_name = gs["metadata"]["name"]
    exec_pod = kube + ["-n", ns, "exec", pod_name, "--"]
    native = "/var/lib/firemud-fixture/dev/initial-login-coordination-hold"
    expected = run(docker + ["exec", node, "stat", "-c", "%d:%i:%u:%a", native]).strip()
    assert expected == run(exec_pod + ["stat", "-c", "%d:%i:%u:%a", "/run/firemud-kind-coordination"]).strip()
    assert expected.split(":")[2:] == [str(os.getuid()), "700"]
    # The API may publish the key before the kubelet refreshes the projected file.
    deadline = time.monotonic() + 135
    while (remaining := deadline - time.monotonic()) > 0:
        observed = run(exec_pod + ["cat", "/var/run/secrets/firemud/jwks/jwks.json"], timeout=min(25, remaining))
        if time.monotonic() >= deadline:
            continue
        if observed == published:
            break
        time.sleep(max(0, min(2, deadline - time.monotonic())))
    else:
        raise RuntimeError("The pinned Game Session Pod has not received Account's prepublication")
    print("The pinned Game Session Pod observed Account's published JWKS.", file=sys.stderr)
    assert get("-n", ns, "configmap", "jwt-jwks")["data"]["jwks.json"] == published
    assert get("-n", ns, "pod", pod_name)["metadata"]["uid"] == gs["metadata"]["uid"]
    require_game_session_owner_listeners(exec_pod)
    assert pinned_pod("account-service")["status"]["containerStatuses"][0]["ready"]
    marker = obj(
        "v1",
        "ConfigMap",
        marker_name,
        immutable=True,
        data={"pod-ip": gs["status"]["podIP"], "pod-uid": gs["metadata"]["uid"]},
    )
    print(apply(marker), end="")
    print("Published the startup marker for the pinned Game Session Pod.", file=sys.stderr)
    observe_game_session_start(gs, exec_pod, marker["data"])


def require_game_session_owner_listeners(exec_pod):
    # Game Session captures the installed owner catalogs during application startup.
    # Check the Service routes from its held Pod before releasing that startup.
    for owner in (
        "world-management-service",
        "entity-management-service",
        "automation-scripting-service",
        "social-groups-service",
        "account-service",
    ):
        try:
            run(exec_pod + ["env", "WAITFORIT_TIMEOUT=15", "/usr/local/bin/wait-for-it.sh", owner, "6565"])
        except (RuntimeError, subprocess.TimeoutExpired) as error:
            pods = get("-n", ns, "pods", "-l", f"firemud.dev/workload={owner}")
            for pod in pods["items"]:
                for status in pod["status"].get("containerStatuses", []):
                    report_startup_failure(owner, pod["metadata"]["name"], status)
            raise RuntimeError(f"The held Game Session Pod could not reach the installed {owner} listener") from error
    print("The pinned Game Session Pod reached each installed startup owner listener.", file=sys.stderr)


def observe_game_session_start(staged, exec_pod, marker):
    name = staged["metadata"]["name"]
    initial = staged["status"]["containerStatuses"][0]["containerID"]

    def receiver_status(timeout):
        current = get("-n", ns, "pod", name, timeout=timeout)
        [status] = current["status"]["containerStatuses"]
        if (
            current["metadata"]["uid"] != marker["pod-uid"]
            or current["metadata"].get("deletionTimestamp")
            or current["status"].get("podIP") != marker["pod-ip"]
            or status.get("containerID") != initial
        ):
            raise RuntimeError("The staged Game Session receiver changed during startup")
        if "running" not in status["state"]:
            report_startup_failure("Game Session", name, status)
            raise RuntimeError("The released Game Session receiver stopped during startup")
        return status

    status = staged["status"]["containerStatuses"][0]
    deadline = time.monotonic() + 135
    while (remaining := deadline - time.monotonic()) > 0:
        status = receiver_status(min(25, remaining))
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            continue
        probe = subprocess.run(
            exec_pod
            + [
                "/bin/sh",
                "-ec",
                'test "$(cat "$1/pod-ip")" = "$2" && test "$(cat "$1/pod-uid")" = "$3"',
                "--",
                RECEIVER_MOUNT,
                marker["pod-ip"],
                marker["pod-uid"],
            ],
            check=False,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
            timeout=min(12, remaining),
        )
        if probe.returncode == 0 and time.monotonic() < deadline:
            print("The pinned Game Session Pod observed its startup marker.", file=sys.stderr)
            break
        time.sleep(max(0, min(2, deadline - time.monotonic())))
    else:
        report_startup_failure("Game Session", name, status)
        raise RuntimeError("The Game Session startup marker did not reach the pinned Pod")

    deadline = time.monotonic() + 170
    while (remaining := deadline - time.monotonic()) > 0:
        status = receiver_status(min(25, remaining))
        if status["ready"] and time.monotonic() < deadline:
            return
        time.sleep(max(0, min(2, deadline - time.monotonic())))
    report_startup_failure("Game Session", name, status)
    raise RuntimeError("The pinned Game Session receiver did not become ready after observing its startup marker")


def report_startup_failure(workload, name, status):
    print(
        f"{workload} state: {sorted(status['state'])}, "
        f"exit code: {status['state'].get('terminated', {}).get('exitCode')}, "
        f"OOM killed: {status['state'].get('terminated', {}).get('reason') == 'OOMKilled'}",
        file=sys.stderr,
    )
    # Raw application messages can contain run-owned credentials. Retain types only.
    try:
        logs = subprocess.run(
            kube + ["-n", ns, "logs", name, "--tail=120", "--limit-bytes=32768"],
            check=False,
            capture_output=True,
            text=True,
            timeout=12,
        )
    except subprocess.TimeoutExpired:
        print(f"{workload} startup log collection timed out.", file=sys.stderr)
        return
    error_types = re.findall(r"(?:Caused by: |^)([a-z][\w.$]*(?:Exception|Error))(?=[:\s])", logs.stdout, re.MULTILINE)
    if error_types:
        print(f"{workload} startup error types: " + ", ".join(dict.fromkeys(error_types)), file=sys.stderr)


def materializer():
    tls = roots / "account-jwt-materializer"
    live = json.loads((home / "lineages.json").read_bytes())
    [(account_uid, (account_ip, account_container))] = live["account-service"]["pods"].items()
    account_pods = get("-n", ns, "pods", "-l", "firemud.dev/workload=account-service")["items"]
    [account] = [pod for pod in account_pods if pod["metadata"]["uid"] == account_uid]
    assert account["status"]["podIP"] == account_ip
    assert account["status"]["containerStatuses"][0]["containerID"] == account_container
    credentials = {
        "tls.crt": (tls / "tls.crt").read_text(),
        "tls.key": (tls / "tls.key").read_text(),
        "ca.crt": read("ca.crt"),
    }
    pod = obj(
        "v1",
        "Pod",
        "account-jwt-materializer",
        spec={
            "nodeName": node,
            "automountServiceAccountToken": False,
            "enableServiceLinks": False,
            "restartPolicy": "Never",
            "containers": [
                {
                    "name": "materializer",
                    "image": json.loads((home / "signer-materializer-image.json").read_text())["runtimeRef"],
                    "imagePullPolicy": "Never",
                    "args": [
                        f"--account={account_ip}:6565",
                        "--server-name=account-service",
                        "--protos=/protos",
                        "--cert=/credentials/tls.crt",
                        "--key=/credentials/tls.key",
                        "--ca=/credentials/ca.crt",
                        "--secret-dir=/secret",
                    ],
                    "env": [{"name": "FIREMUD_PRE_V1_SIGNER_READER_GID", "value": str(ACCOUNT_SIGNER_READER_GID)}],
                    "readinessProbe": {
                        "exec": {"command": ["test", "-f", "/tmp/firemud-signer-promoted"]},
                        "periodSeconds": 2,
                    },
                    "securityContext": {"allowPrivilegeEscalation": False},
                    "volumeMounts": [
                        {"name": "credentials", "mountPath": "/credentials", "readOnly": True},
                        {"name": "signer", "mountPath": "/secret"},
                    ],
                }
            ],
            "volumes": [
                {"name": "credentials", "secret": {"secretName": "materializer-credentials", "defaultMode": 0o400}},
                {"name": "signer", "persistentVolumeClaim": {"claimName": "pre-v1-jwt-secret"}},
            ],
        },
    )
    print(apply(obj("v1", "Secret", "materializer-credentials", immutable=True, stringData=credentials), pod), end="")


def deliver():
    def sql(query):
        return run(
            kube
            + [
                "-n",
                ns,
                "exec",
                "postgres",
                "--",
                "psql",
                "-X",
                "-q",
                "-t",
                "-A",
                "-v",
                "ON_ERROR_STOP=1",
                "-U",
                "postgres",
                "-d",
                "account_service",
                "-c",
                "BEGIN READ ONLY; SET LOCAL search_path TO account_service; " + query + "; COMMIT;",
            ]
        ).strip()

    row = sql("""
      SELECT row_to_json(plan) FROM (
        SELECT rotation_operation_id AS operation_id, plan_digest, not_before_epoch_seconds,
               expires_at_epoch_seconds, validator_inventory_complete, target_generation
        FROM account_jwt_readiness_probe_plans
        ORDER BY created_at DESC LIMIT 1
      ) plan""")
    if not row:
        raise RuntimeError("Account has not yet committed the signer plan")
    plan = json.loads(row)
    if not plan["validator_inventory_complete"] or not (
        plan["not_before_epoch_seconds"] <= time.time() < plan["expires_at_epoch_seconds"]
    ):
        raise RuntimeError("Current Account plan has not reached the authorized probe window")
    (home / "consumed-plan.json").write_text(json.dumps(plan, indent=2))

    (pod,) = [
        item
        for item in get("-n", ns, "pod", "-l", "firemud.dev/workload=account-service")["items"]
        if not item["metadata"].get("deletionTimestamp") and item["status"].get("phase") == "Running"
    ]
    name = pod["metadata"]["name"]
    assert pod["metadata"]["namespace"] == ns and pod["spec"]["nodeName"] == node
    before = (pod["metadata"]["uid"], pod["status"]["containerStatuses"][0]["containerID"])
    saved_lineages = json.loads((home / "lineages.json").read_bytes())
    [(account_uid, (account_ip, account_container))] = saved_lineages["account-service"]["pods"].items()
    if before != (account_uid, account_container) or pod["status"]["podIP"] != account_ip:
        raise RuntimeError("The authenticated Account receiver does not match its qualified lineage")
    with (home / "harness-port-forward.log").open("w") as log:
        forward = subprocess.Popen(
            kube + ["-n", ns, "port-forward", "--address", "127.0.0.1", f"pod/{name}", ":6565"],
            stdout=log,
            stderr=log,
        )
        forward_failed = False
        try:
            port = None
            for _ in range(40):
                for line in (home / "harness-port-forward.log").read_text().splitlines():
                    if line.startswith("Forwarding from 127.0.0.1:"):
                        port = line.split(":", 1)[1].split()[0]
                if port:
                    break
                if forward.poll() is not None:
                    raise RuntimeError("Exact Account Pod port-forward exited")
                time.sleep(0.25)
            if not port:
                raise RuntimeError("Exact Account Pod listener could not be forwarded")
            signer_image = json.loads((home / "signer-materializer-image.json").read_bytes())["localRef"]
            identity = roots / "account-jwt-readiness-harness"
            certificate = identity / "ca.crt"
            if not certificate.exists():
                raise RuntimeError("The protected readiness harness has no local CA")
            local_python = os.environ.get("FIREMUD_INSTALLED_SMOKE_GRPC_PYTHON")
            if local_python:
                command = [
                    str(Path(local_python).absolute()),
                    str(Path(__file__).with_name("kind_smoke_signer_delivery.py")),
                    "--identity-dir",
                    str(identity),
                ]
            else:
                command = [
                    *docker,
                    "run",
                    "--rm",
                    "--pull=never",
                    "--network",
                    "host",
                    "--mount",
                    f"type=bind,src={identity},dst=/fixture-readiness-tls,readonly",
                    "--entrypoint",
                    "python3",
                    signer_image,
                    "/deliver-readiness.py",
                ]
            try:
                subprocess.run(
                    [*command, "--port", port, "--plan", f"{plan['operation_id']}:{plan['plan_digest']}"],
                    check=True,
                    timeout=65,
                )
            except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
                report_readiness_delivery_failure(sql, plan, name, before)
                raise
            account = get("-n", ns, "pod", name)
            after = (account["metadata"]["uid"], account["status"]["containerStatuses"][0]["containerID"])
            if after != before or forward.poll() is not None:
                raise RuntimeError("The authenticated Account receiver changed during plan delivery")
        except BaseException:
            forward_failed = True
            raise
        finally:
            try:
                if forward.poll() is None:
                    forward.terminate()
                    try:
                        forward.wait(timeout=5)
                    except subprocess.TimeoutExpired:
                        forward.kill()
                        forward.wait(timeout=5)
            except (OSError, subprocess.SubprocessError):
                if not forward_failed:
                    raise
                try:
                    print("Account readiness forward cleanup unconfirmed.", file=sys.stderr)
                except (OSError, ValueError):
                    pass

    # Retained plans from earlier rotations are not receipts for this delivery.
    receipt = sql(f"""
      SELECT COALESCE(json_agg(row_to_json(probe)), '[]'::json)
      FROM (SELECT rotation_operation_id, validator_id, token_profile, probe_kind, state, verified_kid,
                   validator_instance_id, validator_peer_spki_sha256, verification_receipt_sha256
            FROM account_jwt_readiness_probe_entries
            WHERE rotation_operation_id = '{UUID(plan["operation_id"])}'
            ORDER BY validator_id, token_profile, probe_kind) probe
    """)
    (home / "readiness-receipts.json").write_text(receipt + "\n")
    rows = json.loads(receipt)
    if (
        not rows
        or any(
            row["rotation_operation_id"] != plan["operation_id"] or not row["verification_receipt_sha256"]
            for row in rows
        )
        or {row["validator_id"] for row in rows} != set(services)
    ):
        raise RuntimeError("The authenticated delivery did not retain both real validator receipts")


def readiness_failure_details(logs):
    """Keep only Account's bounded failure fields, never arbitrary log contents."""
    return list(dict.fromkeys(re.findall(
        r"Installed readiness ((?:delivery failed phase=[a-z-]+ error=[A-Za-z][A-Za-z0-9_.$]+)"
        r"|(?:probe failed validator=[a-z-]+ status=[A-Za-z_]+ elapsed_ms=[0-9]+))", logs)))


def report_readiness_delivery_failure(sql, plan, name, before):
    operation = UUID(plan["operation_id"])
    digest = plan["plan_digest"]
    if not re.fullmatch(r"[0-9a-f]{64}", digest):
        return
    try:
        progress = sql(f"""
          SELECT json_build_object(
            'claimed', EXISTS (SELECT 1 FROM account_jwt_readiness_delivery_claims
                                WHERE rotation_operation_id = '{operation}' AND plan_digest = '{digest}'),
            'entries', COALESCE(json_agg(state_counts), '[]'::json))
          FROM (SELECT validator_id, probe_kind, state, count(*) AS entries,
                       count(signing_attempted_at_epoch_seconds) AS signing_attempts,
                       count(verification_receipt_sha256) AS receipts
                FROM account_jwt_readiness_probe_entries
                WHERE rotation_operation_id = '{operation}'
                GROUP BY validator_id, probe_kind, state
                ORDER BY validator_id, probe_kind, state) state_counts""")
        print(f"Account readiness delivery progress: {progress}", file=sys.stderr)
    except (RuntimeError, subprocess.TimeoutExpired):
        print("Account readiness delivery progress was unavailable.", file=sys.stderr)

    try:
        current = get("-n", ns, "pod", name)
        [container] = current["status"].get("containerStatuses") or [{}]
        if (current["metadata"]["uid"], container.get("containerID")) != before:
            print("The exact Account receiver changed during readiness delivery.", file=sys.stderr)
            return
        logs = run(kube + ["-n", ns, "logs", name, "--since=2m", "--tail=400"])
        for detail in readiness_failure_details(logs):
            print(f"Account readiness {detail}", file=sys.stderr)
    except (RuntimeError, subprocess.TimeoutExpired):
        print("The exact Account readiness failure log was unavailable.", file=sys.stderr)


if __name__ == "__main__":
    if sys.argv[3] == "init":
        raise ValueError("Factory inputs have their own owned setup")
    elif sys.argv[3] == "apply":
        apply_receivers()
    elif sys.argv[3] == "qualify":
        qualify_lineages(json.loads(sys.argv[4]))
    elif sys.argv[3] == "materializer":
        materializer()
    elif sys.argv[3] == "release-game-session":
        release_game_session()
    elif sys.argv[3] == "deliver":
        deliver()
