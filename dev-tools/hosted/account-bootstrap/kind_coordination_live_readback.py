"""Verify the disposable Redis pair while the single installer retains mutation exclusion."""

import re
from base64 import b64encode
from collections.abc import Callable
from dataclasses import dataclass
from pathlib import PurePosixPath
from uuid import UUID, uuid4

from kind_application_custody import OwnerImageIdentity, verify_fixed_pod_incarnations
from kind_coordination_tls import (
    GAME_SESSION_PREFIX,
    PRIMARY_HOST,
    REDIS_IMAGE,
    REDIS_MAXMEMORY,
    REDIS_PORT,
    REDIS_ROOT,
    REPLICA_HOST,
    CoordinationTransport,
)
from kind_endpoint_readback import (
    _complete_items,
    _ipv4,
    _metadata,
    _pin,
    _uid,
    _verify_endpoint_slice,
    _verify_pod,
    _verify_service,
)
from kind_installed_play_manifest import PreboundClaim
from kind_login_coordination_hold import CoordinationProtection
from kind_play_mutation_fence import FenceIdentity, render_fence, verify_fence

_NAMES = (PRIMARY_HOST, REPLICA_HOST)
_REDIS_ID = re.compile(r"[0-9a-f]{40}\Z")
_DIGEST = re.compile(r"[0-9a-f]{64}\Z")


def _require(ok, message):
    if not ok:
        raise ValueError(message)


@dataclass(frozen=True)
class RedisMemberPin:
    pod_uid: str
    container_id: str
    secret_name: str
    secret_uid: str
    claim_name: str
    claim: PreboundClaim
    backing_path: str
    backing_identity: tuple[int, int]


@dataclass(frozen=True)
class RetainedAofReceipt:
    """Readback of a committed owner probe on these Redis process incarnations."""

    dispatch_epoch: UUID
    primary_run_id: str
    replica_run_id: str
    replication_id: str
    write_connection_id: int
    acknowledgement_connection_id: int
    acknowledged: tuple[int, int]
    written_sha256: str
    readback_sha256: str


@dataclass(frozen=True)
class LiveRedisState:
    """Current native observations, not a receiver assertion or a Redis presence test."""

    primary_run_id: str
    replica_run_id: str
    primary_replication_id: str
    replica_replication_id: str
    primary_role: str
    replica_role: str
    connected_replicas: int
    connected_replica_ip: str
    replica_master_host: str
    replica_master_port: int
    replica_master_link: str
    primary_aof_enabled: bool
    replica_aof_enabled: bool
    primary_cert_sha256: str
    replica_cert_sha256: str
    ca_sha256: str
    primary_configuration: tuple[tuple[str, str], ...] = ()
    replica_configuration: tuple[tuple[str, str], ...] = ()


def expected_installed_configuration():
    """The full non-secret settings selected by the fixed installed Redis profile."""
    return tuple(sorted({
        "aclfile": str(REDIS_ROOT / "users.acl"),
        "appenddirname": "appendonlydir",
        "appendfilename": "appendonly.aof",
        "appendfsync": "always",
        "appendonly": "yes",
        "auto-aof-rewrite-min-size": "67108864",
        "auto-aof-rewrite-percentage": "100",
        "cluster-enabled": "no",
        "dir": "/data",
        "maxmemory": str(REDIS_MAXMEMORY),
        "maxmemory-policy": "noeviction",
        "port": "0",
        "protected-mode": "yes",
        "replica-read-only": "yes",
        "save": "",
        "tls-auth-clients": "no",
        "tls-ca-cert-file": str(REDIS_ROOT / "ca.crt"),
        "tls-cert-file": str(REDIS_ROOT / "tls.crt"),
        "tls-key-file": str(REDIS_ROOT / "tls.key"),
        "tls-port": str(REDIS_PORT),
        "tls-protocols": "TLSv1.2 TLSv1.3",
        "tls-replication": "yes",
    }.items()))


@dataclass(frozen=True)
class CoordinationReadback:
    challenge: UUID
    dispatch_epoch: UUID
    cluster_uid: UUID
    namespace: dict
    node: dict
    pods: dict
    endpoint_slices: dict
    primary_service: dict
    secrets: dict[str, dict]
    claims: dict[str, dict]
    volumes: dict[str, dict]
    fence_policy: dict
    fence_binding: dict
    fence_denial: dict
    native: LiveRedisState


@dataclass(frozen=True)
class CoordinationOwnerReadback:
    """Callable to pass to bind_initial_login_coordination as read_redis_owner.

    The installed owner must already route every replacement, restore and
    promotion path through custody and keep that authority across delivery.
    `require_exclusion` checks retained ownership (and raises on loss).
    `read_current` captures fresh API/native evidence for the supplied challenge
    in this dispatch. Neither callback can be sourced from a workload assertion.
    `owned_backing` verifies the pinned node directory still belongs to the
    installer and retains the 999:999 Redis data ownership.
    """

    protection: CoordinationProtection
    transport: CoordinationTransport
    dispatch_epoch: UUID
    retained_aof: RetainedAofReceipt
    node_name: str
    node_uid: str
    members: dict[str, RedisMemberPin]
    endpoint_pin: dict
    endpoint_slice_uid: str
    fence_name: str
    fence_policy_identity: FenceIdentity
    fence_binding_identity: FenceIdentity
    fenced_volumes: tuple[str, ...]
    require_exclusion: Callable[[], None]
    read_current: Callable[[UUID], CoordinationReadback]
    owned_backing: Callable[[str], tuple[str, tuple[int, int]]]
    owner_images: OwnerImageIdentity | None = None
    issuer_ops_digest: str | None = None
    require_initial_account_access: Callable[[str, str, str], None] | None = None
    read_installed_region_custody: Callable[[tuple[UUID, UUID, UUID], int], tuple] | None = None

    def __call__(self) -> CoordinationProtection:
        self.read_verified_current()
        return self.protection

    def read_verified_current(self) -> CoordinationReadback:
        self.require_exclusion()
        scope = self.protection.scope
        _require(
            self.transport.client_env.get("game-session-service", {}).get(
                f"{GAME_SESSION_PREFIX}PROTECTED_BINDING_ID"
            ) == scope.protected_binding_id,
            "Coordination protection pin differs from the Game Session receiver binding",
        )
        challenge = uuid4()
        readback = self.read_current(challenge)
        _require(type(readback) is CoordinationReadback and readback.challenge == challenge
                 and type(self.dispatch_epoch) is UUID and self.dispatch_epoch.int != 0
                 and readback.dispatch_epoch == self.dispatch_epoch
                 and readback.cluster_uid == scope.cluster_uid, "Coordination observation is outside the held dispatch")
        namespace = _metadata(readback.namespace, "v1", "Namespace")
        node = _metadata(readback.node, "v1", "Node")
        _require(namespace.get("name") == scope.namespace and namespace.get("uid") == str(scope.namespace_uid)
                 and readback.namespace.get("status", {}).get("phase") == "Active"
                 and node.get("name") == self.node_name and node.get("uid") == _uid(self.node_uid)
                 and node.get("labels", {}).get("kubernetes.io/hostname") == self.node_name
                 and [c.get("status") for c in readback.node.get("status", {}).get("conditions", [])
                      if c.get("type") == "Ready"] == ["True"], "Coordination node or namespace differs")
        _require(self.transport.image == REDIS_IMAGE and self.transport.command == ("redis-server", str(REDIS_ROOT / "redis.conf"))
                 and (self.owner_images is None or self.owner_images.node_uid == self.node_uid)
                 and set(self.members) == set(_NAMES)
                 and all(type(pin) is RedisMemberPin and type(pin.claim) is PreboundClaim
                         for pin in self.members.values()), "complete Redis pair pins are required")
        for field in ("pod_uid", "container_id", "secret_name", "secret_uid", "claim_name", "backing_path", "backing_identity"):
            _require(len({getattr(pin, field) for pin in self.members.values()}) == 2,
                     "Redis members share a protected identity")
        expected = {name: {("APPLICATION", name): self.transport.image} for name in _NAMES}
        pods = [{"apiVersion": "v1", "kind": "Pod", **pod}
                for pod in _complete_items(readback.pods, "v1", "PodList")
                if pod["metadata"].get("name") in expected
                or pod["metadata"].get("labels", {}).get("firemud.dev/workload") in expected]
        incarnations = verify_fixed_pod_incarnations(expected, pods, scope.namespace, owner_images=self.owner_images)
        for pod in pods:
            name = pod["metadata"]["name"]
            member = self.members[name]
            _require(incarnations[(name, "APPLICATION", name)] == (_uid(member.pod_uid), member.container_id)
                     and pod["spec"].get("nodeName") == self.node_name,
                     "Redis member differs from its retained container or node")
            self._verify_member(readback, pod, member)
        primary_pin = _pin(self.endpoint_pin, {REDIS_PORT})
        primary = next(pod for pod in pods if pod["metadata"]["name"] == PRIMARY_HOST)
        replica = next(pod for pod in pods if pod["metadata"]["name"] == REPLICA_HOST)
        replica_ip = _ipv4(replica["status"].get("podIP"))
        _require(replica_ip not in (primary_pin["clusterIp"], primary_pin["podIp"])
                 and replica["status"].get("podIPs") == [{"ip": replica_ip}]
                 and primary_pin["ports"] == {f"tcp-{REDIS_PORT}": REDIS_PORT},
                 "unexpected protected Redis listener or replica address")
        _verify_service(readback.primary_service, scope.namespace, PRIMARY_HOST, primary_pin)
        _verify_pod(primary, scope.namespace, PRIMARY_HOST, primary_pin, None)
        slices = [item for item in _complete_items(readback.endpoint_slices, "discovery.k8s.io/v1", "EndpointSliceList")
                  if item["metadata"].get("labels", {}).get("kubernetes.io/service-name") in _NAMES
                  or any(ref.get("uid") == primary_pin["serviceUid"] or ref.get("name") in _NAMES
                         for ref in item["metadata"].get("ownerReferences", []))]
        _require(len(slices) == 1 and slices[0]["metadata"].get("uid") == _uid(self.endpoint_slice_uid),
                 "missing, replaced, or competing Coordination EndpointSlice")
        _verify_endpoint_slice(slices[0], scope.namespace, PRIMARY_HOST, primary_pin, self.node_name, PRIMARY_HOST, True)
        _require(self.protection.generation == self.fence_policy_identity.generation
                 and {pin.claim.volume_name for pin in self.members.values()} <= set(self.fenced_volumes),
                 "retained mutation policy does not fence both Redis volumes")
        verify_fence(render_fence(self.fence_name, self.node_name, self.fenced_volumes),
                     (readback.fence_policy, readback.fence_binding),
                     self.fence_policy_identity, self.fence_binding_identity, readback.fence_denial)
        self._verify_native(readback.native, replica_ip)
        self.require_exclusion()
        return readback

    def _verify_member(self, readback, pod, member):
        name = pod["metadata"]["name"]
        namespace = self.protection.scope.namespace
        spec = pod["spec"]
        app = spec["containers"][0]
        security = spec.get("securityContext", {})
        container_security = app.get("securityContext", {})
        _require(app.get("command") == list(self.transport.command) and not app.get("args")
                 and app.get("workingDir", "/data") == "/data"
                 and not app.get("env") and not app.get("envFrom")
                 and security.get("runAsNonRoot") is True and all(
                     security.get(key) == 999 for key in ("runAsUser", "runAsGroup", "fsGroup")
                 ) and container_security.get("allowPrivilegeEscalation") is False
                 and container_security.get("runAsUser", 999) == container_security.get("runAsGroup", 999) == 999
                 and container_security.get("runAsNonRoot", True) is True
                 and container_security.get("privileged", False) is False
                 and not (name == REPLICA_HOST and app.get("ports"))
                 and sorted(spec.get("volumes", []), key=lambda entry: entry["name"]) == [
                     {"name": "data", "persistentVolumeClaim": {"claimName": member.claim_name}},
                     {"name": "tls", "secret": {"secretName": member.secret_name, "defaultMode": 0o440}},
                 ] and sorted(app.get("volumeMounts", []), key=lambda entry: entry["name"]) == [
                     {"name": "data", "mountPath": "/data"},
                     {"name": "tls", "mountPath": str(REDIS_ROOT), "readOnly": True},
                 ] and not app.get("volumeDevices"), "Redis mounted inputs differ from the held pair")
        secret = readback.secrets[member.secret_name]
        meta = _metadata(secret, "v1", "Secret", namespace)
        files = self.transport.redis_files if name == PRIMARY_HOST else self.transport.replica_files
        _require(meta.get("name") == member.secret_name and meta.get("uid") == _uid(member.secret_uid)
                 and not meta.get("ownerReferences") and secret.get("immutable") is True
                 and secret.get("type") == "Opaque" and secret.get("data") == {
                     key: b64encode(contents).decode("ascii") for key, contents in files.items()
                 }, "Redis immutable TLS and configuration bytes differ")
        pin = member.claim
        claim = readback.claims[member.claim_name]
        volume = readback.volumes[pin.volume_name]
        claim_meta = _metadata(claim, "v1", "PersistentVolumeClaim", namespace)
        volume_meta = _metadata(volume, "v1", "PersistentVolume")
        volume_spec = volume["spec"]
        path = PurePosixPath(member.backing_path)
        _require(path.parent == PurePosixPath("/var/lib/firemud-fixture/dev") and path.name != ".."
                 and str(path) == member.backing_path
                 and claim_meta.get("name") == member.claim_name and claim_meta.get("uid") == _uid(pin.claim_uid)
                 and volume_meta.get("name") == pin.volume_name and volume_meta.get("uid") == _uid(pin.volume_uid)
                 and claim["spec"].get("volumeName") == pin.volume_name
                 and claim.get("status", {}).get("phase") == volume.get("status", {}).get("phase") == "Bound"
                 and volume_spec.get("claimRef", {}).get("uid") == pin.claim_uid
                 and volume_spec["claimRef"].get("name") == member.claim_name
                 and volume_spec["claimRef"].get("namespace") == namespace
                 and volume_spec.get("local") == {"path": member.backing_path}
                 and volume_spec.get("volumeMode", "Filesystem") == "Filesystem"
                 and claim["spec"].get("volumeMode", "Filesystem") == "Filesystem"
                 and volume_spec.get("persistentVolumeReclaimPolicy") == "Retain"
                 and volume_spec.get("nodeAffinity") == {"required": {"nodeSelectorTerms": [{"matchExpressions": [
                     {"key": "kubernetes.io/hostname", "operator": "In", "values": [self.node_name]},
                 ]}]}}
                 and pin.node_uid == self.node_uid
                 and self.owned_backing(member.backing_path) == (self.node_uid, member.backing_identity),
                 "Redis bound volume or independent node backing changed")

    def _verify_native(self, native, replica_ip):
        proof = self.retained_aof
        _require(type(proof) is RetainedAofReceipt, "missing retained Redis AOF receipt")
        identities = (proof.primary_run_id, proof.replica_run_id, proof.replication_id)
        _require(proof.dispatch_epoch == self.dispatch_epoch
                 and len(set(identities)) == len(identities) and all(_REDIS_ID.fullmatch(value) for value in identities)
                 and type(proof.write_connection_id) is int and proof.write_connection_id > 0
                 and type(proof.acknowledgement_connection_id) is int
                 and proof.write_connection_id == proof.acknowledgement_connection_id
                 and type(proof.acknowledged) is tuple and all(type(count) is int for count in proof.acknowledged)
                 and proof.acknowledged == (1, 1) and _DIGEST.fullmatch(proof.written_sha256)
                 and proof.written_sha256 == proof.readback_sha256,
                 "missing same-dispatch native Redis AOF receipt")
        _require(type(native) is LiveRedisState
                 and (native.primary_run_id, native.replica_run_id, native.primary_replication_id) == identities
                 and native.replica_replication_id == proof.replication_id
                 and native.primary_role == "master" and native.replica_role == "slave"
                 and type(native.connected_replicas) is int and native.connected_replicas == 1
                 and native.connected_replica_ip == replica_ip
                 and native.replica_master_host == PRIMARY_HOST and native.replica_master_port == REDIS_PORT
                 and native.replica_master_link == "up"
                 and native.primary_aof_enabled is True and native.replica_aof_enabled is True
                 and (native.ca_sha256, native.primary_cert_sha256, native.replica_cert_sha256) == (
                     self.transport.ca_sha256, self.transport.server_cert_sha256, self.transport.replica_cert_sha256,
                 ), "live Redis replication, AOF or TLS differs from the retained proof")
        if self.transport.installed_issuer_bootstrap:
            expected = expected_installed_configuration()
            _require(
                native.primary_configuration == expected and native.replica_configuration == expected,
                "live installed Coordination settings differ from the protected profile",
            )
