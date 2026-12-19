"""Static World hold-socket backing for one disposable held Kind node.

The run owner supplies an already-held host directory and attests its exact
/filesystem bind into the selected Kind node. This module never discovers
Docker resources or creates a Kubernetes hostPath, grants, or installations.
"""

import os
import posixpath
import stat
from copy import deepcopy
from dataclasses import dataclass
from uuid import UUID

from kind_application_inputs import valid_kind_namespace, valid_kind_node_name

NODE_SOCKET_DIR = "/firemud-owner-hold"
WORLD_SOCKET_DIR = "/run/firemud-world-installation"
SOCKET_NAME = "world-installation.sock"
WORLD_SOCKET_PATH = WORLD_SOCKET_DIR + "/" + SOCKET_NAME
CLAIM_NAME = "world-installation-hold"
WORLD_NAME = "world-management-service"
_STORAGE_CLASS = "firemud-fixture-static"


@dataclass(frozen=True)
class OwnerSocketWitness:
    """Retained inode and ownership proof from the actual hold custodian.

    The caller must obtain this fresh from its exclusive owner, including
    the actual host-to-node directory/same-socket bind and the verified
    World consumer's effective UID. It is not derived from Kubernetes.
    """

    node_uid: str
    directory_identity: tuple[int, int]
    socket_identity: tuple[int, int]
    owner_uid: int
    directory_mode: int
    socket_mode: int
    world_effective_uid: int


def _require(test, message):
    if not test:
        raise ValueError(message)


def _uid(value):
    try:
        parsed = UUID(value)
    except (ValueError, AttributeError, TypeError) as exc:
        raise ValueError("independent Kubernetes UID pin is required") from exc
    _require(str(parsed) == value and parsed.int != 0, "invalid pinned Kubernetes UID")
    return value


def _names(namespace, node):
    _require(
        type(namespace) is str and valid_kind_namespace(namespace)
        and valid_kind_node_name(node),
        "exact fixture namespace and node required",
    )


def world_socket_backing(namespace, node, *, enabled=False):
    """Return exactly one static Local PV and its claim, or nothing by default.

    The intended node path must already be independently backed by the private
    fixture-owner directory. The returned objects never provision that path.
    """
    if enabled is False:
        return ()
    _require(enabled is True, "explicit World socket backing opt-in required")
    _names(namespace, node)
    pv_name = f"{namespace}-{CLAIM_NAME}"
    common = {
        "storageClassName": _STORAGE_CLASS,
        "accessModes": ["ReadWriteOnce"],
        "volumeMode": "Filesystem",
    }
    return (
        {
            "apiVersion": "v1",
            "kind": "PersistentVolume",
            "metadata": {"name": pv_name},
            "spec": {
                **common,
                "capacity": {"storage": "1Mi"},
                "persistentVolumeReclaimPolicy": "Retain",
                "local": {"path": NODE_SOCKET_DIR},
                "claimRef": {"name": CLAIM_NAME, "namespace": namespace},
                "nodeAffinity": {
                    "required": {
                        "nodeSelectorTerms": [{
                            "matchExpressions": [{
                                "key": "kubernetes.io/hostname",
                                "operator": "In",
                                "values": [node],
                            }],
                        }],
                    },
                },
            },
        },
        {
            "apiVersion": "v1",
            "kind": "PersistentVolumeClaim",
            "metadata": {"name": CLAIM_NAME, "namespace": namespace},
            "spec": {
                **common,
                "volumeName": pv_name,
                "resources": {"requests": {"storage": "1Mi"}},
            },
        },
    )


def _volume():
    return {"name": CLAIM_NAME, "persistentVolumeClaim": {"claimName": CLAIM_NAME, "readOnly": True}}


def _mount():
    return {"name": CLAIM_NAME, "mountPath": WORLD_SOCKET_DIR, "readOnly": True}


def is_canonical_mount_path(value):
    """Accept exactly one lexical POSIX spelling before comparing fixture mounts."""
    return (
        isinstance(value, str)
        and value.startswith("/")
        and not value.startswith("//")
        and "\x00" not in value
        and posixpath.normpath(value) == value
    )


def mount_paths_overlap(left, right):
    left, right = left.rstrip("/"), right.rstrip("/")
    return left == right or left.startswith(right + "/") or right.startswith(left + "/")


def _runtime_mount_alias(path):
    # Treat the standard Linux runtime directory alias conservatively for
    # overlap only; never rewrite the declared mount or resolve host paths.
    if path == "/var/run" or path.startswith("/var/run/"):
        return path.removeprefix("/var")
    return path


def runtime_mount_paths_overlap(left, right):
    return mount_paths_overlap(_runtime_mount_alias(left), _runtime_mount_alias(right))


def _pod_parts(pod, namespace):
    meta, spec = pod["metadata"], pod["spec"]
    _require(
        pod.get("apiVersion") == "v1" and pod.get("kind") == "Pod"
        and meta.get("name") == WORLD_NAME and meta.get("namespace") == namespace
        and meta.get("deletionTimestamp") is None and not meta.get("ownerReferences")
        and spec.get("automountServiceAccountToken") is False
        and spec.get("restartPolicy") == "Never",
        "World socket is limited to the exact fixed fixture Pod",
    )
    containers = spec["containers"]
    _require(
        len(containers) == 1 and containers[0].get("name") == WORLD_NAME,
        "only the fixed World application container may mount the socket",
    )
    return meta, spec, containers[0]


def _require_isolated_mount(spec, world, *, attached):
    volumes, mounts = spec.get("volumes", []), world.get("volumeMounts", [])
    actual = [entry for entry in volumes if entry.get("name") == CLAIM_NAME]
    exposed = [entry for entry in mounts if entry.get("name") == CLAIM_NAME]
    _require(
        (actual == [_volume()] and exposed == [_mount()] if attached else not actual and not exposed)
        and not any("hostPath" in entry for entry in volumes)
        and all(
            is_canonical_mount_path(item.get("mountPath")) and not runtime_mount_paths_overlap(item["mountPath"], WORLD_SOCKET_DIR)
            for item in mounts if item.get("name") != CLAIM_NAME
        )
        and not any(
            item.get("persistentVolumeClaim", {}).get("claimName") == CLAIM_NAME
            for item in volumes if item.get("name") != CLAIM_NAME
        )
        and not any(
            reference.get("name") == CLAIM_NAME
            for c in (world, *spec.get("initContainers", []), *spec.get("ephemeralContainers", []))
            for reference in (
                c.get("volumeDevices", [])
                if c is world else c.get("volumeDevices", []) + c.get("volumeMounts", [])
            )
        ),
        "World socket backing must have one exact read-only mount and no alternate alias",
    )


def with_world_socket_backing(pod, namespace, *, enabled=False):
    """Attach only the exact read-only backing; profile/UID are not changed."""
    candidate = deepcopy(pod)
    if enabled is False:
        return candidate
    _require(enabled is True, "explicit World socket backing opt-in required")
    _names(namespace, namespace)
    _, spec, world = _pod_parts(candidate, namespace)
    _require_isolated_mount(spec, world, attached=False)
    spec.setdefault("volumes", []).append(_volume())
    world.setdefault("volumeMounts", []).append(_mount())
    return candidate


def read_private_owner_socket(directory_fd):
    """Collect POSIX readback from the custodian's independently held host FD.

    This checks no alias through the socket entry. It does not attest the
    Docker bind or grant ownership of the supplied descriptor. The caller
    must hold the directory and listener open and exclude replacement.
    """
    directory = os.fstat(directory_fd)
    socket = os.stat(SOCKET_NAME, dir_fd=directory_fd, follow_symlinks=False)
    _require(
        stat.S_ISDIR(directory.st_mode) and stat.S_IMODE(directory.st_mode) == 0o700
        and stat.S_ISSOCK(socket.st_mode) and stat.S_IMODE(socket.st_mode) == 0o600
        and socket.st_nlink == 1
        and directory.st_uid == socket.st_uid == os.geteuid(),
        "held World socket is not private and owner-bound",
    )
    return (directory.st_dev, directory.st_ino), (socket.st_dev, socket.st_ino), socket.st_uid


def _witness(value, node_uid):
    _require(
        type(value) is OwnerSocketWitness
        and value.node_uid == node_uid
        and value.directory_mode == 0o700
        and value.socket_mode == 0o600
        and type(value.owner_uid) is int
        and value.owner_uid >= 0
        and type(value.world_effective_uid) is int
        and value.world_effective_uid == value.owner_uid,
        "custodian must attest the exact held node and private socket accessible to World",
    )
    _require(
        all(
            type(identity) is tuple and len(identity) == 2
            and type(identity[0]) is int and identity[0] >= 0
            and type(identity[1]) is int and identity[1] > 0
            for identity in (value.directory_identity, value.socket_identity)
        )
        and value.directory_identity != value.socket_identity,
        "held directory and socket inode identities are missing or aliased",
    )


def _owned_object(resource, kind, name, namespace, uid):
    meta = resource["metadata"]
    _require(
        resource.get("apiVersion") == "v1" and resource.get("kind") == kind
        and meta.get("name") == name and meta.get("namespace") == namespace
        and meta.get("uid") == uid and meta.get("deletionTimestamp") is None,
        f"readback differs from the independently pinned {kind}",
    )
    return meta


def verify_world_socket_backing(
    *, namespace, node, pins, namespace_read, node_read, pv_read, claim_read,
    world_pod, retained_witness, read_held_socket
):
    """Verify each mounted use against owner pins and fresh held-node evidence.

    Call under the same exclusive installation hold around each World operation.
    `read_held_socket(node_uid, NODE_SOCKET_DIR, SOCKET_NAME)` must make a fresh
    owner-side check of that exact host-to-node bind and verified World consumer.
    Neither matching object names nor a socket path alone establish custody.
    """
    expected_pv, expected_claim = world_socket_backing(namespace, node, enabled=True)
    _require(
        set(pins) == {"namespaceUid", "nodeUid", "pvUid", "claimUid", "worldUid"}
        and len({_uid(value) for value in pins.values()}) == 5,
        "independent World socket backing identities are missing or aliased",
    )
    _owned_object(namespace_read, "Namespace", namespace, None, pins["namespaceUid"])
    _require(namespace_read.get("status", {}).get("phase") == "Active", "fixture namespace is inactive")
    node_meta = _owned_object(node_read, "Node", node, None, pins["nodeUid"])
    _require(
        node_meta.get("labels", {}).get("kubernetes.io/hostname") == node,
        "held node affinity identity differs",
    )
    _owned_object(
        pv_read, "PersistentVolume", expected_pv["metadata"]["name"], None, pins["pvUid"],
    )
    _owned_object(claim_read, "PersistentVolumeClaim", CLAIM_NAME, namespace, pins["claimUid"])
    _owned_object(world_pod, "Pod", WORLD_NAME, namespace, pins["worldUid"])
    _, world_spec, world = _pod_parts(world_pod, namespace)
    _require(world_spec.get("nodeName") == node, "World Pod is not on the held Kind node")
    _require_isolated_mount(world_spec, world, attached=True)

    pv, claim = pv_read["spec"], claim_read["spec"]
    expected = expected_pv["spec"]
    ref = pv["claimRef"]
    _require(
        pv_read.get("status", {}).get("phase") == "Bound"
        and claim_read.get("status", {}).get("phase") == "Bound"
        and set(pv) == set(expected)
        and all(pv[key] == value for key, value in expected.items() if key != "claimRef")
        and ref.get("name") == CLAIM_NAME and ref.get("namespace") == namespace
        and ref.get("uid") == pins["claimUid"]
        and all(claim.get(key) == value for key, value in expected_claim["spec"].items())
        and not ({"selector", "dataSource", "dataSourceRef", "volumeAttributesClassName"} & claim.keys()),
        "static Local PV claim binding differs from the held socket declaration",
    )
    _witness(retained_witness, pins["nodeUid"])
    observed = read_held_socket(pins["nodeUid"], NODE_SOCKET_DIR, SOCKET_NAME)
    _witness(observed, pins["nodeUid"])
    _require(observed == retained_witness, "held World directory or socket identity changed")
    pod_security = world_spec.get("securityContext", {})
    container_security = world.get("securityContext", {})
    if "runAsUser" in container_security or "runAsUser" in pod_security:
        effective_uid = container_security.get("runAsUser", pod_security.get("runAsUser"))
        _require(
            effective_uid == observed.world_effective_uid,
            "World UID changed from the independently verified socket consumer",
        )
    return {
        **pins,
        "socketPath": WORLD_SOCKET_PATH,
        "directoryIdentity": observed.directory_identity,
        "socketIdentity": observed.socket_identity,
        "socketOwnerUid": observed.owner_uid,
    }