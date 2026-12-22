"""Private inputs and installed-object checks shared by native catalog stages."""

import hashlib
import json
import re
import subprocess

from kind_smoke_scope import DOCKER_ARGV_PREFIX

NAMESPACE = "dev"
SOURCE_DIR = "/var/lib/firemud-fixture/dev/authored-world-source"
_DIGEST = re.compile(r"sha256:[0-9a-f]{64}")
_INDEX_TYPES = {"application/vnd.oci.image.index.v1+json", "application/vnd.docker.distribution.manifest.list.v2+json"}
_MANIFEST_TYPES = {"application/vnd.oci.image.manifest.v1+json", "application/vnd.docker.distribution.manifest.v2+json"}
_CONFIG_TYPES = {"application/vnd.oci.image.config.v1+json", "application/vnd.docker.container.image.v1+json"}


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def read_json(path):
    return json.loads(path.read_bytes())


def save_receipt(root, filename, data):
    (root / filename).write_text(json.dumps(data, sort_keys=True) + "\n")
    return data


def run_bytes(command, supplied=None, *, timeout=30):
    result = subprocess.run(command, input=supplied, capture_output=True, timeout=timeout, check=False)
    if result.returncode:
        raise RuntimeError(f"{command[0]} failed during a native catalog stage ({result.returncode})")
    return result.stdout


def commands(root):
    scope = read_json(root / "scope.json")
    node = scope["node"]
    require(node == scope["cluster"] + "-control-plane", "Native catalog node differs from its scope")
    kube = ["kubectl", "--kubeconfig", str(root / "kubeconfig"), "-n", NAMESPACE, "--request-timeout=15s"]
    node_id = scope["containerId"]
    require(re.fullmatch(r"[0-9a-f]{64}", node_id), "Native catalog node container ID is invalid")
    actual_node = run(
        [
            *DOCKER_ARGV_PREFIX,
            "inspect",
            "--type",
            "container",
            "--format",
            '{{.Id}} {{.Name}} {{index .Config.Labels "io.x-k8s.kind.cluster"}} {{.State.Running}}',
            node_id,
        ]
    ).strip()
    require(
        actual_node == f"{node_id} /{node} {scope['cluster']} true",
        "Native catalog Kind container differs from its scope",
    )
    ctr = [*DOCKER_ARGV_PREFIX, "exec", node_id, "ctr", "-n", "k8s.io"]
    require(
        get(kube, "node", node)["metadata"]["uid"] == scope["nodeUid"], "Native catalog node UID differs from its scope"
    )
    require(
        get(kube, "namespace", NAMESPACE)["metadata"]["uid"] == scope["namespaceUid"],
        "Native catalog namespace UID differs from its scope",
    )
    return scope, kube, ctr


def run(command, supplied=None, *, timeout=30):
    return run_bytes(command, None if supplied is None else supplied.encode(), timeout=timeout).decode()


def get(kube, *args):
    return json.loads(run(kube + ["get", *args, "-o", "json"]))


def create(kube, objects, manifest):
    stream = "".join("---\n" + json.dumps(item, sort_keys=True) + "\n" for item in objects)
    manifest.write_text(stream, encoding="utf-8")
    run(kube + ["create", "-f", "-"], stream)


def postgres_pod(kube, receipt, *, timeout=None):
    pod = (
        get(kube, "pod", "postgres")
        if timeout is None else json.loads(run(kube + ["get", "pod", "postgres", "-o", "json"], timeout=timeout))
    )
    require(
        pod["metadata"]["uid"] == receipt["podUid"] and not pod["metadata"].get("deletionTimestamp"),
        "Native catalog Postgres does not match its installation receipt",
    )
    return pod


def runtime_ref(root, ctr, owner, head):
    pin = read_json(root / owner / "coherent-image-pin.json")
    ref, index, platform = (pin[key] for key in ("runtimeRef", "indexDigest", "platformDigest"))
    require(
        re.fullmatch(r"[0-9a-f]{40}", head) and pin["head"] == head,
        f"{owner} image head differs from the requested source",
    )
    require(_DIGEST.fullmatch(index) and _DIGEST.fullmatch(platform), f"{owner} image digests are invalid")
    rows = [row.split() for row in run(ctr + ["images", "ls"]).splitlines()[1:]]
    targets = [(row[1], row[2]) for row in rows if len(row) >= 3 and row[0] == ref]
    require(
        len(targets) == 1 and targets[0][1] == index,
        f"{owner} runtime reference differs from its retained OCI source digest",
    )
    ((media_type, digest),) = targets
    size = None
    for _ in range(8):
        require(media_type in _INDEX_TYPES | _MANIFEST_TYPES, f"{owner} image media type is invalid")
        manifest = oci_document(ctr, owner, digest, size)
        require(
            manifest.get("mediaType", media_type) == media_type and manifest.get("schemaVersion") == 2,
            f"{owner} OCI manifest metadata differs from its descriptor",
        )
        if media_type in _MANIFEST_TYPES:
            require(digest == platform, f"{owner} installed OCI platform digest differs from its source")
            config = manifest["config"]
            require(
                config["mediaType"] in _CONFIG_TYPES and pin.get("configDigest", config["digest"]) == config["digest"],
                f"{owner} installed OCI config differs from its source",
            )
            settings = oci_document(ctr, owner, config["digest"], config["size"])
            require(linux_amd64(settings), f"{owner} installed image config is not linux/amd64")
            return ref
        matching = [
            item
            for item in manifest["manifests"]
            if linux_amd64(item.get("platform", {})) or ("platform" not in item and item["mediaType"] in _INDEX_TYPES)
        ]
        require(len(matching) == 1, f"{owner} OCI index has no unique linux/amd64 route")
        (choice,) = matching
        media_type, digest, size = (choice[key] for key in ("mediaType", "digest", "size"))
    raise RuntimeError(f"{owner} OCI index nesting exceeds the verification bound")


def linux_amd64(platform):
    return (platform.get("os"), platform.get("architecture")) == ("linux", "amd64") and platform.get(
        "variant", ""
    ) == ""


def oci_document(ctr, owner, digest, size):
    require(_DIGEST.fullmatch(digest), f"{owner} OCI descriptor digest is invalid")
    raw = run_bytes(ctr + ["content", "get", digest])
    require(
        0 < len(raw) <= 4 * 1024 * 1024
        and (size is None or type(size) is int and len(raw) == size)
        and "sha256:" + hashlib.sha256(raw).hexdigest() == digest,
        f"{owner} OCI content differs from its retained descriptor",
    )
    document = json.loads(raw)
    require(isinstance(document, dict), f"{owner} OCI metadata must be an object")
    return document
