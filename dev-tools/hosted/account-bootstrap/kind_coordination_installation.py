"""Fixed Kind resource definitions for the run-owned replicated Coordination pair."""

from base64 import b64encode

from kind_coordination_tls import (
    PRIMARY_HOST,
    REDIS_IMAGE,
    REDIS_PORT,
    REDIS_ROOT,
    REPLICA_HOST,
    CoordinationTransport,
)
from kind_shared_backing import declarations

COORDINATION_WORKLOADS = frozenset((PRIMARY_HOST, REPLICA_HOST))
REDIS_UID = 999  # redis account in the pinned image.
REDIS_PORT_NAME = f"tcp-{REDIS_PORT}"


def coordination_backing(namespace, node):
    """The installer provisions two distinct, independently witnessed directories."""
    return tuple(
        pair for pair in declarations(namespace, node, coordination_data=True)
        if pair[1]["metadata"]["name"] in {f"{name}-data" for name in COORDINATION_WORKLOADS}
    )


def coordination_data_resources(namespace, transport):
    """Render private Redis resources. Apply the Secret inputs with create, not client-side apply."""
    command = ("redis-server", str(REDIS_ROOT / "redis.conf"))
    if (
        namespace != "dev"
        or type(transport) is not CoordinationTransport
        or transport.image != REDIS_IMAGE
        or transport.command != command
    ):
        raise ValueError("Coordination pair requires its fixed disposable scope and image")

    result = []
    for name, files in ((PRIMARY_HOST, transport.redis_files), (REPLICA_HOST, transport.replica_files)):
        if files.keys() != {"ca.crt", "tls.crt", "tls.key", "redis.conf", "users.acl"}:
            raise ValueError("Coordination pair requires the exact private inputs for each Redis process")
        labels = {"firemud.dev/workload": name}
        secret_name = f"{name}-tls"
        result.append({
            "apiVersion": "v1",
            "kind": "Secret",
            "metadata": {"name": secret_name, "namespace": namespace},
            "type": "Opaque",
            "immutable": True,
            "data": {key: b64encode(content).decode("ascii") for key, content in files.items()},
        })
        container = {
            "name": name,
            "image": transport.image,
            "imagePullPolicy": "Never",
            "command": list(command),
            "workingDir": "/data",
            "securityContext": {"allowPrivilegeEscalation": False, "capabilities": {"drop": ["ALL"]}},
            "volumeMounts": [
                {"name": "data", "mountPath": "/data"},
                {"name": "tls", "mountPath": str(REDIS_ROOT), "readOnly": True},
            ],
            "resources": {"requests": {"memory": "512Mi"}, "limits": {"memory": "1Gi"}},
        }
        if name == PRIMARY_HOST:
            container["ports"] = [{"name": REDIS_PORT_NAME, "containerPort": REDIS_PORT, "protocol": "TCP"}]
        result.append({
            "apiVersion": "v1",
            "kind": "Pod",
            "metadata": {"name": name, "namespace": namespace, "labels": labels},
            "spec": {
                "restartPolicy": "Never",
                "enableServiceLinks": False,
                "automountServiceAccountToken": False,
                "securityContext": {
                    "runAsNonRoot": True,
                    "runAsUser": REDIS_UID,
                    "runAsGroup": REDIS_UID,
                    "fsGroup": REDIS_UID,
                    "seccompProfile": {"type": "RuntimeDefault"},
                },
                "containers": [container],
                "volumes": [
                    {"name": "data", "persistentVolumeClaim": {"claimName": f"{name}-data"}},
                    {"name": "tls", "secret": {"secretName": secret_name, "defaultMode": 0o440}},
                ],
            },
        })
    result.append({
        "apiVersion": "v1",
        "kind": "Service",
        "metadata": {"name": PRIMARY_HOST, "namespace": namespace},
        "spec": {
            "type": "ClusterIP",
            "selector": {"firemud.dev/workload": PRIMARY_HOST},
            "ports": [{"name": REDIS_PORT_NAME, "port": REDIS_PORT, "targetPort": REDIS_PORT_NAME, "protocol": "TCP"}],
        },
    })
    return result
