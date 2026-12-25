"""Serve the real installation held by the fresh isolated Kind run owner."""

import base64
import fcntl
import hashlib
import json
import os
import re
import subprocess
import sys
import time
from copy import deepcopy
from functools import lru_cache
from pathlib import Path
from stat import S_ISDIR
from uuid import UUID, uuid4

import yaml
from kind_account_api_projection import TRUST_KEYS, TRUST_ROOT
from kind_application_custody import FixtureInstallationCustody
from kind_catalog_output_readback import CatalogOutputReadback, _validate
from kind_endpoint_readback import _complete_items
from kind_first_open_lifecycle import first_open_owner_families
from kind_first_open_storage import FIRST_OPEN_DATABASE_ROLE, FIRST_OPEN_LIFECYCLE_PASSWORD, FIRST_OPEN_LIFECYCLE_ROLE
from kind_installed_play_manifest import InstalledPlayManifest, serve_installed_play_fixture
from kind_live_coordination_owner import _api_client, read_current_kind_lists
from kind_play_mutation_fence import FenceIdentity, denial_probe, render_fence, verify_fence
from kind_receiver_lineage import VerifiedGameSessionPod
from kind_serial_hold import current_read_deadline, current_read_seconds, parallel_current_reads, terminal_read_seconds
from kind_shared_backing import ACTOR_CAPABILITY_CLAIM, CATALOG_OUTPUT_CLAIM, ENTITY_WRITER_CLAIM
from kind_smoke_catalog_provenance import write_catalog_provenance
from kind_smoke_catalog_publication import METADATA_FORMAT, PROBE, Publication, parse_probe, wait_for_publication
from kind_smoke_fence_http import read_fence_status
from kind_smoke_scope import ACTOR_OWNER_PATH, DOCKER_ARGV_PREFIX, ENTITY_WRITER_PATH
from kind_world_socket_backing import (
    NODE_SOCKET_DIR,
    SOCKET_NAME,
    WORLD_SOCKET_DIR,
    OwnerSocketWitness,
    verify_world_socket_backing,
)
from native_owner_migrations import GAME_LOGIC_MIGRATION_RECEIPT, first_open_migration_bindings
from stage_game_logic import GAME_LOGIC, GAME_LOGIC_STAGE_RECEIPT

_HELD_GRPC_SERVICES = ("account-service", "game-design-service", "game-session-service", "world-management-service")
_WORLD_LIST_RESOURCES = {
    "pods": ("v1", "Pod", "dev"),
    "deployments": ("apps/v1", "Deployment", "dev"),
    "replicasets": ("apps/v1", "ReplicaSet", "dev"),
    "services": ("v1", "Service", "dev"),
    "configmaps": ("v1", "ConfigMap", "dev"),
    "secrets": ("v1", "Secret", "dev"),
    "persistentvolumeclaims": ("v1", "PersistentVolumeClaim", "dev"),
    "serviceaccounts": ("v1", "ServiceAccount", "dev"),
    "roles": ("rbac.authorization.k8s.io/v1", "Role", "dev"),
    "rolebindings": ("rbac.authorization.k8s.io/v1", "RoleBinding", "dev"),
    "nodes": ("v1", "Node", None),
    "persistentvolumes": ("v1", "PersistentVolume", None),
    "namespaces": ("v1", "Namespace", None),
    "clusterroles": ("rbac.authorization.k8s.io/v1", "ClusterRole", None),
    "clusterrolebindings": ("rbac.authorization.k8s.io/v1", "ClusterRoleBinding", None),
}


def _read_current_kube_json(kube, *args):
    timeout = current_read_seconds(15)
    request_ms = min(8_000, int(timeout * 1_000))
    if request_ms <= 0:
        raise TimeoutError("native CURRENT resource-list budget exhausted")
    command = [
        f"--request-timeout={request_ms}ms" if arg == "--request-timeout=8s" and request_ms < 8_000 else arg
        for arg in kube
    ] + ["get", *args]
    return json.loads(subprocess.check_output(command, timeout=timeout))


def _read_current_resource_list(kube, resources):
    return _read_current_kube_json(kube, *resources, "-o", "json")


def _read_current_world_objects(api, resources):
    selections = [(resource, *_WORLD_LIST_RESOURCES[resource]) for resource in resources.split(",")]
    paths = tuple(
        f"/{'api' if version == 'v1' else 'apis'}/{version}"
        f"{'/namespaces/dev' if namespace else ''}/{resource}"
        for resource, version, _, namespace in selections
    )
    objects = []
    for (_, version, kind, namespace), document in zip(selections, read_current_kind_lists(api, paths), strict=True):
        members = _complete_items(document, version, f"{kind}List")
        list_meta = document["metadata"]
        remaining = list_meta.get("remainingItemCount", 0)
        if list_meta.get("continue", "") != "" or type(remaining) is not int or remaining != 0:
            raise ValueError("Installed World API read requires a complete list")
        names = set()
        for member in members:
            metadata = member.get("metadata") if type(member) is dict else None
            if (
                type(metadata) is not dict
                or type(metadata.get("name")) is not str or not metadata["name"] or metadata["name"] in names
                or type(metadata.get("uid")) is not str or not metadata["uid"]
                or metadata.get("namespace") != namespace
                or member.get("apiVersion", version) != version
                or member.get("kind", kind) != kind
            ):
                raise ValueError("Installed World API list member differs from its kind or scope")
            names.add(metadata["name"])
            objects.append({**member, "apiVersion": version, "kind": kind})
    return objects


def _read_owned_content(command):
    # Outside the serial CURRENT scope this retains the preflight timeout.
    return subprocess.check_output(command, timeout=current_read_seconds(15))


def application_endpoint_witness(resource, services, pods, node, *, workloads=_HELD_GRPC_SERVICES):
    """Pin the ready application endpoints used by first OPEN behind the fence."""
    slices = _complete_items(resource, "discovery.k8s.io/v1", "EndpointSliceList")
    witness = {}
    for name in workloads:
        service = services[name]
        pod = pods[name]
        service_uid = service["metadata"]["uid"]
        selected = [
            item
            for item in slices
            if item["metadata"].get("labels", {}).get("kubernetes.io/service-name") == name
            or any(ref.get("uid") == service_uid for ref in item["metadata"].get("ownerReferences", ()))
        ]
        if len(selected) != 1:
            raise ValueError(f"{name} does not have one installed EndpointSlice")
        [candidate] = selected
        meta = candidate["metadata"]
        owners = meta.get("ownerReferences", ())
        labels = meta.get("labels", {})
        owner = {"apiVersion": "v1", "kind": "Service", "name": name, "uid": service_uid, "controller": True}
        ports = sorted((port["name"], port["port"], port["protocol"]) for port in candidate["ports"])
        expected_ports = sorted(
            (port["name"], port["targetPort"], port.get("protocol", "TCP")) for port in service["spec"]["ports"]
        )
        if (
            meta.get("namespace") != "dev"
            or meta.get("deletionTimestamp")
            or labels.get("kubernetes.io/service-name") != name
            or labels.get("endpointslice.kubernetes.io/managed-by") != "endpointslice-controller.k8s.io"
            or len(owners) != 1
            or any(owners[0].get(key) != value for key, value in owner.items())
            or candidate["addressType"] != "IPv4"
            or ports != expected_ports
            or ("grpc", 6565, "TCP") not in ports
            or len(candidate["endpoints"]) != 1
        ):
            raise ValueError(f"{name} EndpointSlice does not match the installed Service")
        [endpoint] = candidate["endpoints"]
        ref = endpoint.get("targetRef", {})
        target = {"kind": "Pod", "namespace": "dev", "name": pod["metadata"]["name"], "uid": pod["metadata"]["uid"]}
        if (
            endpoint.get("addresses") != [pod["status"]["podIP"]]
            or endpoint.get("nodeName") != node
            or endpoint.get("conditions") != {"ready": True, "serving": True, "terminating": False}
            or any(ref.get(key) != value for key, value in target.items())
        ):
            raise ValueError(f"{name} EndpointSlice is not ready on the pinned Pod")
        witness[name] = (str(UUID(meta["uid"])), service["spec"]["clusterIP"])
    return witness


def _delete_uncommitted_fence(run, kube, fence, fence_identities, encoded):
    first_failure = None
    for definition, pin in reversed(tuple(zip(fence, fence_identities))):
        group = "admissionregistration.k8s.io/v1"
        resource = {
            "ValidatingAdmissionPolicy": "validatingadmissionpolicies",
            "ValidatingAdmissionPolicyBinding": "validatingadmissionpolicybindings",
        }[definition["kind"]]
        name = definition["metadata"]["name"]
        try:
            run(
                kube + ["delete", "--raw", f"/apis/{group}/{resource}/{name}", "-f", "-"],
                encoded({"apiVersion": "v1", "kind": "DeleteOptions", "preconditions": {"uid": pin.uid}}),
            )
        except (OSError, subprocess.SubprocessError) as failure:
            if first_failure is not None:
                raise RuntimeError("Both uncommitted fence deletions failed") from first_failure
            first_failure = failure
    if first_failure is not None:
        raise first_failure


def retained_termination_sql(root, dispatch, execute):
    """Retain the exact dispatch before the first owner mutation.

    From here a missing termination receipt means the outcome is unknown, never that
    termination did not start.
    """
    from run_installed_smoke import WORLD_TERMINATION_DISPATCH, publish_cleanup_record

    def write(*args):
        publish_cleanup_record(root / WORLD_TERMINATION_DISPATCH, dispatch)
        return execute(*args)

    return write


def _complete_with_held_client_check(serve, before_check_clients, after_terminal, retain_termination):
    """Retain the protected termination before propagating a held-client refusal."""
    client_failure = None

    def check_clients(terminal):
        nonlocal client_failure
        before_check_clients(terminal)
        try:
            if after_terminal is not None:
                after_terminal(terminal)
        except (OSError, ValueError, RuntimeError, subprocess.SubprocessError) as failure:
            # Close the authenticated fixture while the same authority is held,
            # then propagate the original failed client proof to the Smoke gate.
            client_failure = failure
            print(f"Installed held client failed: {type(failure).__name__}: {failure}", flush=True)

    result = serve(check_clients)
    try:
        termination = retain_termination(result)
    except Exception as cleanup_failure:
        if client_failure is not None:
            raise client_failure from cleanup_failure
        raise
    if client_failure is not None:
        raise client_failure
    return termination


def hold_installed_world(
    repo, root, *, coordination_endpoint=None, coordinate=None, after_terminal=None, held_login_storage=False,
    issuer_backing=None, include_actor_placement=False, include_game_logic=False,
    before_publication,
):
    """Use actual installed owner evidence from this fresh run through first OPEN."""
    scope = json.loads((root / "scope.json").read_bytes())
    world_socket = json.loads((root / "world-backing-receipt.json").read_bytes())
    owner_input = json.loads((root / "owner-inputs-receipt.json").read_bytes())
    saved_lineages = json.loads((root / "lineages.json").read_bytes())
    catalog_mount = json.loads((root / "game-session-catalog-private-mount.json").read_bytes())
    node = scope["node"]
    home = Path(scope["directory"]) / "world-hold"
    owner_lock = (root / "native-first-open-owner.lock").open("a")
    fcntl.flock(owner_lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
    if (home / "expected-digest").exists():
        raise RuntimeError("This run already issued an immutable World installation hold")
    kube = ["kubectl", "--kubeconfig", str(root / "kubeconfig"), "-n", "dev", "--request-timeout=8s"]
    current_api = _api_client(kube, scope["cluster"], root)
    node_exec = [*DOCKER_ARGV_PREFIX, "exec", scope["containerId"]]
    head = subprocess.check_output(["git", "-C", str(repo), "rev-parse", "HEAD"], text=True).strip()
    assert re.fullmatch(r"[0-9a-f]{40}", head)
    cast = {
        "game-session-service": "game-session-runtime-family-catalog/v1",
        "world-management-service": "world-runtime-family-catalog/v1",
    }
    observers = {"automation-scripting-service", "social-groups-service", "entity-management-service"}
    nonowners = observers | {
        "account-service",
        "game-design-service",
        "account-jwt-materializer",
        "postgres",
        "redis-cache",
        "redis-coord",
        "redis-coord-replica",
        "spring-cloud-gateway",
        "tcp-proxy-service",
    }
    held_grpc_services = _HELD_GRPC_SERVICES
    if include_game_logic:
        nonowners.add(GAME_LOGIC)
        held_grpc_services = (*held_grpc_services, GAME_LOGIC)
    stage_paths = sorted(
        (*root.glob("authored-*.yaml"), *((root / "coordination").glob("authored-stage-*.yaml"))),
        key=lambda p: (p.stat().st_mtime_ns, str(p)),
    )

    def digest(data):
        return "sha256:" + hashlib.sha256(data).hexdigest()

    def run(command, payload=None):
        return subprocess.check_output(command, input=payload, timeout=15)

    def read(*resources):
        return json.loads(run(kube + ["get", *resources, "-o", "json"]))

    def oid(obj):
        return obj["kind"], obj["metadata"].get("namespace"), obj["metadata"]["name"]

    def encoded(data):
        return json.dumps(data, sort_keys=True, separators=(",", ":")).encode()

    def docs(path):
        raw = path.read_bytes()
        assert raw.startswith(b"---\n") and raw.endswith(b"\n")
        return [(oid(yaml.safe_load(b"---\n" + part)), b"---\n" + part) for part in raw.split(b"---\n")[1:]]

    authored = {}
    for path in stage_paths:
        for key, document in docs(path):
            # Only stages authored within this fresh diagnostic run are eligible.
            authored.pop(key, None)
            authored[key] = document
    expected = {key: yaml.safe_load(document) for key, document in authored.items()}
    workloads = {key[2]: obj for key, obj in expected.items() if key[0] in {"Pod", "Deployment"}}
    assert set(workloads) == set(cast) | nonowners, sorted(workloads)

    def subset(expected, live):
        if type(expected) is dict:
            return isinstance(live, dict) and all(
                (key == "readOnly" and val is False and key not in live) or (key in live and subset(val, live[key]))
                for key, val in expected.items()
            )
        if type(expected) is list:
            return (
                isinstance(live, list)
                and len(expected) == len(live)
                and all(subset(a, b) for a, b in zip(expected, live))
            )
        return expected == live

    def actual_objects(*, current_scope=False, native_api=None):
        # The fixture administrator owns this one cluster. No returned payload is printed.
        workload_resources = "pods,deployments,replicasets,services,configmaps"
        namespace_resources = "secrets,persistentvolumeclaims,serviceaccounts,roles,rolebindings"
        cluster_resources = "nodes,persistentvolumes,namespaces,clusterroles,clusterrolebindings"
        if current_scope:
            def read_group(resources):
                if native_api is not None:
                    return _read_current_world_objects(native_api, resources)
                return _read_current_resource_list(kube, (resources,))["items"]

            groups = parallel_current_reads(
                workloads=lambda: read_group(workload_resources),
                namespace=lambda: read_group(namespace_resources),
                cluster=lambda: read_group(cluster_resources),
            ).values()
        else:
            snapshots = (read(f"{workload_resources},{namespace_resources}"), read(cluster_resources))
            groups = (snapshot["items"] for snapshot in snapshots)
        return {oid(item): item for group in groups for item in group}

    @lru_cache(maxsize=32)
    def image_chain(root_digest):
        command = node_exec + ["ctr", "-n", "k8s.io", "content", "get"]
        seen = set()
        current = root_digest
        for _ in range(5):
            assert re.fullmatch(r"sha256:[0-9a-f]{64}", current) and current not in seen
            data = _read_owned_content(command + [current])
            assert digest(data) == current
            seen.add(current)
            document = json.loads(data)
            if "config" in document:
                config = document["config"]["digest"]
                raw_config = _read_owned_content(command + [config])
                assert digest(raw_config) == config
                config_document = json.loads(raw_config)
                assert (config_document["os"], config_document["architecture"]) == ("linux", "amd64")
                return frozenset(seen | {config}), current, config
            descriptors = document["manifests"]
            if len(descriptors) != 1:
                descriptors = [
                    row
                    for row in descriptors
                    if row.get("platform", {}).get("os") == "linux"
                    and row.get("platform", {}).get("architecture") == "amd64"
                ]
            [descriptor] = descriptors
            platform = descriptor.get("platform")
            if platform:
                assert (platform["os"], platform["architecture"]) == ("linux", "amd64")
            current = descriptor["digest"]
        raise ValueError("Image platform manifest exceeds the permitted index depth")

    def installed_identity(items, *, require_published_signer=True):
        roster = {}
        for key, declared in expected.items():
            actual = items[key]
            assert not actual["metadata"].get("deletionTimestamp"), key
            wanted = {field: value for field, value in declared.items() if field not in ("metadata", "stringData")}
            if declared["kind"] == "Pod" and "serviceAccount" in wanted["spec"]:
                # Kubernetes normalizes the deprecated alias to the authoritative field.
                wanted = deepcopy(wanted)
                assert "serviceAccountName" in wanted["spec"]
                assert actual["spec"]["serviceAccount"] == actual["spec"]["serviceAccountName"]
                wanted["spec"].pop("serviceAccount")
            if declared["kind"] == "Secret":
                wanted["data"] = {
                    **wanted.get("data", {}),
                    **{n: base64.b64encode(v.encode()).decode() for n, v in declared.get("stringData", {}).items()},
                }
            if key == ("ConfigMap", "dev", "jwt-jwks"):
                # Account owns the sole runtime publication. Pin its genuine post-promotion contents.
                if require_published_signer:
                    assert json.loads(actual["data"]["jwks.json"])["keys"], "Account has not published a signer"
                wanted["data"] = actual["data"]
            assert subset(wanted, actual), f"Applied object differs from authored scope: {key}"
            roster[key] = (actual["metadata"]["uid"], digest(encoded(wanted)))
        active = {
            x["metadata"]["name"]: x
            for key, x in items.items()
            if key[:2] == ("Pod", "dev")
            and x["status"]["phase"] in ("Pending", "Running")
            and not x["metadata"].get("deletionTimestamp")
        }
        assert len(active) == len(workloads), sorted(active)
        for name, declared in workloads.items():
            selected = (
                [pod for pod in active.values() if pod["metadata"]["name"] == name]
                if declared["kind"] == "Pod"
                else [
                    pod
                    for pod in active.values()
                    if subset(declared["spec"]["selector"]["matchLabels"], pod["metadata"].get("labels", {}))
                ]
            )
            [pod] = selected
            parent = pod["metadata"].get("ownerReferences", [])
            if declared["kind"] == "Deployment":
                [reference] = parent
                assert reference["kind"] == "ReplicaSet" and reference["controller"]
                rs = items[("ReplicaSet", "dev", reference["name"])]
                assert rs["metadata"]["uid"] == reference["uid"]
                [deployment] = rs["metadata"]["ownerReferences"]
                assert deployment["controller"] and deployment["kind"] == "Deployment" and deployment["name"] == name
                assert deployment["uid"] == items[("Deployment", "dev", name)]["metadata"]["uid"]
                spec = declared["spec"]["template"]["spec"]
            else:
                assert not parent
                spec = deepcopy(declared["spec"])
                if "serviceAccountName" in spec:
                    spec.pop("serviceAccount", None)
            assert subset(spec, pod["spec"]), (
                f"Live Pod mount or environment differs from its authored template: {name}"
            )
            assert not any(
                pod["spec"].get(key)
                for key in ("initContainers", "ephemeralContainers", "hostPID", "hostIPC", "hostNetwork")
            )
            assert pod["spec"]["nodeName"] == node and pod["spec"]["automountServiceAccountToken"] is False
            [container] = pod["spec"]["containers"]
            [status] = pod["status"]["containerStatuses"]
            # Capture the present process. A later restart changes the retained
            # container ID and restart count and invalidates currentness under the hold.
            assert status["name"] == container["name"] and status["state"].get("running") is not None
            image = container["image"]
            assert re.fullmatch(r"[a-z0-9./:_-]+@sha256:[0-9a-f]{64}", image), name
            image_index = image.rsplit("@", 1)[1]
            image_id = status["imageID"].rsplit("@", 1)[-1].rsplit("//", 1)[-1]
            expected_chain, platform_manifest, platform_config = image_chain(image_index)
            if image_id not in expected_chain:
                _, observed_manifest, observed_config = image_chain(image_id)
                # The native CRI can select another OCI index around the same exact platform image.
                assert (observed_manifest, observed_config) == (platform_manifest, platform_config), name
            roster[("active", name)] = (
                pod["metadata"]["uid"],
                status["containerID"],
                status["imageID"],
                pod["status"]["podIP"],
                status["restartCount"],
            )
        return roster

    def mounted_file_digests(command, paths, *, current_scope=False):
        invoke = _read_owned_content if current_scope else run
        rows = invoke(command + ["sha256sum", *paths]).decode().splitlines()
        columns = (row.split("  ", 1) for row in rows)
        values = {path: fingerprint for fingerprint, path in columns}
        assert set(values) == set(paths) and len(rows) == len(paths)
        assert all(re.fullmatch(r"[0-9a-f]{64}", value) for value in values.values())
        return values

    def observe_materialized_inputs(items, lineage):
        def pod_for(workload):
            [pod] = [
                item
                for key, item in items.items()
                if key[:2] == ("Pod", "dev") and item["metadata"]["uid"] == lineage[("active", workload)][0]
            ]
            return pod

        materialized_workloads = ["account-service", "game-session-service", "account-jwt-materializer"]
        if include_actor_placement:
            materialized_workloads.append("entity-management-service")
        owner_pods = {name: pod_for(name) for name in materialized_workloads}
        reference_fields = {
            "secret": ("Secret", "secretName"),
            "configMap": ("ConfigMap", "name"),
            "persistentVolumeClaim": ("PersistentVolumeClaim", "claimName"),
        }
        pod_mounts = {}
        for workload, pod in owner_pods.items():
            [container] = pod["spec"]["containers"]
            volumes = {volume["name"]: volume for volume in pod["spec"]["volumes"]}
            mounts = container["volumeMounts"]
            assert {mount["name"] for mount in mounts} == set(volumes), f"Open mount roster: {workload}"
            for mount in mounts:
                source = volumes[mount["name"]]
                [kind] = set(source) - {"name"}
                if (workload, mount["name"], kind) in {
                    ("account-service", "account-api-token", "projected"),
                    ("game-session-service", "protected-pod-identity", "downwardAPI"),
                }:
                    # Retained in the exact authored Pod spec. The token is never read here.
                    continue
                if (workload, mount["name"], kind) == ("entity-management-service", "temporary", "emptyDir"):
                    if mount != {"name": "temporary", "mountPath": "/tmp"} or source[kind] != {
                        "medium": "Memory", "sizeLimit": "32Mi",
                    }:
                        raise ValueError("Entity temporary mount differs from its bounded runtime scratch")
                    continue
                if kind not in reference_fields:
                    raise ValueError(f"Unexpected installed mount source: {workload}/{mount['name']}/{kind}")
                resource_kind, field = reference_fields[kind]
                resource = (resource_kind, "dev", source[kind][field])
                assert resource in lineage, f"Mounted input is absent from the owner roster: {workload}/{mount['name']}"
                pod_mounts[workload, mount["mountPath"]] = resource

        def pod_command(workload):
            return kube + ["exec", owner_pods[workload]["metadata"]["name"], "--"]

        trust_key = pod_mounts["account-service", TRUST_ROOT]
        trust = items[trust_key]
        assert trust_key[0] == "ConfigMap" and trust["immutable"] is True and set(trust["data"]) == TRUST_KEYS
        trust_digests = {
            f"{TRUST_ROOT}/{key}": hashlib.sha256(value.encode()).hexdigest() for key, value in trust["data"].items()
        }
        assert mounted_file_digests(pod_command("account-service"), sorted(trust_digests)) == trust_digests

        def backing(workload, mount_path, claim_name):
            claim_key = pod_mounts[workload, mount_path]
            assert claim_key == ("PersistentVolumeClaim", "dev", claim_name)
            pins = world_socket["claims"][claim_name]
            claim = items[claim_key]
            volume = items["PersistentVolume", None, pins["volumeName"]]
            assert claim["metadata"]["uid"] == pins["claimUid"] and claim["spec"]["volumeName"] == pins["volumeName"]
            assert volume["metadata"]["uid"] == pins["pvUid"] and volume["spec"]["claimRef"]["uid"] == pins["claimUid"]
            node_path = pins["nodePath"]
            assert volume["spec"]["local"]["path"] == node_path
            stat = ["stat", "-c", "%d:%i:%u:%g:%a"]
            identity = run(node_exec + stat + [node_path])
            assert identity == run(pod_command(workload) + stat + [mount_path])
            return node_path, identity.decode().strip()

        source_mount = "/app/run-owned-authored-world-source"
        source_location, source_pin = backing("game-session-service", source_mount, "authored-world-source")
        source_file = source_mount + "/source-receipt.json"
        expected_source = hashlib.sha256((root / "authored-source-owner-receipt.json").read_bytes()).hexdigest()
        assert mounted_file_digests(pod_command("game-session-service"), [source_file])[source_file] == expected_source

        account_mount = "/var/run/secrets/firemud/jwt"
        materializer_mount = "/secret"
        signer_location, signer_pin = backing("account-service", account_mount, "pre-v1-jwt-secret")
        assert backing("account-jwt-materializer", materializer_mount, "pre-v1-jwt-secret") == (
            signer_location,
            signer_pin,
        )
        signer_file = account_mount + "/current.key"
        signer_digest = mounted_file_digests(pod_command("account-service"), [signer_file])[signer_file]
        materializer = pod_command("account-jwt-materializer")
        marker = run(materializer + ["cat", "/tmp/firemud-signer-promoted"]).decode()
        jwks = json.loads(items["ConfigMap", "dev", "jwt-jwks"]["data"]["jwks.json"])
        assert marker and sum(key["kid"] == marker for key in jwks["keys"]) == 1
        files = {
            f"{source_location}/source-receipt.json": expected_source,
            f"{signer_location}/current.key": signer_digest,
        }
        assert mounted_file_digests(node_exec, files) == files
        observed = {"sourceBacking": source_pin, "signerBacking": signer_pin, "signerKid": marker, "files": files}
        if include_actor_placement:
            account_source_key = pod_mounts["account-service", source_mount]
            assert account_source_key == ("ConfigMap", "dev", "account-authored-world-source")
            account_source = items[account_source_key]
            assert account_source["immutable"] is True and set(account_source["data"]) == {"source-receipt.json"}
            assert digest(account_source["data"]["source-receipt.json"].encode()) == "sha256:" + expected_source
            assert mounted_file_digests(pod_command("account-service"), [source_file])[source_file] == expected_source
            assignments = backing("game-session-service", ACTOR_OWNER_PATH, ACTOR_CAPABILITY_CLAIM)
            assert backing("entity-management-service", ACTOR_OWNER_PATH, ACTOR_CAPABILITY_CLAIM) == assignments
            writer = backing("entity-management-service", ENTITY_WRITER_PATH, ENTITY_WRITER_CLAIM)
            actor_claims = {ACTOR_CAPABILITY_CLAIM, ENTITY_WRITER_CLAIM}
            actor_mounts = {(workload, path, resource[2]) for (workload, path), resource in pod_mounts.items()
                            if resource[0] == "PersistentVolumeClaim" and resource[2] in actor_claims}
            assert actor_mounts == {
                ("game-session-service", ACTOR_OWNER_PATH, ACTOR_CAPABILITY_CLAIM),
                ("entity-management-service", ACTOR_OWNER_PATH, ACTOR_CAPABILITY_CLAIM),
                ("entity-management-service", ENTITY_WRITER_PATH, ENTITY_WRITER_CLAIM),
            }
            observed.update(actorAssignmentBacking=assignments, entityWriterBacking=writer)
        return observed

    def observe_application_endpoints(items, lineage):
        by_uid = {obj["metadata"]["uid"]: obj for key, obj in items.items() if key[:2] == ("Pod", "dev")}
        service_objects = {name: items[("Service", "dev", name)] for name in held_grpc_services}
        selected_pods = {name: by_uid[lineage[("active", name)][0]] for name in held_grpc_services}
        slices = _read_current_kube_json(kube, "--raw", "/apis/discovery.k8s.io/v1/namespaces/dev/endpointslices")
        return application_endpoint_witness(slices, service_objects, selected_pods, node, workloads=held_grpc_services)

    def catalog_backing(items, call=run):
        [pod] = [
            obj
            for key, obj in items.items()
            if key[:2] == ("Pod", "dev") and obj["metadata"]["uid"] in saved_lineages["game-session-service"]["pods"]
        ]
        [reference] = pod["metadata"]["ownerReferences"]
        pin = saved_lineages["game-session-service"]
        uid = pod["metadata"]["uid"]
        pod_ip, container_id = pin["pods"][uid]
        command = pin["readiness_command"]
        if not isinstance(command, list) or not command or not all(isinstance(arg, str) for arg in command):
            raise ValueError("Qualified Game Session readiness command is unavailable")
        writer = VerifiedGameSessionPod(
            "dev", pod["metadata"]["name"], uid, pod_ip, container_id, reference["name"], pin["replica_set_uid"],
            tuple(command),
        )
        pvc = items[("PersistentVolumeClaim", "dev", CATALOG_OUTPUT_CLAIM)]
        pv = items[("PersistentVolume", None, pvc["spec"]["volumeName"])]
        if (
            not writer.matches(pod)
            or pod["spec"]["nodeName"] != node
            or pod["metadata"].get("deletionTimestamp")
            or pvc["metadata"].get("deletionTimestamp")
            or pv["metadata"].get("deletionTimestamp")
            or pvc["status"]["phase"] != "Bound"
            or pv["status"]["phase"] != "Bound"
            or pv["spec"]["claimRef"]["uid"] != pvc["metadata"]["uid"]
            or catalog_mount["podUid"] != uid
            or catalog_mount["claimUid"] != pvc["metadata"]["uid"]
            or catalog_mount["volumeUid"] != pv["metadata"]["uid"]
        ):
            raise ValueError("Catalog writer or private mount receipt is no longer current")
        location = pv["spec"]["local"]["path"]
        if location != "/var/lib/firemud-fixture/dev/runtime-catalog-output":
            raise ValueError("Catalog publication must use the held native mount")
        directory = Publication.parse(
            call(node_exec + ["stat", "-c", METADATA_FORMAT, "--", location]).decode("ascii").strip()
        )
        if (
            directory.owner != os.getuid()
            or directory.mode != 0o700
            or not S_ISDIR(directory.kind)
            or catalog_mount["mode"] != "0700"
            or str(directory.device) != catalog_mount["device"]
            or str(directory.inode) != catalog_mount["inode"]
        ):
            raise ValueError("Catalog publication directory identity or ownership changed")
        return writer, location, directory.device, directory.inode

    def catalog(items, *, ready=None, retained_backing=None):
        backing = catalog_backing(items, _read_owned_content)
        if retained_backing is not None and backing != retained_backing:
            raise ValueError("Catalog writer or native backing changed after the publication wait")
        writer, location, device, _ = backing
        file = location + "/catalogs.json"

        def metadata():
            return Publication.parse(
                _read_owned_content(node_exec + ["stat", "-c", METADATA_FORMAT, "--", file]).decode("ascii").strip()
            )

        before = metadata()
        before.require_bound_file(writer_uid=os.getuid(), device=device)
        if before.links != 1 or (ready is not None and before != ready):
            raise ValueError("Catalog output is not the completed exact writer publication")
        raw = _read_owned_content(node_exec + ["cat", file])
        if len(raw) != before.size or before != metadata():
            raise ValueError("Catalog publication changed during authenticated readback")
        _validate(raw, request)
        return CatalogOutputReadback(request, writer, (before.device, before.inode), raw, digest(raw))

    def initial_catalog_readiness(items):
        retained_backing = catalog_backing(items)
        writer, location, device, _ = retained_backing
        pv_name = items[("PersistentVolumeClaim", "dev", CATALOG_OUTPUT_CLAIM)]["spec"]["volumeName"]

        def observe(deadline):
            def call(command):
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    raise TimeoutError("Timed out observing the bound Game Session catalog writer")
                return subprocess.check_output(command, timeout=min(15, remaining))

            # Query only the exact native writer and backing during the initial wait.
            pinned = {}
            for resource, name in (("pod", writer.name), ("pvc", CATALOG_OUTPUT_CLAIM), ("pv", pv_name)):
                obj = json.loads(call(kube + ["get", resource, name, "-o", "json"]))
                pinned[oid(obj)] = obj
            if catalog_backing(pinned, call) != retained_backing:
                raise ValueError("Catalog writer or native backing changed during initial publication")
            sample = call(
                node_exec + ["sh", "-c", PROBE, "catalog-publication", location + "/catalogs.json", METADATA_FORMAT]
            )
            return parse_probe(sample, writer_uid=os.getuid(), device=device)

        return wait_for_publication(observe, seconds=100), retained_backing

    def observe_world_socket(node_uid, node_path, socket, *, current_scope=False):
        invoke = _read_owned_content if current_scope else run
        assert (node_uid, node_path, socket) == (world_socket["nodeUid"], NODE_SOCKET_DIR, SOCKET_NAME)
        native = home / SOCKET_NAME
        local = (home.stat(), native.lstat())
        assert local[0].st_uid == local[1].st_uid == os.getuid()
        args = ["stat", "-c", "%d:%i:%u:%a", "--"]
        world_exec = kube + ["exec", "world-management-service", "--"]
        observed = parallel_current_reads(
            node=lambda: invoke(node_exec + args + [node_path, f"{node_path}/{socket}"]).splitlines(),
            pod=lambda: invoke(world_exec + args + [WORLD_SOCKET_DIR, f"{WORLD_SOCKET_DIR}/{socket}"]).splitlines(),
            uid=lambda: int(invoke(world_exec + ["id", "-u"]).strip()),
        )
        node_rows, pod_rows = observed["node"], observed["pod"]
        assert node_rows == pod_rows
        quantities = []
        for row, original in zip(node_rows, local, strict=True):
            dev, ino, uid, mode = row.decode().split(":")
            assert (int(ino), int(uid)) == (original.st_ino, os.getuid())
            quantities.append(((int(dev), int(ino)), int(mode, 8)))
        [(directory, directory_mode), (socket_identity, socket_mode)] = quantities
        return OwnerSocketWitness(
            node_uid, directory, socket_identity, os.getuid(), directory_mode, socket_mode, observed["uid"],
        )

    def pg(owner, statement, fields, *, restricted=False, read_only=True, deadline=None):
        if deadline is not None:
            if not read_only:
                raise ValueError("terminal deadline applies only to native read-only SQL")
            terminal_read_seconds(deadline, 15)
        schema = owner.replace("-", "_")
        if restricted:
            if schema != "game_session_service" or not read_only:
                raise ValueError("The restricted Game Session runtime connection is read-only")
            role = FIRST_OPEN_DATABASE_ROLE
            password = (root / "game-session/first-open-runtime.password").read_text().strip()
        elif schema == "game_session_service":
            role = FIRST_OPEN_LIFECYCLE_ROLE
            password = (root / FIRST_OPEN_LIFECYCLE_PASSWORD).read_text().strip()
        else:
            role = schema
            password = json.loads((root / "database-credentials.json").read_bytes())["owners"][schema]
        args = kube + [
            "exec",
            "-i",
            "postgres",
            "--",
            "sh",
            "-ceu",
            'IFS= read -r PGPASSWORD; export PGPASSWORD; exec psql "$@"',
            "psql",
            "-XqAt",
            "-v",
            "ON_ERROR_STOP=1",
            "-h",
            "127.0.0.1",
            "-U",
            role,
            "-d",
            schema,
        ]
        bindings = [f"--set={key}={value}" for key, value in fields.items()]
        bindings.append(f"--set=fixture_owner_schema={schema}")
        opening = "BEGIN READ ONLY;" if read_only else "BEGIN;"
        # Deferred owner triggers execute at COMMIT, outside the called routine's search_path.
        opening += '\nSET LOCAL search_path TO pg_catalog, :"fixture_owner_schema", pg_temp;'
        if deadline is None:
            payload = f"{password}\n{opening}\n{statement}\nCOMMIT;\n".encode()
            return run(args + bindings, payload).decode().strip()
        timeout = terminal_read_seconds(deadline, 15)
        # Bound the read on the PostgreSQL side as well as reaping local kubectl.
        statement_ms = int(timeout * 1_000)
        if statement_ms <= 0:
            raise TimeoutError("native terminal SQL budget exhausted")
        payload = (f"{password}\n{opening}\nSET LOCAL statement_timeout = {statement_ms};\n"
                   f"{statement}\nCOMMIT;\n").encode()
        return subprocess.check_output(args + bindings, input=payload, timeout=timeout).decode().strip()

    def fence_probe(policy, *, current_scope=False):
        args = root, encoded(denial_probe(policy))
        if current_scope:
            return read_fence_status(*args, remaining=current_read_seconds)
        return read_fence_status(*args)

    request = UUID((root / "catalog-request").read_text().strip())
    operation = UUID(json.loads((root / "capability.json").read_bytes())["operationId"])
    live = actual_objects()
    lineage = installed_identity(live)
    if include_game_logic:
        game_logic_stage = json.loads((root / GAME_LOGIC_STAGE_RECEIPT).read_bytes())
        migration = live[("ConfigMap", "dev", GAME_LOGIC + "-migration")]
        assert (
            lineage["active", GAME_LOGIC][:2] == (game_logic_stage["podUid"], game_logic_stage["containerId"])
            and live["Pod", "dev", "postgres"]["metadata"]["uid"] == game_logic_stage["postgresPodUid"]
            and migration["metadata"]["uid"] == game_logic_stage["migrationConfigMapUid"]
            and migration["immutable"] is True
            and migration["data"] == {
                GAME_LOGIC_MIGRATION_RECEIPT: (root / GAME_LOGIC_MIGRATION_RECEIPT).read_text(),
            }
        ), "Game Logic startup evidence differs from the held roster"
    mounted_inputs = observe_materialized_inputs(live, lineage)
    ready_catalog, retained_catalog_backing = initial_catalog_readiness(live)
    live = actual_objects()
    if installed_identity(live) != lineage:
        raise ValueError("Installed owner identity changed during initial catalog publication")
    captured = catalog(live, ready=ready_catalog, retained_backing=retained_catalog_backing)
    sources = json.loads(captured.exact_bytes)["sources"]
    for attempt in range(20):
        try:
            application_routes = observe_application_endpoints(live, lineage)
        except ValueError:
            if attempt == 19:
                raise
            time.sleep(0.5)
        else:
            break
    pv_names = sorted(
        obj["spec"]["volumeName"] for key, obj in live.items() if key[:2] == ("PersistentVolumeClaim", "dev")
    )
    fence = render_fence(scope["cluster"] + "-world-hold", node, pv_names)
    fence_identities = []
    try:
        for definition in fence:
            resource = json.loads(run(kube + ["create", "-f", "-", "-o", "json"], encoded(definition)))
            meta = resource["metadata"]
            fence_identities.append(FenceIdentity(meta["uid"], meta.get("generation")))
        for _ in range(30):
            if fence_probe(fence[0]).get("code") == 403:
                break
            time.sleep(0.25)

        def check_fence(*, current_scope=False):
            policy, binding = fence

            def read_fence_objects():
                if current_scope:
                    api = "/apis/admissionregistration.k8s.io/v1"
                    return read_current_kind_lists(current_api, (
                        f"{api}/validatingadmissionpolicies/{policy['metadata']['name']}",
                        f"{api}/validatingadmissionpolicybindings/{binding['metadata']['name']}",
                    ))
                observed = parallel_current_reads(
                    policy=lambda: read("validatingadmissionpolicy", policy["metadata"]["name"]),
                    binding=lambda: read("validatingadmissionpolicybinding", binding["metadata"]["name"]),
                )
                return observed["policy"], observed["binding"]

            observed = parallel_current_reads(
                objects=read_fence_objects,
                denied=lambda: fence_probe(policy, current_scope=current_scope),
            )
            verify_fence(
                fence, observed["objects"], *fence_identities, observed["denied"],
            )

        check_fence()
        observed = actual_objects()
        assert installed_identity(observed) == lineage
        assert observe_application_endpoints(observed, lineage) == application_routes
        assert observe_materialized_inputs(observed, lineage) == mounted_inputs, (
            "Materialized owner inputs changed at seal"
        )
        members = []
        for service, declared in sorted(workloads.items()):
            spec = declared["spec"] if declared["kind"] == "Pod" else declared["spec"]["template"]["spec"]
            [container] = spec["containers"]
            payload = {
                "workloadApiVersion": declared["apiVersion"],
                "workloadKind": declared["kind"],
                "workloadNamespace": "dev",
                "workloadName": service,
                "containerKind": "APPLICATION",
                "containerName": container["name"],
            }
            if service in cast:
                identifier = service + "-postgresql"
                source = sources[service]
                payload.update(
                    ownership="RUNTIME_OWNER",
                    ownerId=service,
                    catalogSources=[
                        {
                            "sourceId": identifier,
                            "contract": cast[service],
                            "epoch": str(source["catalogEpoch"]),
                            "digest": source["catalogDigest"],
                        }
                    ],
                    families=first_open_owner_families(
                        service, identifier, include_actor_placement=include_actor_placement,
                    ),
                )
            else:
                payload.update(ownership="NO_INSTANCE_STATE", ownerId="", catalogSources=[], families=[])
            members.append(payload)
        configurations = [
            {"name": "run-owned-runtime-family-catalog-capture", "version": str(request), "digest": captured.digest}
        ]
        configurations.extend(
            {"name": key[2], "version": value[0], "digest": value[1]}
            for key, value in sorted(lineage.items())
            if key[0] == "ConfigMap"
        )
        owner_migrations = first_open_migration_bindings(
            (root / "fresh-owner-migration-receipt.json").read_bytes(),
            json.loads((root / "postgres-installation-receipt.json").read_bytes())["podUid"],
        )
        bindings = {
            "configurations": configurations,
            "secretContracts": [
                {"name": k[2], "version": v[0], "digest": v[1]} for k, v in sorted(lineage.items()) if k[0] == "Secret"
            ],
            "mountedResources": [
                {"name": k[2], "version": v[0], "digest": v[1]}
                for k, v in sorted(lineage.items())
                if k[0] == "PersistentVolumeClaim"
            ],
            "externalBindings": [
                {
                    "name": "redis-coordination",
                    "version": scope["cluster"],
                    "digest": digest((root / "coordination/same-run-coordination-receipt.json").read_bytes()),
                }
            ],
            "migrations": owner_migrations,
        }
        classifications = sorted(
            {(obj["apiVersion"], obj["kind"]) for key, obj in expected.items() if key[0] not in ("Pod", "Deployment")}
        )
        declarations = {
            "schema": "firemud-runtime-installation-declarations/v1",
            "artifactId": str(uuid4()),
            "installationId": str(uuid4()),
            "environment": "local-dev",
            "generation": scope["cluster"],
            "clusterUid": read("namespace", "kube-system")["metadata"]["uid"],
            "namespaceUid": owner_input["namespaceUid"],
            "namespace": "dev",
            "sourceCommit": head,
            "executor": {
                "identity": "local-kind-fixture-owner/v1",
                "versionDigest": digest(Path(__file__).read_bytes()),
            },
            "inputBindings": bindings,
            "members": members,
            "nonWorkloadKinds": [{"apiVersion": api, "kind": kind} for api, kind in classifications],
        }
        declared_bytes = encoded(declarations)
        (root / "qualified-first-open-declarations.json").write_bytes(declared_bytes)
        stages = tuple(authored.values())
        manifest = InstalledPlayManifest(
            stages[:-1], stages[-1], {}, request, first_open_only=True,
            include_actor_placement=include_actor_placement,
        )
        pins = {k: world_socket[k] for k in ("nodeUid", "pvUid", "claimUid")}
        pins.update(
            namespaceUid=owner_input["namespaceUid"], worldUid=lineage[("active", "world-management-service")][0]
        )
        retained = {}

        def verify_installation(artifact, path):
            assert path == home / SOCKET_NAME
            check_fence(current_scope=True)
            observed = actual_objects(current_scope=True, native_api=current_api)
            assert installed_identity(observed) == lineage, "Installed owner changed under the hold"

            def read_current_socket(node_uid, node_path, socket):
                return observe_world_socket(node_uid, node_path, socket, current_scope=True)

            if "witness" not in retained:
                retained["witness"] = read_current_socket(pins["nodeUid"], NODE_SOCKET_DIR, SOCKET_NAME)

            def verify_current_socket():
                verify_world_socket_backing(
                    namespace="dev",
                    node=node,
                    pins=pins,
                    namespace_read=observed[("Namespace", None, "dev")],
                    node_read=observed[("Node", None, node)],
                    pv_read=observed[("PersistentVolume", None, "dev-world-installation-hold")],
                    claim_read=observed[("PersistentVolumeClaim", "dev", "world-installation-hold")],
                    world_pod=observed[("Pod", "dev", "world-management-service")],
                    retained_witness=retained["witness"],
                    read_held_socket=read_current_socket,
                )

            files = mounted_inputs["files"]
            current = parallel_current_reads(
                endpoints=lambda: observe_application_endpoints(observed, lineage),
                mounted_digests=lambda: mounted_file_digests(node_exec, files, current_scope=True),
                socket=verify_current_socket,
            )
            assert current["endpoints"] == application_routes, (
                "Installed application endpoints changed under the hold"
            )
            assert current["mounted_digests"] == files, "Installed materialized inputs changed under the hold"
            if not (root / "consumed-installation.json").exists():
                (root / "consumed-installation.json").write_bytes(artifact)

        custody = FixtureInstallationCustody(scope["cluster"])
        native_coordination = None

        def read_coordination_owner():
            nonlocal native_coordination
            owner = native_coordination
            if owner is None:
                owner = coordinate(
                    custody,
                    digest((root / "consumed-installation.json").read_bytes()),
                    fence,
                    fence_identities,
                    pv_names,
                )
            started = time.monotonic()
            try:
                current = owner()
                native_coordination = owner
                return current
            except (OSError, RuntimeError, ValueError) as failure:
                print(
                    f"Installed Coordination currentness refused: {type(failure).__name__}", file=sys.stderr, flush=True
                )
                raise
            finally:
                print(
                    f"Installed Coordination readback took {time.monotonic() - started:.3f}s",
                    file=sys.stderr,
                    flush=True,
                )

        def record_first_open(terminal):
            first_open = {
                "operation": terminal[0],
                "artifactDigest": terminal[1],
                "outcome": terminal[2],
                "fixture": scope["cluster"],
            }
            (root / "first-open-terminal-receipt.json").write_bytes(encoded(first_open))
            if terminal[2] == "committed":
                try:
                    write_catalog_provenance(
                        root, os.environ, head, operation, first_open, catalog_mount,
                        ready_catalog, captured,
                    )
                except (OSError, ValueError, TypeError, KeyError):
                    # Evidence retention must not change the already witnessed owner outcome.
                    print("Installed catalog provenance receipt unavailable.", file=sys.stderr)
            print(f"Installed World first OPEN {terminal[2]}: {terminal[0]} ({terminal[1]})", file=sys.stderr)

        placement_cleanup_results = []
        termination_request_id = uuid4()

        def serve(check_clients):
            return serve_installed_play_fixture(
                custody,
                manifest,
                (manifest.input_stage,),
                declared_bytes,
                socket_path=home / SOCKET_NAME,
                before_publication=before_publication,
                operation_id=operation,
                verify_installation=verify_installation,
                read_first_open_sql=pg,
                read_first_open_sql_until=lambda deadline, *args: pg(*args, deadline=deadline),
                held_login_storage=held_login_storage,
                positive_join_storage=include_actor_placement,
                read_game_session_runtime_sql=lambda *args: pg(
                    *args, restricted=True, deadline=current_read_deadline(),
                ),
                read_catalog_capture=lambda: catalog(
                    actual_objects(current_scope=True), retained_backing=retained_catalog_backing,
                ),
                after_terminal=check_clients,
                coordination_endpoint=coordination_endpoint,
                read_coordination_owner=read_coordination_owner if coordinate is not None else None,
                coordination_exchange_seconds=90,
                post_open_seconds=480 if os.environ.get("FIREMUD_SMOKE_INSTALLED_ISSUER_BOOTSTRAP") == "true" else None,
                termination_request_id=termination_request_id,
                execute_owner_sql=retained_termination_sql(root, {
                    "operation": str(termination_request_id), "firstOpen": str(operation),
                    "fixture": scope["cluster"],
                }, lambda *args: pg(*args, read_only=False)),
                placement_cleanup_result=placement_cleanup_results.append if include_actor_placement else None,
            )

        def check_installed_clients(terminal):
            if os.environ.get("FIREMUD_SMOKE_INSTALLED_ISSUER_BOOTSTRAP") != "true":
                return after_terminal(terminal) if after_terminal is not None else None

            from kind_installed_issuer_hold import serve_installed_issuer_hold
            from kind_play_check_window import PlayCheckWindow

            final_admission = os.environ.get("FIREMUD_SMOKE_INSTALLED_ORIGINAL_NEW_FINAL") == "true"
            window = PlayCheckWindow(root) if final_admission else None

            # The ordinary Coordination owner was independently sealed before this callback.
            if native_coordination is None or issuer_backing is None:
                raise RuntimeError("The issuer requires the held Coordination owner")

            def serve_initial_account(scope, actor_grant):
                from kind_initial_account_barrier_attestor import serve_installed_initial_account_observations

                return serve_installed_initial_account_observations(
                    scope, actor_grant, issuer_backing, native_coordination, repo, custody.require_current,
                    window=window,
                )

            def serve_final_region(scope, actor_grant):
                from kind_installed_region_hold import serve_installed_region_hold

                return serve_installed_region_hold(
                    scope, actor_grant, issuer_backing, native_coordination, repo, custody.require_current,
                    window=window,
                )

            with serve_installed_issuer_hold(
                issuer_backing, native_coordination, repo, root, custody.require_current, window=window,
            ):
                if after_terminal is not None:
                    if os.environ.get("FIREMUD_SMOKE_INSTALLED_INITIAL_ACCOUNT_BARRIER") == "true":
                        if final_admission:
                            return after_terminal(terminal, serve_initial_account, serve_final_region)
                        return after_terminal(terminal, serve_initial_account)
                    return after_terminal(terminal)
                return None

        def record_termination(result):
            termination = {
                "operation": result[0],
                "artifactDigest": result[1],
                "outcome": result[2],
                "fixture": scope["cluster"],
                "placementCleanupRequired": include_actor_placement,
            }
            # Logical termination remains independently retained. A placement proof failure must
            # not authorize disposal of the only backing that can prove/recover the receipt.
            from run_installed_smoke import publish_cleanup_record
            publish_cleanup_record(root / "first-open-termination-receipt.json", termination)
            if include_actor_placement:
                if placement_cleanup_results != [None]:
                    failure = placement_cleanup_results[0] if placement_cleanup_results else None
                    raise RuntimeError("Installed World placement cleanup evidence did not verify") from failure
                publish_cleanup_record(root / "first-open-placement-cleanup-receipt.json", {
                    "operation": termination["operation"], "artifactDigest": termination["artifactDigest"],
                    "fixture": termination["fixture"], "outcome": "verified",
                })
            return termination

        return _complete_with_held_client_check(
            serve, record_first_open, check_installed_clients, record_termination
        )
    finally:
        if not (home / "expected-digest").exists():
            _delete_uncommitted_fence(run, kube, fence, fence_identities, encoded)
