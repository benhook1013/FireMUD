"""Import and independently read back one pinned image on a held fixture node."""

import json
import os
import re
import stat
import subprocess
import tempfile
from dataclasses import dataclass
from pathlib import Path

from kind_application_custody import FixtureInstallationCustody
from kind_local_oci_archive import _CHUNK_SIZE, _MAX_ARCHIVE, LocalOciImage, _OpenedArchive, verify_local_oci_archive

_DOCKER_TARGET = "unix:///var/run/docker.sock"
_CLUSTER = re.compile(r"firemud-[a-z0-9](?:[a-z0-9-]{0,47}[a-z0-9])?")
_NODE_ID = re.compile(r"[0-9a-f]{64}")
_DIGEST = re.compile(r"sha256:[0-9a-f]{64}")


@dataclass(frozen=True)
class KindImageNode:
    """The installation runner retains this identity from its fresh cluster claim."""

    cluster_name: str
    container_id: str
    node_image_digest: str

    def __post_init__(self):
        if (
            not _CLUSTER.fullmatch(self.cluster_name)
            or not _NODE_ID.fullmatch(self.container_id)
            or not _DIGEST.fullmatch(self.node_image_digest)
        ):
            raise ValueError("Exact fixture Kind node identity is required")

    @property
    def node_name(self) -> str:
        return f"{self.cluster_name}-control-plane"


def install_verified_oci_image(
    custody: FixtureInstallationCustody,
    node: KindImageNode,
    *,
    kind_binary: Path,
    archive: Path,
    source_reference: str,
    platform_manifest_digest: str,
) -> LocalOciImage:
    """Load only in the owner mutation phase and retain the exact installed manifest pin."""
    if not kind_binary.is_absolute() or not archive.is_absolute():
        raise ValueError("Absolute fixture tool and archive paths are required")
    environment = {
        **{key: os.environ[key] for key in ("PATH", "HOME") if key in os.environ},
        "DOCKER_HOST": _DOCKER_TARGET,
        "KIND_EXPERIMENTAL_PROVIDER": "docker",
    }
    docker = ("docker", "--host", _DOCKER_TARGET)

    def load_and_readback():
        # Kind reopens its input by pathname. Only pass a snapshot owned
        # by this invocation, never the producer's original pathname.
        with tempfile.TemporaryDirectory(prefix="firemud-image-") as directory:
            snapshot = Path(directory, "verified.oci.tar")
            _snapshot_archive(archive, snapshot)
            image = verify_local_oci_archive(snapshot, source_reference, platform_manifest_digest)
            _require_node(docker, environment, node)
            _run(
                (str(kind_binary), "load", "image-archive", str(snapshot),
                 "--name", node.cluster_name, "--nodes", node.node_name),
                environment,
                180,
            )
        _require_node(docker, environment, node)
        images = (*docker, "exec", node.container_id, "ctr", "--namespace", "k8s.io", "images")
        rows = _run((*images, "list"), environment, 15)
        if not _image_digest(rows, image.image_reference, platform_manifest_digest):
            # Kind's native OCI import may provide a digest alias for the outer
            # index only. Bind the missing platform alias to its verified tag.
            if not _image_digest(rows, source_reference, platform_manifest_digest):
                raise ValueError("Fixture Kind node did not retain the verified source tag")
            _run((*images, "tag", source_reference, image.image_reference), environment, 15)
            _require_node(docker, environment, node)
            rows = _run((*images, "list"), environment, 15)
            if not _image_digest(rows, image.image_reference, platform_manifest_digest):
                raise ValueError("Fixture Kind node did not retain the verified image by manifest digest")
        _require_node(docker, environment, node)
        cri = (*docker, "exec", node.container_id, "crictl",
               "--image-endpoint", "unix:///run/containerd/containerd.sock",
               "inspecti", "--output", "json", image.image_reference)
        _require_cri_image(_run(cri, environment, 15), image)
        _require_node(docker, environment, node)
        return image

    return custody.mutate_installation(load_and_readback)


def _require_cri_image(raw, image):
    try:
        observed = json.loads(raw)
    except (TypeError, ValueError) as exc:
        raise ValueError("Fixture CRI image identity is unavailable") from exc
    status = observed.get("status") if isinstance(observed, dict) else None
    digests = status.get("repoDigests") if isinstance(status, dict) else None
    if (
        not isinstance(digests, list)
        or not all(isinstance(digest, str) for digest in digests)
        or digests.count(image.image_reference) != 1
        or status.get("id") != image.config_digest
    ):
        raise ValueError("Fixture CRI did not resolve the verified image by exact manifest reference")


def _image_digest(rows, reference, expected):
    candidates = [columns for row in rows.splitlines() if (columns := row.split()) and columns[0] == reference]
    if not candidates:
        return False
    if len(candidates) != 1 or len(candidates[0]) < 3 or candidates[0][2] != expected:
        raise ValueError("Fixture Kind node retained a conflicting image reference")
    return True


def _snapshot_archive(archive, snapshot):
    with os.fdopen(os.open(archive, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb", buffering=0) as incoming:
        initial = os.fstat(incoming.fileno())
        if not stat.S_ISREG(initial.st_mode) or not 0 < initial.st_size <= _MAX_ARCHIVE:
            raise ValueError("expected a bounded regular OCI archive")
        source = _OpenedArchive(incoming, initial.st_size)
        with snapshot.open("xb") as destination:
            for chunk in iter(lambda: source.read(_CHUNK_SIZE), b""):
                destination.write(chunk)
        final = os.fstat(incoming.fileno())
        if (initial.st_size, initial.st_mtime_ns, initial.st_ctime_ns) != (
            final.st_size, final.st_mtime_ns, final.st_ctime_ns
        ):
            raise ValueError("OCI archive changed during snapshot")


def _require_node(docker, environment, node):
    raw = _run((*docker, "inspect", "--type", "container", node.container_id), environment, 15)
    observed = json.loads(raw)
    if not isinstance(observed, list) or len(observed) != 1 or not isinstance(observed[0], dict):
        raise ValueError("Fixture Kind node identity is unavailable")
    current = observed[0]
    labels = current.get("Config", {}).get("Labels") or {}
    if (
        current.get("Id") != node.container_id
        or current.get("Name") != f"/{node.node_name}"
        or current.get("Image") != node.node_image_digest
        or current.get("State", {}).get("Running") is not True
        or labels.get("io.x-k8s.kind.cluster") != node.cluster_name
        or labels.get("io.x-k8s.kind.role") != "control-plane"
    ):
        raise ValueError("Fixture Kind node differs from its retained claim")


def _run(command, environment, timeout_seconds):
    result = subprocess.run(
        command, env=environment, timeout=timeout_seconds, capture_output=True, check=True, text=True,
    )
    return result.stdout
