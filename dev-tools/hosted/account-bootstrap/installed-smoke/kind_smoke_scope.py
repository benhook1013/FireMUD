"""Create the disposable Linux Kind scope used by credential-free installed Smoke."""

import json
import os
import re
import secrets
import selectors
import subprocess
import time
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path

_OWNER_PATHS = {
    "world-hold": "/firemud-owner-hold",
    "coordination-hold": "/var/lib/firemud-fixture/dev/initial-login-coordination-hold",
}
_PINNED_NODE_IMAGE = re.compile(r"kindest/node(?::v[0-9]+\.[0-9]+\.[0-9]+)?@sha256:[0-9a-f]{64}")
_DOCKER = ("docker", "--host", "unix:///var/run/docker.sock")


@dataclass(frozen=True)
class InstalledSmokeScope:
    root: Path
    kind: Path
    name: str
    node: str
    container_id: str
    node_uid: str
    namespace_uid: str
    kubeconfig: Path

    def kubectl(self, *args):
        return (
            "kubectl",
            "--kubeconfig",
            str(self.kubeconfig),
            "--context",
            f"kind-{self.name}",
            "--namespace",
            "dev",
            *args,
        )


def _read_json(command, *, timeout=15):
    return json.loads(subprocess.check_output(command, timeout=timeout))


def _container(node):
    (observed,) = _read_json((*_DOCKER, "inspect", "--type", "container", node))
    return observed


def create_installed_smoke_scope(root, kind, node_image):
    if (
        not root.is_absolute()
        or root.resolve() != root
        or not kind.is_absolute()
        or not kind.is_file()
        or not _PINNED_NODE_IMAGE.fullmatch(node_image)
        or os.geteuid() == 0
    ):
        raise ValueError("Installed Smoke requires a private Linux workspace and pinned Kind tools")
    root.mkdir(mode=0o700)
    run = f"firemud-play-{secrets.token_hex(4)}"
    node = f"{run}-control-plane"
    kubeconfig = root / "kubeconfig"
    mounts = []
    for directory, target in _OWNER_PATHS.items():
        host = root / directory
        host.mkdir(mode=0o700)
        mounts.append({"hostPath": str(host), "containerPath": target, "readOnly": True})
    configuration = {
        "kind": "Cluster",
        "apiVersion": "kind.x-k8s.io/v1alpha4",
        "networking": {"apiServerAddress": "127.0.0.1"},
        "nodes": [{"role": "control-plane", "extraMounts": mounts}],
    }
    config = root / "kind-config.json"
    config.write_text(json.dumps(configuration), encoding="utf-8")
    environment = {
        **os.environ,
        "DOCKER_HOST": _DOCKER[2],
        "KIND_EXPERIMENTAL_PROVIDER": "docker",
    }
    subprocess.run(
        (
            str(kind),
            "create",
            "cluster",
            "--name",
            run,
            "--config",
            str(config),
            "--kubeconfig",
            str(kubeconfig),
            "--image",
            node_image,
            "--wait",
            "120s",
        ),
        check=True,
        timeout=220,
        env=environment,
    )
    kubeconfig.chmod(0o600)
    observed = _container(node)
    label = observed["Config"]["Labels"]
    if (
        observed["Name"] != "/" + node
        or observed["State"]["Running"] is not True
        or label.get("io.x-k8s.kind.cluster") != run
        or label.get("io.x-k8s.kind.role") != "control-plane"
    ):
        raise RuntimeError("Installed Smoke did not create the expected native node")
    kubectl = ("kubectl", "--kubeconfig", str(kubeconfig), "--context", f"kind-{run}")
    status = _read_json((*kubectl, "get", "node", node, "-o", "json"))
    namespace = _read_json((*kubectl, "create", "namespace", "dev", "-o", "json"))
    scope = InstalledSmokeScope(
        root,
        kind,
        run,
        node,
        observed["Id"],
        status["metadata"]["uid"],
        namespace["metadata"]["uid"],
        kubeconfig,
    )
    (root / "scope.json").write_text(
        json.dumps(
            {
                "cluster": scope.name,
                "directory": str(root),
                "node": scope.node,
                "containerId": scope.container_id,
                "nodeUid": scope.node_uid,
                "namespaceUid": scope.namespace_uid,
            }
        ),
        encoding="utf-8",
    )
    return scope


def delete_completed_smoke_scope(scope):
    """Dispose exactly the isolated run after the owning proof and diagnostics are retained."""
    current = _container(scope.node)
    if (
        current["Id"] != scope.container_id
        or current["Name"] != "/" + scope.node
        or current["Config"]["Labels"].get("io.x-k8s.kind.cluster") != scope.name
    ):
        raise RuntimeError("Smoke cleanup lost the exact native node claim")
    subprocess.run(
        (str(scope.kind), "delete", "cluster", "--name", scope.name, "--kubeconfig", str(scope.kubeconfig)),
        check=True,
        timeout=90,
        env={**os.environ, "DOCKER_HOST": _DOCKER[2], "KIND_EXPERIMENTAL_PROVIDER": "docker"},
    )


@dataclass(frozen=True)
class RetainedPod:
    name: str
    uid: str
    container_id: str

    @classmethod
    def read(cls, scope, name):
        result = subprocess.check_output(scope.kubectl("get", f"pod/{name}", "-o", "json"), timeout=15)
        pod = json.loads(result)
        [observed] = pod["status"]["containerStatuses"]
        if (
            pod["metadata"]["namespace"] != "dev"
            or pod["metadata"]["name"] != name
            or pod["metadata"].get("deletionTimestamp")
            or pod["spec"]["nodeName"] != scope.node
            or pod["status"]["phase"] != "Running"
            or observed["state"].get("running") is None
        ):
            raise RuntimeError(f"Expected the exact running fixture Pod {name}")
        return cls(name, pod["metadata"]["uid"], observed["containerID"])


@dataclass(frozen=True)
class OwnedForward:
    port: int
    target: RetainedPod
    process: subprocess.Popen

    def require_current(self, scope):
        if self.process.poll() is not None or self.target != RetainedPod.read(scope, self.target.name):
            raise RuntimeError("Installed Smoke lost an exact Pod forward")


def _port(pipe, remote_port):
    deadline = time.monotonic() + 15
    expected = re.compile(rf"(?m)^Forwarding from 127\.0\.0\.1:([0-9]{{1,5}}) -> {remote_port}\r?\n".encode())
    data = b""
    with selectors.DefaultSelector() as reader:
        reader.register(pipe, selectors.EVENT_READ)
        while len(data) < 4096:
            remaining = deadline - time.monotonic()
            if remaining <= 0 or not reader.select(remaining):
                break
            block = pipe.read(1024)
            if not block:
                break
            data += block
            match = expected.search(data)
            if match is not None and 0 < (local_port := int(match.group(1))) <= 65535:
                return local_port
    raise RuntimeError("Installed Smoke could not acquire its owned loopback port")


@contextmanager
def port_forward(scope, pod, port):
    if type(port) is not int or not 0 < port <= 65535 or pod != RetainedPod.read(scope, pod.name):
        raise ValueError("A known current Pod and valid fixture port are required")
    with subprocess.Popen(
        scope.kubectl("port-forward", "--address", "127.0.0.1", f"pod/{pod.name}", f":{port}"),
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        bufsize=0,
    ) as process:
        try:
            forward = OwnedForward(_port(process.stdout, port), pod, process)
            forward.require_current(scope)
            yield forward
            forward.require_current(scope)
        finally:
            if process.poll() is None:
                process.terminate()
                try:
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait(timeout=5)
