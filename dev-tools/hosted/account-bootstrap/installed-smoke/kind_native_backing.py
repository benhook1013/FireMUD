"""Single-run native backing stages for the normal FireMUD Kind smoke.

The caller owns creation and teardown of the isolated Kind cluster. Supply its
retained identities from creation, never discover a replacement cluster.
"""

from __future__ import annotations

import hashlib
import json
import os
import re
import secrets
import stat
import subprocess
import sys
import tempfile
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import TYPE_CHECKING
from uuid import UUID, uuid4

from kind_smoke_scope import DOCKER_ARGV_PREFIX

if TYPE_CHECKING:
    from kind_coordination_live_readback import RedisMemberPin
    from kind_coordination_tls import CoordinationTransport, OwnerProbeInput, RunScope


@dataclass(frozen=True)
class InstalledCoordination:
    receipt: dict
    transport: CoordinationTransport = field(repr=False)
    owner: OwnerProbeInput = field(repr=False)
    run_scope: RunScope
    members: dict[str, RedisMemberPin]
    endpoint: dict
    endpoint_slice_uid: str


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def uid(value):
    parsed = UUID(value)
    require(parsed.int and value == str(parsed), "Expected an exact nonzero Kubernetes UID")
    return value


def absolute(path):
    candidate = Path(path)
    require(
        candidate.is_absolute() and candidate.resolve(strict=True) == candidate,
        "Expected an existing canonical absolute path",
    )
    return candidate


def run(command, body=None, *, timeout=50):
    from kind_serial_hold import post_open_read_seconds

    result = subprocess.run(command, input=body, text=True, capture_output=True,
                            timeout=post_open_read_seconds(timeout), check=False)
    post_open_read_seconds(timeout)
    require(not result.returncode, f"Scoped {command[0]} operation failed ({result.returncode})")
    return result.stdout


def write_private(path, contents):
    if isinstance(contents, str):
        contents = contents.encode()
    with os.fdopen(os.open(path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o600), "wb") as handle:
        handle.write(contents)
        handle.flush()
        os.fsync(handle.fileno())


class KindBacking:
    def __init__(self, repo, artifacts, *, cluster, cluster_uid, namespace_uid, node_uid, docker_node_id):
        self.repo = absolute(repo)
        self.artifacts = absolute(artifacts)
        self.cluster = cluster
        self.node = cluster + "-control-plane"
        require(re.fullmatch(r"[a-z0-9][a-z0-9-]{0,23}[a-z0-9]", cluster), "Invalid Kind run name")
        require(re.fullmatch(r"[0-9a-f]{64}", docker_node_id), "Expected the full retained Docker node ID")
        require(len({uid(cluster_uid), uid(namespace_uid), uid(node_uid)}) == 3, "Aliased Kind scope UIDs")
        self.cluster_uid, self.namespace_uid, self.node_uid = cluster_uid, namespace_uid, node_uid
        self.docker_node_id = docker_node_id
        for path in (self.artifacts, self.artifacts / "kubeconfig"):
            meta = path.lstat()
            require(
                meta.st_uid == os.geteuid() and not stat.S_IMODE(meta.st_mode) & 0o077,
                "Artifact directory and kubeconfig must be private",
            )
            require(
                stat.S_ISDIR(meta.st_mode) if path == self.artifacts else stat.S_ISREG(meta.st_mode),
                "Artifact directory and kubeconfig must have their expected file types",
            )
        self.kube = [
            "kubectl",
            "--kubeconfig",
            str(self.artifacts / "kubeconfig"),
            "--context",
            "kind-" + cluster,
            "-n",
            "dev",
            "--request-timeout=30s",
        ]
        self.dock = [*DOCKER_ARGV_PREFIX, "exec", "-i", docker_node_id]
        self.ctr = self.dock + ["ctr", "-n", "k8s.io"]
        tools = self.repo / "dev-tools/hosted/account-bootstrap"
        require(tools.is_dir(), "Missing canonical Kind bootstrap modules")
        sys.path.insert(0, str(tools))
        self.check_scope()

    def get(self, kind, name, *, cap_timeout=None):
        options = {} if cap_timeout is None else {"timeout": cap_timeout(50)}
        return json.loads(run(self.kube + ["get", kind, name, "-o", "json"], **options))

    def get_list(self, resource, *, cap_timeout=None):
        groups = {"pods": "/api/v1", "endpointslices": "/apis/discovery.k8s.io/v1"}
        options = {} if cap_timeout is None else {"timeout": cap_timeout(50)}
        return json.loads(run(self.kube + ["get", "--raw", f"{groups[resource]}/namespaces/dev/{resource}"], **options))

    def check_scope(self, *, cap_timeout=None, read_identities=None):
        options = {} if cap_timeout is None else {"timeout": cap_timeout(50)}
        node = json.loads(run([*DOCKER_ARGV_PREFIX, "inspect", "--type", "container", self.docker_node_id], **options))
        require(
            len(node) == 1
            and node[0]["Id"] == self.docker_node_id
            and node[0]["Name"] == "/" + self.node
            and node[0]["State"]["Running"]
            and node[0]["Config"]["Labels"].get("io.x-k8s.kind.cluster") == self.cluster
            and node[0]["Config"]["Labels"].get("io.x-k8s.kind.role") == "control-plane",
            "Run-owned Kind Docker node changed",
        )
        if read_identities is None:
            from kind_serial_hold import parallel_current_reads

            read_options = {} if cap_timeout is None else {"cap_timeout": cap_timeout}
            observed = parallel_current_reads(
                anchor=lambda: self.get("namespace", "kube-system", **read_options),
                namespace=lambda: self.get("namespace", "dev", **read_options),
                native=lambda: self.get("node", self.node, **read_options),
            )
            anchor, namespace, native = (observed[key] for key in ("anchor", "namespace", "native"))
        else:
            anchor, namespace, native = read_identities()
        for actual, name, expected in (
            (anchor, "kube-system", self.cluster_uid),
            (namespace, "dev", self.namespace_uid),
            (native, self.node, self.node_uid),
        ):
            meta = actual["metadata"]
            require(
                meta["name"] == name and uid(meta["uid"]) == expected and not meta.get("deletionTimestamp"),
                "Retained native Kubernetes identity changed",
            )
        require(
            namespace["status"]["phase"] == "Active"
            and anchor["status"]["phase"] == "Active"
            and native["metadata"]["labels"]["kubernetes.io/hostname"] == self.node,
            "Kind scope is inactive or node affinity changed",
        )

    def observe_bind(self, host, target, owner, *, readonly=False):
        host = absolute(host)
        identity = host.stat()
        require(
            stat.S_ISDIR(identity.st_mode) and stat.S_IMODE(identity.st_mode) == 0o700 and identity.st_uid == owner,
            "Hold directory must be private and owned by its consumer",
        )
        mounts = json.loads(
            run([*DOCKER_ARGV_PREFIX, "inspect", "--type", "container", self.docker_node_id, "--format", "{{json .Mounts}}"])
        )
        match = [mount for mount in mounts if mount["Destination"] == target]
        require(
            len(match) == 1
            and match[0]["Type"] == "bind"
            and match[0]["Source"] == str(host)
            and (not readonly or match[0]["RW"] is False),
            "Kind node hold bind differs",
        )
        actual = run(self.dock + ["stat", "-c", "%i:%u:%a", target]).strip()
        require(actual == f"{identity.st_ino}:{owner}:700", "Kind node hold inode identity differs")

    def create(self, objects, manifest=None):
        objects = tuple(objects)
        if manifest:
            # Retain the full applied bytes only in this private run directory.
            # None of these staged inputs are uploaded as CI artifacts.
            write_private(manifest, "".join("---\n" + json.dumps(obj, sort_keys=True) + "\n" for obj in objects))
        result = {}
        for obj in objects:
            name = obj["metadata"]["name"]
            result[obj["kind"], name] = uid(
                run(self.kube + ["create", "-f", "-", "-o", "jsonpath={.metadata.uid}"], json.dumps(obj)).strip()
            )
        return result

    def new_directory(self, path, owner, group, mode):
        run(self.dock + ["test", "!", "-e", path])
        run(self.dock + ["test", "!", "-L", path])
        run(self.dock + ["install", "-d", "-m", mode, "-o", str(owner), "-g", str(group), path])
        observed = run(self.dock + ["stat", "-c", "%d:%i:%u:%g:%a", path]).strip()
        require(observed.endswith(f":{owner}:{group}:{mode.lstrip('0')}"), "Node backing ownership differs")
        return observed

    def bound(self, backing, created):
        result = {}
        for pv, claim in backing:
            name, volume = claim["metadata"]["name"], pv["metadata"]["name"]
            run(self.kube + ["wait", "--for=jsonpath={.status.phase}=Bound", "--timeout=35s", "pvc/" + name])
            live_claim = self.get("pvc", name)
            live_pv = self.get("pv", volume)
            claim_uid, pv_uid = created["PersistentVolumeClaim", name], created["PersistentVolume", volume]
            expected = pv["spec"]
            live = live_pv["spec"]
            ref = live["claimRef"]
            for obj, expected_uid in ((live_claim, claim_uid), (live_pv, pv_uid)):
                require(
                    obj["metadata"]["uid"] == expected_uid
                    and not obj["metadata"].get("deletionTimestamp")
                    and obj["status"]["phase"] == "Bound",
                    "Static backing UID or phase changed",
                )
            require(
                live_claim["metadata"]["namespace"] == "dev"
                and all(live_claim["spec"].get(key) == value for key, value in claim["spec"].items())
                and live.keys() == expected.keys()
                and all(live[key] == value for key, value in expected.items() if key != "claimRef")
                and (ref.get("namespace"), ref.get("name"), ref.get("uid")) == ("dev", name, claim_uid),
                "Run-owned static Local PV binding differs",
            )
            result[name] = {
                "claimUid": claim_uid,
                "pvUid": pv_uid,
                "volumeName": volume,
                "nodePath": expected["local"]["path"],
            }
        return result

    def ready_pod(self, name, expected_uid, image):
        run(self.kube + ["wait", "--for=condition=Ready", "pod/" + name, "--timeout=85s"], timeout=100)
        return self.check_pod(name, expected_uid, image)

    def check_pod(self, name, expected_uid, image):
        pod = self.get("pod", name)
        meta, spec, status = pod["metadata"], pod["spec"], pod["status"]
        (container,) = spec["containers"]
        (current,) = status["containerStatuses"]
        require(
            meta["uid"] == expected_uid
            and meta["name"] == name
            and meta["namespace"] == "dev"
            and not meta.get("deletionTimestamp")
            and not meta.get("ownerReferences")
            and spec["nodeName"] == self.node
            and spec["restartPolicy"] == "Never"
            and spec["automountServiceAccountToken"] is False
            and container["image"] == image
            and current["name"] == container["name"]
            and current["ready"]
            and current["restartCount"] == 0,
            "Run-owned backing Pod identity, readiness or image changed",
        )
        return pod

    def receipt(self, name, body):
        write_private(self.artifacts / name, json.dumps(body, indent=2) + "\n")
        return body


def install_world_backing(scope, *, world_hold, coordination_hold, coordination_owner_uid=None):
    from kind_shared_backing import (
        ACCOUNT_SIGNER_READER_GID,
        ACTOR_CAPABILITY_CLAIM,
        CATALOG_OUTPUT_CLAIM,
        COORDINATION_HOLD_CLAIM,
        ENTITY_WRITER_CLAIM,
        declarations,
    )
    from kind_world_socket_backing import CLAIM_NAME, NODE_SOCKET_DIR, world_socket_backing

    scope.check_scope()
    owner_uid = os.geteuid()
    scope.observe_bind(world_hold, NODE_SOCKET_DIR, owner_uid)
    run(scope.dock + ["test", "!", "-e", NODE_SOCKET_DIR + "/expected-digest"])
    hold_uid = owner_uid if coordination_owner_uid is None else coordination_owner_uid
    require(type(hold_uid) is int and 0 < hold_uid < 2**31, "Expected a nonroot Coordination hold owner")
    backing = {
        "authored-world-source": (10001, 10001, "0700"),
        "pre-v1-jwt-secret": (0, ACCOUNT_SIGNER_READER_GID, "0750"),
        CATALOG_OUTPUT_CLAIM: (hold_uid, 10001, "0700"),
        COORDINATION_HOLD_CLAIM: (hold_uid, hold_uid, "0700"),
    }
    actor_assignment = os.environ.get("FIREMUD_SMOKE_INSTALLED_ACTOR_ASSIGNMENT") == "true"
    actor_binds = {ACTOR_CAPABILITY_CLAIM: "actor-owner", ENTITY_WRITER_CLAIM: "actor-writer"} if actor_assignment else {}
    pairs = tuple(
        pair
        for pair in declarations("dev", scope.node, catalog_output=True, coordination_hold=True,
                                 actor_assignment=actor_assignment)
        if pair[1]["metadata"]["name"] in backing or pair[1]["metadata"]["name"] in actor_binds
    )
    for pv, claim in pairs:
        name = claim["metadata"]["name"]
        path = pv["spec"]["local"]["path"]
        if name == COORDINATION_HOLD_CLAIM:
            scope.observe_bind(coordination_hold, path, hold_uid, readonly=True)
            run(scope.dock + ["test", "!", "-e", path + "/expected-digest"])
        elif name in actor_binds:
            scope.observe_bind(scope.artifacts / actor_binds[name], path, owner_uid, readonly=True)
        else:
            scope.new_directory(path, *backing[name])
    pairs = (world_socket_backing("dev", scope.node, enabled=True), *pairs)
    ids = scope.create(
        (obj for pair in pairs for obj in pair), scope.artifacts / "authored-world-and-shared-backing.yaml"
    )
    bindings = scope.bound(pairs, ids)
    scope.check_scope()
    return scope.receipt(
        "world-backing-receipt.json",
        {
            **bindings[CLAIM_NAME],
            "nodeUid": scope.node_uid,
            "namespaceUid": scope.namespace_uid,
            "ownerUid": owner_uid,
            "claims": bindings,
        },
    )


def _image_refs(scope):
    rows = run(scope.ctr + ["images", "ls"]).splitlines()[1:]
    return {name: (media, digest) for name, media, digest, *_ in map(str.split, rows)}


def _content(scope, digest):
    require(bool(re.fullmatch(r"sha256:[0-9a-f]{64}", digest)), "Invalid OCI digest")
    raw = run(scope.ctr + ["content", "get", digest])
    require("sha256:" + hashlib.sha256(raw.encode()).hexdigest() == digest, "Retained OCI digest differs")
    return json.loads(raw)


def _postgres_image(scope, tag, image_id):
    require(
        bool(re.fullmatch(r"[a-z0-9][a-z0-9_.-]+:[a-zA-Z0-9_.-]+", tag)),
        "Expected a local library image tag for PostgreSQL",
    )
    require(
        bool(re.fullmatch(r"sha256:[0-9a-f]{64}", image_id))
        and run([*DOCKER_ARGV_PREFIX, "image", "inspect", tag, "--format", "{{.Id}}"]).strip() == image_id,
        "POSTGRES local config ID differs from the requested image",
    )
    from kind_smoke_images import _import_owned_archive, image_chain

    export = subprocess.Popen([*DOCKER_ARGV_PREFIX, "save", tag], stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
    _import_owned_archive(
        export, scope.ctr + ["images", "import", "--digests", "-"],
        import_timeout=130, export_timeout=20, check=False, stderr=subprocess.DEVNULL,
        error="Run-owned PostgreSQL image import failed",
    )

    refs = _image_refs(scope)
    source = "docker.io/library/" + tag
    _, original = refs[source]
    chain, platform, config = image_chain(scope.ctr, original)
    require(image_id in (*chain, config), "Imported PostgreSQL does not match the local image")
    image = f"docker.io/library/firemud-run-owned-postgres@{original}"
    if image not in refs:
        run(scope.ctr + ["images", "tag", source, image])
    require(_image_refs(scope)[image][1] == original, "PostgreSQL OCI alias changed")
    for alias, (_, digest) in refs.items():
        normalized = "docker.io/library/" + alias
        if alias.startswith("import-") and normalized not in refs and digest in chain:
            run(scope.ctr + ["images", "tag", alias, normalized])
    return image, original, platform


def install_postgres(scope, *, image_tag, image_id, game_session_migration=None, include_game_logic=False):
    scope.check_scope()
    image, image_index, manifest_digest = _postgres_image(scope, image_tag, image_id)
    uid_pg, gid_pg = (
        int(
            run(
                [
                    *DOCKER_ARGV_PREFIX,
                    "run",
                    "--rm",
                    "--pull=never",
                    "--network",
                    "none",
                    "--entrypoint",
                    "id",
                    image_id,
                    option,
                    "postgres",
                ]
            ).strip()
        )
        for option in ("-u", "-g")
    )
    require(uid_pg > 0 and gid_pg > 0, "Expected a nonroot PostgreSQL filesystem owner")
    path = "/var/lib/firemud-fixture/dev/postgres"
    mounted = scope.new_directory(path, uid_pg, gid_pg, "0700")
    password = secrets.token_hex(24)
    owners = {
        name: secrets.token_hex(24)
        for name in (
            "account_service",
            "automation_scripting_service",
            "entity_management_service",
            "game_design_service",
            "game_session_service",
            "social_groups_service",
            "world_management_service",
        )
    }
    if include_game_logic:
        owners["game_logic_service"] = secrets.token_hex(24)
    write_private(
        scope.artifacts / "database-credentials.json", json.dumps({"postgres": password, "owners": owners}) + "\n"
    )
    labels = {"app.kubernetes.io/name": "postgres"}
    bind = {"accessModes": ["ReadWriteOnce"], "storageClassName": "firemud-fixture-static", "volumeMode": "Filesystem"}

    def obj(kind, name, **fields):
        return {"apiVersion": "v1", "kind": kind, "metadata": {"name": name, "namespace": "dev"}, **fields}

    backing = (
        {
            "apiVersion": "v1",
            "kind": "PersistentVolume",
            "metadata": {"name": "dev-authentic-postgres"},
            "spec": {
                **bind,
                "persistentVolumeReclaimPolicy": "Retain",
                "local": {"path": path},
                "capacity": {"storage": "8Gi"},
                "claimRef": {"namespace": "dev", "name": "authentic-postgres"},
                "nodeAffinity": {
                    "required": {
                        "nodeSelectorTerms": [
                            {
                                "matchExpressions": [
                                    {"key": "kubernetes.io/hostname", "operator": "In", "values": [scope.node]},
                                ]
                            }
                        ]
                    }
                },
            },
        },
        obj(
            "PersistentVolumeClaim",
            "authentic-postgres",
            spec={**bind, "volumeName": "dev-authentic-postgres", "resources": {"requests": {"storage": "8Gi"}}},
        ),
    )
    pod = obj(
        "Pod",
        "postgres",
        spec={
            "nodeName": scope.node,
            "restartPolicy": "Never",
            "automountServiceAccountToken": False,
            "enableServiceLinks": False,
            "containers": [
                {
                    "name": "postgres",
                    "image": image,
                    "imagePullPolicy": "Never",
                    "args": ["postgres", "-c", "max_connections=160", "-c", "shared_buffers=64MB"],
                    "env": [
                        {
                            "name": "POSTGRES_PASSWORD",
                            "valueFrom": {"secretKeyRef": {"name": "postgres-bootstrap", "key": "password"}},
                        },
                        {"name": "POSTGRES_DB", "value": "firemud"},
                        {"name": "PGDATA", "value": "/private-pg/data"},
                    ],
                    "securityContext": {"allowPrivilegeEscalation": False},
                    "volumeMounts": [{"name": "data", "mountPath": "/private-pg"}],
                    "readinessProbe": {
                        "exec": {"command": ["pg_isready", "-h", "127.0.0.1", "-U", "postgres", "-d", "firemud"]},
                        "periodSeconds": 2,
                    },
                }
            ],
            "volumes": [{"name": "data", "persistentVolumeClaim": {"claimName": "authentic-postgres"}}],
        },
    )
    pod["metadata"]["labels"] = labels
    credentials = obj("Secret", "postgres-bootstrap", immutable=True, stringData={"password": password})
    service = obj("Service", "postgres", spec={"selector": labels, "ports": [{"name": "postgres", "port": 5432}]})
    volume_ids = scope.create((*backing, credentials), scope.artifacts / "authored-postgres-backing.yaml")
    volume = scope.bound((backing,), volume_ids)["authentic-postgres"]
    migration = {}
    if game_session_migration is not None:
        from kind_smoke_legacy_migration import verify_runtime_migration

        migration = game_session_migration(pod, volume, password)
        # The finite stage uses SCRAM on the shared socket. The ordinary
        # installed administration checks use the existing runtime secret.
        postgres = pod["spec"]["containers"][0]
        postgres["env"].append({"name": "PGPASSWORD", "valueFrom": postgres["env"][0]["valueFrom"]})
    pod_uid = scope.create((service, pod), scope.artifacts / "authored-postgres-stage.yaml")["Pod", "postgres"]
    scope.ready_pod("postgres", pod_uid, image)
    scope.check_scope()
    sql = "\n".join(
        f"CREATE ROLE {name} LOGIN NOSUPERUSER NOCREATEROLE NOCREATEDB PASSWORD '{token}';\n"
        + (f"ALTER DATABASE {name} OWNER TO {name};" if migration and name == "game_session_service"
           else f"CREATE DATABASE {name} OWNER {name};")
        for name, token in owners.items()
    )
    if include_game_logic:
        sql += "\nREVOKE CONNECT, TEMPORARY ON DATABASE game_logic_service FROM PUBLIC;"
    run(
        scope.kube
        + ["exec", "-i", "postgres", "--", "psql", "-XqAt", "-U", "postgres", "-d", "firemud", "-v", "ON_ERROR_STOP=1"],
        sql,
    )
    scope.check_pod("postgres", pod_uid, image)
    scope.check_scope()
    if migration:
        require(scope.bound((backing,), volume_ids)["authentic-postgres"] == volume,
                "Runtime PostgreSQL volume differs from the migration cohort")
        verify_runtime_migration(scope.kube, migration, volume)
    return scope.receipt(
        "postgres-installation-receipt.json",
        {
            **volume,
            "nodeUid": scope.node_uid,
            "namespaceUid": scope.namespace_uid,
            "podUid": pod_uid,
            "privateBacking": mounted,
            "imageIndex": image_index,
            "manifestDigest": manifest_digest,
            "image": image,
            "owners": list(owners),
            "ready": True,
            **({"gameSessionMigration": migration} if migration else {}),
        },
    )


def _tls_inputs(repo, directory, replica_host):
    def openssl(*args):
        run(["openssl", *args])

    ca = str(directory / "ca.crt")
    ca_key = str(directory / "ca.key")
    openssl(
        "req",
        "-x509",
        "-newkey",
        "rsa:2048",
        "-nodes",
        "-keyout",
        ca_key,
        "-out",
        ca,
        "-days",
        "2",
        "-subj",
        "/CN=FireMUD disposable Coordination",
        "-addext",
        "basicConstraints=critical,CA:TRUE",
        "-addext",
        "keyUsage=critical,keyCertSign,cRLSign",
        "-addext",
        "subjectKeyIdentifier=hash",
    )
    for name, host in (("tls", "redis-coord"), ("replica", replica_host)):
        extension = directory / (name + ".ext")
        write_private(
            extension,
            "basicConstraints=critical,CA:FALSE\n"
            "keyUsage=critical,digitalSignature,keyEncipherment\nextendedKeyUsage=serverAuth\n"
            "subjectKeyIdentifier=hash\nauthorityKeyIdentifier=keyid\n" + f"subjectAltName=DNS:{host}\n",
        )
        csr = str(directory / (name + ".csr"))
        openssl(
            "req",
            "-new",
            "-newkey",
            "rsa:2048",
            "-nodes",
            "-subj",
            f"/CN={host}",
            "-keyout",
            str(directory / (name + ".key")),
            "-out",
            csr,
        )
        openssl(
            "x509",
            "-req",
            "-in",
            csr,
            "-CA",
            ca,
            "-CAkey",
            ca_key,
            "-CAcreateserial",
            "-out",
            str(directory / (name + ".crt")),
            "-days",
            "1",
            "-extfile",
            str(extension),
        )
    write_private(directory / "redis.conf", (repo / "config/redis/redis.conf").read_bytes())


def install_coordination(scope, *, migration_observer_password=None):
    from kind_coordination_installation import coordination_backing, coordination_data_resources
    from kind_coordination_live_readback import RedisMemberPin
    from kind_coordination_tls import (
        ENDPOINT,
        OWNER_PRINCIPAL,
        REDIS_IMAGE,
        REDIS_PORT,
        REPLICA_HOST,
        OwnerProbeInput,
        PinnedInputs,
        ReplicaInput,
        RunScope,
        render,
    )
    from kind_endpoint_readback import _complete_items, _verify_endpoint_slice
    from kind_installed_play_manifest import PreboundClaim

    scope.check_scope()
    initial_account_barrier = os.environ.get("FIREMUD_SMOKE_INSTALLED_INITIAL_ACCOUNT_BARRIER") == "true"
    actor_assignment = os.environ.get("FIREMUD_SMOKE_INSTALLED_ACTOR_ASSIGNMENT") == "true"
    issuer_bootstrap = os.environ.get("FIREMUD_SMOKE_INSTALLED_ISSUER_BOOTSTRAP") == "true"
    original_new_provisional = os.environ.get("FIREMUD_SMOKE_INSTALLED_ORIGINAL_NEW_PROVISIONAL") == "true"
    original_new_final = os.environ.get("FIREMUD_SMOKE_INSTALLED_ORIGINAL_NEW_FINAL") == "true"
    if original_new_final:
        require(original_new_provisional, "Installed final admission requires original NEW provisional ownership")
    if initial_account_barrier:
        require(actor_assignment and issuer_bootstrap, "Installed INITIAL Account requires the real actor and issuer owners")
    if original_new_provisional:
        require(
            initial_account_barrier and actor_assignment and issuer_bootstrap and migration_observer_password is not None,
            "Installed Original NEW provisional requires INITIAL Account, issuer and actor owners",
        )
    output = scope.artifacts / "coordination"
    output.mkdir(mode=0o700)
    pins = RunScope(scope.cluster, UUID(scope.cluster_uid), UUID(scope.namespace_uid), scope.cluster + "-protected")
    principals = ("account_coord_app", "gamesession_coord_app")
    tokens = {name: secrets.token_hex(32) for name in principals}
    owner = OwnerProbeInput(
        pins, secrets.token_hex(32), secrets.token_hex(32),
        secrets.token_hex(32) if migration_observer_password is not None else None,
    )
    with tempfile.TemporaryDirectory(prefix="tls-", dir=output) as private:
        directory = Path(private)
        _tls_inputs(scope.repo, directory, REPLICA_HOST)
        names = ("redis.conf", "ca.crt", "tls.crt", "tls.key", "replica.crt", "replica.key")
        transport = render(
            pins,
            PinnedInputs(
                pins, directory, {name: hashlib.sha256((directory / name).read_bytes()).hexdigest() for name in names}
            ),
            replica=ReplicaInput(pins, ENDPOINT, REPLICA_HOST, secrets.token_hex(32)),
            client_uris={name: f"rediss://{name}:{token}@{ENDPOINT}/0" for name, token in tokens.items()},
            command_timeout_ms=5000,
            acknowledgement_timeout_ms=2000,
            owner_probe=owner,
            migration_observer_password=migration_observer_password,
            installed_issuer_bootstrap=migration_observer_password is not None,
            installed_initial_account_barrier=initial_account_barrier,
            installed_actor_assignment=actor_assignment,
            installed_original_new_provisional=original_new_provisional,
            installed_original_new_final=original_new_final,
        )
        write_private(output / "ca.crt", (directory / "ca.crt").read_bytes())
    require(transport.image == REDIS_IMAGE, "Unexpected Coordination image")
    image = "docker.io/library/" + REDIS_IMAGE
    digest = image.split("@", 1)[1]
    upstream = "docker.io/library/redis@" + digest
    refs = _image_refs(scope)
    if image not in refs:
        require(upstream in refs and refs[upstream][1] == digest, "Preload the pinned Redis digest into this Kind node")
        run(scope.ctr + ["images", "tag", upstream, image])
    require(_image_refs(scope)[image][1] == digest, "Run-owned Redis digest differs")
    backing = coordination_backing("dev", scope.node)
    filesystem = {}
    for pv, claim in backing:
        filesystem[claim["metadata"]["name"]] = scope.new_directory(pv["spec"]["local"]["path"], 999, 999, "0700")
    ids = scope.create((obj for pair in backing for obj in pair), output / "authored-stage-0.yaml")
    volumes = scope.bound(backing, ids)
    write_private(
        output / "private-client-inputs.json",
        json.dumps(
            {
                "app": transport.client_env,
                "owner": {
                    "principal": OWNER_PRINCIPAL,
                    "token": owner.primary_password,
                    "replicaPrincipal": OWNER_PRINCIPAL,
                    "replicaToken": owner.replica_password,
                },
            }
        ),
    )
    scope.check_scope()
    resources = coordination_data_resources("dev", transport)
    for obj in resources:
        if obj["kind"] == "Pod":
            obj["spec"]["nodeName"] = scope.node
    ids = scope.create(resources, output / "authored-stage-1.yaml")
    pods = {name: ids["Pod", name] for name in ("redis-coord", "redis-coord-replica")}
    for name, pod_uid in pods.items():
        scope.ready_pod(name, pod_uid, REDIS_IMAGE)
        claim = f"{name}-data"
        path = volumes[claim]["nodePath"]
        stat = ["stat", "-c", "%d:%i:%u:%g:%a"]
        pod_exec = scope.kube + ["exec", name, "--"]
        mounted = run(scope.dock + stat + [path]).strip()
        require(mounted == run(pod_exec + stat + ["/data"]).strip(), "Redis backing mount changed")
        original = filesystem[claim].split(":")
        observed = mounted.split(":")
        require(observed[:4] == original[:4] and observed[4] in {"700", "2700", "2770"}, "Redis backing changed")
        # Kubelet applies fsGroup while mounting the Pod. Restore the exact
        # private data mode before any reads are used to seal the installation.
        if mounted != filesystem[claim]:
            run(pod_exec + ["chmod", "00700", "/data"])
        require(
            filesystem[claim] == run(scope.dock + stat + [path]).strip() == run(pod_exec + stat + ["/data"]).strip(),
            "Redis backing is not private on both sides of the live mount",
        )

    def probe(principal, key):
        command = scope.kube + [
            "exec",
            "-i",
            "redis-coord",
            "--",
            "timeout",
            "5",
            "sh",
            "-ec",
            'IFS= read -r REDISCLI_AUTH; export REDISCLI_AUTH; exec redis-cli "$@"',
            "redis",
            "--tls",
            "--cacert",
            "/etc/firemud/coordination-redis/ca.crt",
            "--sni",
            "redis-coord",
            "-h",
            "redis-coord",
            "-p",
            str(REDIS_PORT),
            "--user",
            principal,
            "--raw",
        ]
        value = uuid4().hex
        for _ in range(20):
            scope.check_pod("redis-coord", pods["redis-coord"], REDIS_IMAGE)
            response = subprocess.run(
                command,
                input=f"{tokens[principal]}\nSET {key} {value} PX 15000\nWAITAOF 1 1 2000\nGET {key}\n",
                text=True,
                capture_output=True,
                timeout=15,
                check=False,
            )
            if response.returncode == 0 and response.stdout.splitlines() == ["OK", "1", "1", value]:
                return True
            time.sleep(2)
        return False

    scope.check_scope()
    tag = uuid4().hex
    keys = (
        f"session:auth:token:installed-transport:{tag}",
        f"session:game:initial-context:v1:installed-transport:{tag}",
    )
    checks = {principal: probe(principal, key) for principal, key in zip(principals, keys)}
    require(all(checks.values()), "Coordination application writes lacked durable replica acknowledgment")
    members = {}
    for name, pod_uid in pods.items():
        pod = scope.check_pod(name, pod_uid, REDIS_IMAGE)
        claim_name, secret_name = f"{name}-data", f"{name}-tls"
        binding = volumes[claim_name]
        device, inode, *_ = map(int, filesystem[claim_name].split(":"))
        container_id = pod["status"]["containerStatuses"][0]["containerID"]
        require(bool(re.fullmatch(r"containerd://[0-9a-f]{64}", container_id)), "Expected Redis containerd ID")
        members[name] = RedisMemberPin(
            pod_uid,
            container_id,
            secret_name,
            ids["Secret", secret_name],
            claim_name,
            PreboundClaim(binding["volumeName"], binding["pvUid"], binding["claimUid"], scope.node_uid),
            binding["nodePath"],
            (device, inode),
        )
    service = scope.get("service", "redis-coord")
    service_uid = ids["Service", "redis-coord"]
    require(service["metadata"]["uid"] == service_uid, "Coordination Service UID changed")
    primary = scope.check_pod("redis-coord", pods["redis-coord"], REDIS_IMAGE)
    endpoint = {
        "serviceUid": service_uid,
        "clusterIp": service["spec"]["clusterIP"],
        "podUid": pods["redis-coord"],
        "podIp": primary["status"]["podIP"],
        "ports": {f"tcp-{REDIS_PORT}": REDIS_PORT},
    }
    endpoint_slice_uid = None
    for _ in range(20):
        slices = _complete_items(scope.get_list("endpointslices"), "discovery.k8s.io/v1", "EndpointSliceList")
        selected = [
            item
            for item in slices
            if item["metadata"].get("labels", {}).get("kubernetes.io/service-name") == "redis-coord"
            or any(ref.get("uid") == service_uid for ref in item["metadata"].get("ownerReferences", []))
        ]
        require(len(selected) <= 1, "Competing Coordination EndpointSlices")
        if selected:
            candidate = selected[0]
            try:
                _verify_endpoint_slice(candidate, "dev", "redis-coord", endpoint, scope.node, "redis-coord", True)
            except ValueError:
                pass
            else:
                endpoint_slice_uid = uid(candidate["metadata"]["uid"])
                break
        time.sleep(0.5)
    require(endpoint_slice_uid is not None, "Coordination EndpointSlice did not become current")
    scope.check_scope()
    receipt = scope.receipt(
        "coordination/same-run-coordination-receipt.json",
        {
            "run": scope.cluster,
            "clusterUid": scope.cluster_uid,
            "nodeUid": scope.node_uid,
            "namespaceUid": scope.namespace_uid,
            "image": REDIS_IMAGE,
            "ownerRolesAcknowledgedReplicaAof": checks,
            "pods": pods,
            "backing": volumes,
            "nodeBacking": filesystem,
            "endpoint": endpoint,
            "endpointSliceUid": endpoint_slice_uid,
        },
    )
    return InstalledCoordination(receipt, transport, owner, pins, members, endpoint, endpoint_slice_uid)


def provision_restricted_first_open_role(scope):
    from kind_first_open_storage import FIRST_OPEN_ROLE_BOOTSTRAP, require_first_open_game_session_storage

    scope.check_scope()
    postgres = json.loads((scope.artifacts / "postgres-installation-receipt.json").read_text())
    pod_uid = uid(postgres["podUid"])
    require(
        postgres["nodeUid"] == scope.node_uid and postgres["namespaceUid"] == scope.namespace_uid,
        "PostgreSQL receipt belongs to a different scope",
    )
    scope.check_pod("postgres", pod_uid, postgres["image"])
    output = scope.artifacts / "game-session"
    output.mkdir(mode=0o700, exist_ok=True)
    require(
        not output.is_symlink()
        and output.stat().st_uid == os.geteuid()
        and not stat.S_IMODE(output.stat().st_mode) & 0o077,
        "Expected a private Game Session directory",
    )
    base = scope.kube + ["exec", "-i", "postgres", "--"]
    options = ["-qAXt", "-v", "ON_ERROR_STOP=1", "-d", "game_session_service"]
    admin = base + ["psql", "-U", "postgres", *options]
    require(
        run(admin, "SELECT count(*) FROM pg_roles WHERE rolname='game_session_first_open';\n").strip() == "0",
        "Restricted first-OPEN role already exists",
    )
    password = secrets.token_hex(32)
    write_private(output / "first-open-runtime.password", password + "\n")
    run(admin, "\\set password " + password + "\n" + FIRST_OPEN_ROLE_BOOTSTRAP)

    def read_sql(owner, sql, params):
        require(owner == "game-session-service", "Unexpected first-OPEN storage verifier owner")
        scope.check_pod("postgres", pod_uid, postgres["image"])
        command = base + [
            "sh",
            "-ceu",
            'IFS= read -r PGPASSWORD; export PGPASSWORD; exec psql "$@"',
            "psql",
            "-h",
            "127.0.0.1",
            "-U",
            "game_session_first_open",
            *options,
            *(f"--set={key}={value}" for key, value in params.items()),
        ]
        return run(command, password + "\nBEGIN READ ONLY;\n" + sql + "\nCOMMIT;\n").strip()

    require_first_open_game_session_storage(read_sql)
    catalog = read_sql(
        "game-session-service",
        "SELECT current_user, count(*) FROM game_session_service.game_session_runtime_family_catalog_snapshot;",
        {},
    )
    require(catalog.startswith("game_session_first_open|"), "Restricted role could not read the sealed catalog table")
    scope.check_scope()
    return scope.receipt(
        "game-session/first-open-runtime-role.json",
        {
            "nodeUid": scope.node_uid,
            "namespaceUid": scope.namespace_uid,
            "postgresPodUid": pod_uid,
            "database": "game_session_service",
            "role": "game_session_first_open",
            "authenticatedRoleBoundary": True,
            "retainedCatalogVisible": True,
            "existingRoleModified": False,
        },
    )


def enable_held_login_storage(scope, *, positive_join=False):
    """Add the protected LOGIN journal and lobby writes to this disposable Smoke role."""
    from kind_first_open_storage import POSITIVE_JOIN_ROLE_GRANTS, POSITIVE_JOIN_ROLE_READBACK

    scope.check_scope()
    receipt = json.loads((scope.artifacts / "game-session/first-open-runtime-role.json").read_bytes())
    postgres = json.loads((scope.artifacts / "postgres-installation-receipt.json").read_bytes())
    require(
        receipt["postgresPodUid"] == postgres["podUid"]
        and receipt["role"] == "game_session_first_open"
        and receipt["authenticatedRoleBoundary"],
        "Held LOGIN storage requires the exact restricted fixture role",
    )
    scope.check_pod("postgres", postgres["podUid"], postgres["image"])
    psql = scope.kube + [
        "exec",
        "-i",
        "postgres",
        "--",
        "psql",
        "-XqAt",
        "-v",
        "ON_ERROR_STOP=1",
        "-U",
        "postgres",
        "-d",
        "game_session_service",
    ]
    join_grants = POSITIVE_JOIN_ROLE_GRANTS if positive_join else ""
    join_readback = POSITIVE_JOIN_ROLE_READBACK if positive_join else """
        NOT has_any_column_privilege('game_session_first_open',
            'game_session_service.game_session_direct_text_authenticated_lobby_join', 'INSERT,UPDATE')
    """
    proof = run(
        psql,
        f"""
        BEGIN;
        GRANT INSERT, UPDATE ON game_session_service.game_session_initial_gameplay_login_journal,
            game_session_service.game_session_direct_text_authenticated_lobby_current TO game_session_first_open;
        GRANT INSERT ON game_session_service.game_session_direct_text_authenticated_lobby_scope
            TO game_session_first_open;
        {join_grants}
        SELECT has_table_privilege('game_session_first_open',
                   'game_session_service.game_session_initial_gameplay_login_journal', 'INSERT')
            AND has_table_privilege('game_session_first_open',
                   'game_session_service.game_session_initial_gameplay_login_journal', 'UPDATE')
            AND has_table_privilege('game_session_first_open',
                   'game_session_service.game_session_direct_text_authenticated_lobby_scope', 'INSERT')
            AND NOT has_any_column_privilege('game_session_first_open',
                   'game_session_service.gameplay_command', 'INSERT,UPDATE')
            AND NOT has_any_column_privilege('game_session_first_open',
                   'game_session_service.tick_batch', 'INSERT,UPDATE')
            AND {join_readback};
        COMMIT;
    """,
    ).strip()
    require(proof == "t", "Held LOGIN storage exceeds its isolated journal and lobby boundary")
    return scope.receipt(
        "game-session/held-login-role-receipt.json",
        {
            "postgresPodUid": postgres["podUid"],
            "role": receipt["role"],
            "journalAndLobbyWritesQualified": True,
            "positiveJoinWritesQualified": positive_join,
        },
    )
