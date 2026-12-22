"""Create fresh identities and immutable TLS inputs for the explicitly owned fixture."""

import base64
import hashlib
import json
import os
import runpy
import subprocess
import sys
from pathlib import Path

repo, root = (Path(value).resolve(strict=True) for value in sys.argv[1:])
scope = json.loads((root / "scope.json").read_bytes())
node = scope["node"]
cluster = scope["cluster"]
ns = "dev"
kube = ["kubectl", "--kubeconfig", str(root / "kubeconfig"), "-n", ns, "--request-timeout=10s"]
sys.path.insert(0, str(repo / "dev-tools/hosted/account-bootstrap"))
from kind_claimed_fixture_capability import KindClaimReadback, serialize_kind_claimed_fixture_capability
from kind_installed_issuer_layout import installed_issuer_layout


def run(command, body=None):
    return subprocess.check_output(command, input=body, text=True, stderr=subprocess.DEVNULL)


def get(*values):
    return json.loads(run(kube + ["get", *values, "-o", "json"]))


def native_node():
    return json.loads(run(["docker", "--host", "unix:///var/run/docker.sock", "inspect", "--type", "container", node]))[0]


backing = json.loads((root / "world-backing-receipt.json").read_bytes())
node_uid, namespace_uid, container_id = scope["nodeUid"], scope["namespaceUid"], scope["containerId"]
if get("node", node)["metadata"]["uid"] != node_uid or backing["nodeUid"] != node_uid:
    raise RuntimeError("Owner inputs differ from the retained Kind node")
if get("namespace", ns)["metadata"]["uid"] != namespace_uid:
    raise RuntimeError("Owner inputs differ from the retained Kind namespace")
docker_node = native_node()
if docker_node["Id"] != container_id:
    raise RuntimeError("Owner inputs differ from the retained Kind container")

fixture = runpy.run_path(str(repo / "dev-tools/smoke/pre-v1-signer-fixtures.py"))
network = docker_node["NetworkSettings"]["Networks"]["kind"]["NetworkID"]
run_claim = {"run": cluster, "container": container_id, "network": network}
claim_bytes = fixture["canonical_json"](run_claim)
owner_receipt = fixture["canonical_json"]({"node": node_uid, "namespace": namespace_uid})
keys = root / "keys"
keys.mkdir(mode=0o700, exist_ok=True)
if not (keys / "ca.crt").is_file():
    run(
        [
            "openssl",
            "req",
            "-new",
            "-x509",
            "-newkey",
            "rsa:2048",
            "-nodes",
            "-days",
            "2",
            "-sha256",
            "-subj",
            f"/CN={cluster}",
            "-addext",
            "basicConstraints=critical,CA:TRUE",
            "-addext",
            "keyUsage=critical,keyCertSign,cRLSign",
            "-keyout",
            str(keys / "ca.key"),
            "-out",
            str(keys / "ca.crt"),
        ]
    )
services = (
    "account-service",
    "automation-scripting-service",
    "entity-management-service",
    "game-design-service",
    "game-logic-service",
    "game-session-service",
    "social-groups-service",
    "world-management-service",
    "gateway",
    "tcp-proxy-service",
)
for service in services:
    if (keys / f"{service}.crt").is_file() and (keys / f"{service}.key").is_file():
        continue
    certificate_workload = "spring-cloud-gateway" if service == "gateway" else service
    run(
        [
            "bash",
            str(repo / "dev-tools/certs/generate-dev-certs.sh"),
            "--workload",
            str(keys / "ca.crt"),
            str(keys / "ca.key"),
            str(keys / f"{service}.crt"),
            str(keys / f"{service}.key"),
            ns,
            certificate_workload,
        ]
    )
for role in ("account-jwt-materializer", "account-jwt-readiness-harness", "firemud-play-websocket-smoke"):
    fixture["leaf"](keys, keys / role, role, [f"URI:spiffe://firemud/ns/dev/sa/{role}"], True)
    (keys / role / "ca.crt").write_bytes((keys / "ca.crt").read_bytes())
objects = []
for service in services:
    payload = {
        label: base64.b64encode((keys / file).read_bytes()).decode()
        for label, file in {"ca.crt": "ca.crt", "client.crt": f"{service}.crt", "client.key": f"{service}.key"}.items()
    }
    objects.append(
        {
            "apiVersion": "v1",
            "kind": "Secret",
            "metadata": {"namespace": ns, "name": f"{service}-tls"},
            "type": "Opaque",
            "immutable": True,
            "data": payload,
        }
    )
stream = "".join("---\n" + json.dumps(obj, sort_keys=True) + "\n" for obj in objects)
(root / "authored-tls-stage.yaml").write_text(stream)
run(kube + ["create", "-f", "-"], stream)
for obj in objects:
    name = obj["metadata"]["name"]
    live = get("secret", name)
    assert live["immutable"] is True and live["data"] == obj["data"]


def current(readback):
    if (
        not isinstance(readback, KindClaimReadback)
        or readback.run_id != cluster
        or readback.project_id != cluster
        or readback.namespace != ns
        or readback.namespace_uid != namespace_uid
        or readback.node != node
        or readback.node_uid != node_uid
        or readback.network_id != network
        or readback.claim_bytes != claim_bytes
        or readback.runtime_identity_receipt != owner_receipt
    ):
        return False
    observed = native_node()
    if (
        observed["Id"] != container_id
        or observed["NetworkSettings"]["Networks"]["kind"]["NetworkID"] != network
        or get("node", node)["metadata"]["uid"] != node_uid
        or get("namespace", ns)["metadata"]["uid"] != namespace_uid
    ):
        return False
    for service in ("game-session-service", "world-management-service"):
        secret = get("secret", f"{service}-tls")
        if (
            secret["immutable"] is not True
            or base64.b64decode(secret["data"]["client.crt"]) != (keys / f"{service}.crt").read_bytes()
            or base64.b64decode(secret["data"]["ca.crt"]) != (keys / "ca.crt").read_bytes()
        ):
            return False
    return True


capability = serialize_kind_claimed_fixture_capability(
    run_id=cluster,
    project_id=cluster,
    namespace=ns,
    namespace_uid=namespace_uid,
    node=node,
    node_uid=node_uid,
    network_id=network,
    claim_bytes=claim_bytes,
    runtime_identity_receipt=owner_receipt,
    game_session_client_pem=(keys / "game-session-service.crt").read_bytes(),
    world_management_client_pem=(keys / "world-management-service.crt").read_bytes(),
    ca_pem=(keys / "ca.crt").read_bytes(),
    require_current_owner=current,
)
(root / "capability.json").write_bytes(capability)
issuer_input = {}
if os.environ.get("FIREMUD_SMOKE_INSTALLED_ISSUER_BOOTSTRAP") == "true":
    issuer_layout = installed_issuer_layout(cluster, ns, capability)
    layout_path = root / "coordination-hold" / "issuer-layout.json"
    with os.fdopen(os.open(layout_path, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o400), "wb") as layout:
        layout.write(issuer_layout)
    issuer_input["issuerLayoutSha256"] = hashlib.sha256(issuer_layout).hexdigest()
print(
    json.dumps(
        {
            "cluster": cluster,
            "namespaceUid": namespace_uid,
            "nodeUid": node_uid,
            "immutableWorkloadTls": list(services),
            "claimDigest": "sha256:" + hashlib.sha256(claim_bytes).hexdigest(),
            "freshCapability": True,
            **issuer_input,
            "installationPinPublished": False,
        }
    )
)
