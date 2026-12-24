"""Create the disposable Linux Kind scope used by credential-free installed Smoke."""

import json
import os
import re
import secrets
import selectors
import subprocess
import sys
import time
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path

_OWNER_PATHS = {
    "world-hold": "/firemud-owner-hold",
    "coordination-hold": "/var/lib/firemud-fixture/dev/initial-login-coordination-hold",
}
ACTOR_OWNER_PATH = "/firemud-owner-fixture-actor"
ENTITY_WRITER_PATH = "/firemud-owner-fixture-entity-writer"
_PINNED_NODE_IMAGE = re.compile(r"kindest/node(?::v[0-9]+\.[0-9]+\.[0-9]+)?@sha256:[0-9a-f]{64}")
DOCKER_ARGV_PREFIX = ("docker", "--host", "unix:///var/run/docker.sock")
_KIND_CLUSTER_LABEL = "io.x-k8s.kind.cluster"
_VOLUME_PIN_FIELDS = ("Name", "Driver", "Scope", "Labels", "CreatedAt")
_ANONYMOUS_VOLUME_NAME = re.compile(r"[0-9a-f]{64}")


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
    namespace: str = "dev"

    def kubectl(self, *args):
        return (
            "kubectl",
            "--kubeconfig",
            str(self.kubeconfig),
            "--context",
            f"kind-{self.name}",
            "--namespace",
            self.namespace,
            *args,
        )


def _read_json(command, *, timeout=15):
    return json.loads(subprocess.check_output(command, timeout=timeout))


def _container(node):
    (observed,) = _read_json((*DOCKER_ARGV_PREFIX, "inspect", "--type", "container", node))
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
    owner_paths = dict(_OWNER_PATHS)
    if os.environ.get("FIREMUD_SMOKE_INSTALLED_ACTOR_ASSIGNMENT") == "true":
        # Standalone callers do not necessarily use run_installed_smoke.main's
        # import path setup. Resolve the sibling owner declarations locally.
        bootstrap = str(Path(__file__).resolve().parent.parent)
        sys.path.insert(0, bootstrap)
        try:
            from kind_shared_backing import ACTOR_CAPABILITY_CLAIM, ENTITY_WRITER_CLAIM
        finally:
            sys.path.pop(0)

        owner_paths.update({
            "actor-owner": f"/var/lib/firemud-fixture/dev/{ACTOR_CAPABILITY_CLAIM}",
            "actor-writer": f"/var/lib/firemud-fixture/dev/{ENTITY_WRITER_CLAIM}",
        })
    for directory, target in owner_paths.items():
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
        "DOCKER_HOST": DOCKER_ARGV_PREFIX[2],
        "KIND_EXPERIMENTAL_PROVIDER": "docker",
    }
    environment.pop("DOCKER_CONTEXT", None)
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
        or label.get(_KIND_CLUSTER_LABEL) != run
        or label.get("io.x-k8s.kind.role") != "control-plane"
    ):
        raise RuntimeError("Installed Smoke did not create the expected native node")
    kubectl = ("kubectl", "--kubeconfig", str(kubeconfig), "--context", f"kind-{run}")
    try:
        status = _read_json((*kubectl, "get", "node", node, "-o", "json"))
    except (LookupError, OSError, RuntimeError, TypeError, ValueError, subprocess.SubprocessError) as error:
        error.add_note(
            "Native node inspection failed after Kind creation; setup residue may remain. "
            "No automatic cleanup was attempted."
        )
        raise
    try:
        namespace = _read_json((*kubectl, "create", "namespace", "dev", "-o", "json"))
    except Exception as namespace_error:
        # Even an ambiguous reply cannot hand off ownership: no scope can
        # leave this function until successful namespace creation and setup.
        try:
            container_id = observed["Id"]
            if not isinstance(container_id, str) or not re.fullmatch(r"[0-9a-f]{64}", container_id):
                raise RuntimeError("Smoke setup did not capture an exact native node ID")
            owner = {"cluster": run, "node": node, "containerId": container_id}
            volume = capture_cleanup_volume(owner)
            delete_completed_smoke_scope(owner, volume)
            verify_smoke_scope_disposed(owner, volume)
        except (LookupError, OSError, RuntimeError, TypeError, ValueError, subprocess.SubprocessError) as cleanup_error:
            namespace_error.add_note(f"Native scope setup cleanup could not be confirmed ({type(cleanup_error).__name__}).")
        else:
            namespace_error.add_note("The runner-owned native scope was disposed before installation.")
        raise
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
    try:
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
    except (OSError, TypeError, ValueError) as error:
        error.add_note(
            "Installed Smoke scope persistence failed; setup residue may remain. "
            "No automatic cleanup was attempted."
        )
        raise
    return scope


def _docker_names(*args):
    return subprocess.check_output((*DOCKER_ARGV_PREFIX, *args), text=True, timeout=15).splitlines()


def _cleanup_node(scope):
    container_id = scope["containerId"]
    node = scope["node"]
    cluster = scope["cluster"]
    filters = (f"id={container_id}", f"name=^/{re.escape(node)}$", f"label={_KIND_CLUSTER_LABEL}={cluster}")
    matches = [
        _docker_names("container", "ls", "--all", "--quiet", "--no-trunc", "--filter", selector) for selector in filters
    ]
    if not any(matches):
        return None
    if any(match != [container_id] for match in matches):
        raise RuntimeError("Smoke cleanup found a conflicting native node")
    current = _container(container_id)
    labels = current["Config"]["Labels"]
    if (
        current["Id"] != container_id
        or current["Name"] != "/" + node
        or labels.get(_KIND_CLUSTER_LABEL) != cluster
        or labels.get("io.x-k8s.kind.role") != "control-plane"
    ):
        raise RuntimeError("Smoke cleanup lost the exact native node claim")
    return current


def _cleanup_volume_name(container):
    mounts = [mount for mount in container["Mounts"] if mount["Type"] == "volume"]
    if len(mounts) != 1 or mounts[0]["Destination"] != "/var":
        raise RuntimeError("Smoke cleanup expected one native node volume at /var")
    return mounts[0]["Name"]


def _validate_volume_pin(volume):
    if (
        set(volume) != set(_VOLUME_PIN_FIELDS)
        or not isinstance(volume["Name"], str)
        or not _ANONYMOUS_VOLUME_NAME.fullmatch(volume["Name"])
        or volume["Driver"] != "local"
        or volume["Scope"] != "local"
        or volume["Labels"] != {"com.docker.volume.anonymous": ""}
        or not isinstance(volume["CreatedAt"], str)
        or not volume["CreatedAt"].strip()
    ):
        raise RuntimeError("Smoke cleanup expected an exact anonymous local volume pin")


def _read_cleanup_volume(name):
    if not isinstance(name, str) or not _ANONYMOUS_VOLUME_NAME.fullmatch(name):
        raise RuntimeError("Smoke cleanup expected an anonymous volume name")
    matches = _docker_names("volume", "ls", "--quiet", "--filter", f"name=^{name}$")
    if not matches:
        return None
    if matches != [name]:
        raise RuntimeError("Smoke cleanup found an ambiguous volume")
    (observed,) = _read_json((*DOCKER_ARGV_PREFIX, "volume", "inspect", name))
    volume = {field: observed[field] for field in _VOLUME_PIN_FIELDS}
    _validate_volume_pin(volume)
    if volume["Name"] != name:
        raise RuntimeError("Smoke cleanup found an unexpected volume name")
    return volume


def _read_pinned_volume(volume):
    observed = _read_cleanup_volume(volume["Name"])
    if observed is not None and observed != volume:
        raise RuntimeError("Smoke cleanup lost the exact anonymous volume claim")
    return observed


def capture_cleanup_volume(scope: dict) -> dict:
    """Pin the sole anonymous volume on the original run-owned node before deletion."""
    node = _cleanup_node(scope)
    if node is None:
        raise RuntimeError("Smoke cleanup cannot pin a volume with the native node absent")
    volume = _read_cleanup_volume(_cleanup_volume_name(node))
    if volume is None:
        raise RuntimeError("Smoke cleanup could not observe the native node volume")
    return volume


def delete_completed_smoke_scope(scope: dict, volume: dict) -> None:
    """Dispose the original node and recover any residual pinned anonymous volume."""
    _validate_volume_pin(volume)
    node = _cleanup_node(scope)
    if node is not None:
        if _cleanup_volume_name(node) != volume["Name"] or _read_pinned_volume(volume) is None:
            raise RuntimeError("Smoke cleanup could not confirm the node's pinned volume")
        removal_error = None
        try:
            subprocess.run(
                (*DOCKER_ARGV_PREFIX, "container", "rm", "--force", "--volumes", scope["containerId"]),
                check=True,
                timeout=90,
            )
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired) as error:
            removal_error = error
        if _cleanup_node(scope) is not None:
            raise RuntimeError("Smoke cleanup could not confirm removal of the exact native node") from removal_error
    if _read_pinned_volume(volume) is not None:
        subprocess.run((*DOCKER_ARGV_PREFIX, "volume", "rm", volume["Name"]), check=True, timeout=15)


def verify_smoke_scope_disposed(scope: dict, volume: dict) -> None:
    """Independently confirm the original node and pinned anonymous volume are absent."""
    _validate_volume_pin(volume)
    if _cleanup_node(scope) is not None or _read_pinned_volume(volume) is not None:
        raise RuntimeError("Smoke cleanup could not verify disposal of the native scope")


@dataclass(frozen=True)
class RetainedPod:
    name: str
    uid: str
    container_id: str

    @classmethod
    def read(cls, scope, name, *, cap_timeout=None):
        timeout = 15 if cap_timeout is None else cap_timeout(15)
        result = subprocess.check_output(scope.kubectl("get", f"pod/{name}", "-o", "json"), timeout=timeout)
        pod = json.loads(result)
        [observed] = pod["status"]["containerStatuses"]
        if (
            pod["metadata"]["namespace"] != getattr(scope, "namespace", "dev")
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

    def require_current(self, scope, *, cap_timeout=None):
        if self.process.poll() is not None or self.target != RetainedPod.read(
            scope, self.target.name, cap_timeout=cap_timeout,
        ):
            raise RuntimeError("Installed Smoke lost an exact Pod forward")


def _port(pipe, remote_port, *, cap_timeout=None):
    deadline = time.monotonic() + 15
    expected = re.compile(rf"(?m)^Forwarding from 127\.0\.0\.1:([0-9]{{1,5}}) -> {remote_port}\r?\n".encode())
    data = b""
    with selectors.DefaultSelector() as reader:
        reader.register(pipe, selectors.EVENT_READ)
        while len(data) < 4096:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                break
            if cap_timeout is not None:
                remaining = cap_timeout(remaining)
            if not reader.select(remaining):
                break
            block = pipe.read(1024)
            if not block:
                break
            data += block
            match = expected.search(data)
            if match is not None and 0 < (local_port := int(match.group(1))) <= 65535:
                return local_port
    raise RuntimeError("Installed Smoke could not acquire its owned loopback port")


def _stop_owned_forward(process, cap_timeout, *, immediate=False):
    if process.poll() is not None:
        return
    if immediate:
        process.kill()
        process.wait(timeout=5)
        return
    try:
        grace = 5 if cap_timeout is None else cap_timeout(5)
    except BaseException:
        # Receiver loss forbids further probes, not disposal of our exact child.
        process.kill()
        process.wait(timeout=5)
        raise
    process.terminate()
    try:
        process.wait(timeout=grace)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait(timeout=5)


@contextmanager
def port_forward(scope, pod, port, *, cap_timeout=None):
    if type(port) is not int or not 0 < port <= 65535 or pod != RetainedPod.read(
        scope, pod.name, cap_timeout=cap_timeout,
    ):
        raise ValueError("A known current Pod and valid fixture port are required")
    if cap_timeout is not None:
        cap_timeout(15)
    with subprocess.Popen(
        scope.kubectl("port-forward", "--address", "127.0.0.1", f"pod/{pod.name}", f":{port}"),
        stdout=subprocess.PIPE,
        stderr=subprocess.STDOUT,
        bufsize=0,
    ) as process:
        try:
            forward = OwnedForward(_port(process.stdout, port, cap_timeout=cap_timeout), pod, process)
            forward.require_current(scope, cap_timeout=cap_timeout)
            yield forward
            forward.require_current(scope, cap_timeout=cap_timeout)
        except BaseException:
            # Keep the originating failure if we can still reap our exact child.
            _stop_owned_forward(process, cap_timeout, immediate=cap_timeout is not None)
            raise
        else:
            _stop_owned_forward(process, cap_timeout)
            if cap_timeout is not None:
                cap_timeout(5)
