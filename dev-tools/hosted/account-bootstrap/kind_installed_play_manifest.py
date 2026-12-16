"""Assemble the application stage for the retained, single-node Kind PLAY run."""

import json
from base64 import b64decode
from collections.abc import Mapping
from dataclasses import dataclass

import yaml
from kind_account_api_projection import (
    TOKEN_STAGE_ROOT,
    TRUST_ROOT,
    AccountApiProjectionStage,
    account_owned_stage_command,
    verify_account_api_projection_stage,
)
from kind_application_manifest import ANNOTATION_PREFIX, RECEIVER_MARKER, build_kind_manifest
from kind_receiver_deployments import ReceiverDeploymentInput, build_receiver_deployments
from kind_world_socket_backing import (
    CLAIM_NAME,
    WORLD_NAME,
    WORLD_SOCKET_PATH,
    with_world_socket_backing,
    world_socket_backing,
)

_DATA = {"postgres", "redis-coord", "redis-cache", "minio", "minio-setup"}
_RECEIVERS = {"account-service", "game-session-service"}
_COMPOSE_ACCOUNT_MOUNTS = {TRUST_ROOT, "/pre-v1-fixtures/api-token", "/pre-v1/pre-v1-account-entrypoint.sh"}
_RETAINED_KINDS = {
    "Pod",
    "Service",
    "PersistentVolume",
    "PersistentVolumeClaim",
    "ConfigMap",
    "Secret",
    "ServiceAccount",
}


@dataclass(frozen=True)
class PreboundClaim:
    """Exact identities attested by the owner from fresh Bound PV/PVC readback."""

    volume_name: str
    volume_uid: str
    claim_uid: str
    node_uid: str


@dataclass(frozen=True)
class InstalledPlayManifest:
    retained_stages: tuple[bytes, ...]
    input_stage: bytes
    workload_stages: dict[str, bytes]

    def rendered_bytes(self, applied_stages: tuple[bytes, ...]) -> bytes:
        """Retain exact stage bytes in actual apply order, including late owner inputs."""
        required = (self.input_stage, *self.workload_stages.values())
        if any(applied_stages.count(stage) != 1 for stage in required) or any(
            type(stage) is not bytes or not stage.startswith(b"---\n") or not stage.endswith(b"\n")
            for stage in applied_stages
        ):
            raise ValueError("Applied stream must contain each assembled input and workload stage exactly once")
        return b"".join((*self.retained_stages, *applied_stages))


def build_installed_play_manifest(
    *,
    namespace: str,
    node: str,
    node_uid: str,
    rendered: dict,
    mapping: dict,
    inputs: dict,
    retained_stages: tuple[bytes, ...],
    prebound_claims: Mapping[str, PreboundClaim],
    receiver_inputs: dict[str, ReceiverDeploymentInput],
    account_stage: AccountApiProjectionStage,
) -> InstalledPlayManifest:
    """Render only the uninstalled objects while retaining the full installed workload roster.

    Retained stages are the original applied documents for node-local backing and
    the five data workloads. Claim witnesses come from the run owner after
    verifying live binding and directory custody. Later trust and receiver
    markers are separately applied by the owner after pinned Pod observation.
    """
    if (
        namespace != "dev"
        or type(account_stage) is not AccountApiProjectionStage
        or (account_stage.namespace, account_stage.pod_name) != (namespace, "account-service")
    ):
        raise ValueError("Installed PLAY requires the exact isolated dev Account stage")
    retained = _index_retained(namespace, retained_stages)
    _verify_claim_witnesses(retained, node, node_uid, prebound_claims)
    for expected in world_socket_backing(namespace, node, enabled=True):
        if retained.get((expected["kind"], expected["metadata"]["name"])) != expected:
            raise ValueError("World requires its exact retained socket backing declaration")
    baseline = build_kind_manifest(namespace, rendered, mapping, inputs)
    pods = {item["metadata"]["name"]: item for item in baseline if item["kind"] == "Pod"}
    for name in sorted(_DATA):
        old = retained["Pod", name]["spec"]
        expected = pods.pop(name)["spec"]["containers"][0]
        if (
            old["restartPolicy"] != "Never"
            or old["automountServiceAccountToken"] is not False
            or old.get("initContainers")
            or old.get("ephemeralContainers")
            or any("hostPath" in volume for volume in old.get("volumes", []))
            or [(c["name"], c["image"]) for c in old["containers"]] != [(name, expected["image"])]
        ):
            raise ValueError(f"{name} backing differs from the exact pinned workload image or shape")
    receiver_pods = {name: pods.pop(name) for name in sorted(_RECEIVERS)}
    marker = receiver_pods["game-session-service"]["metadata"]["annotations"].get(
        ANNOTATION_PREFIX + "receiver-address-marker"
    )
    if marker != RECEIVER_MARKER or ("ConfigMap", marker) in retained:
        raise ValueError("Game Session requires its authored, still-unpublished startup marker")
    deployments = build_receiver_deployments(namespace, receiver_pods, receiver_inputs)
    _stage_account(deployments["account-service"], account_stage)
    verify_account_api_projection_stage(
        [
            *pods.values(),
            *[
                {"metadata": {"name": name, "namespace": namespace}, "spec": obj["spec"]["template"]["spec"]}
                for name, obj in deployments.items()
            ],
        ],
        stage=account_stage,
    )
    if ("ConfigMap", account_stage.trust_config_map) in retained:
        raise ValueError("Account trust must be issued after observing the receiver Pods")

    world = with_world_socket_backing(pods[WORLD_NAME], namespace, enabled=True)
    container = world["spec"]["containers"][0]
    if "command" in container or "args" in container:
        raise ValueError("World late registration requires the source-built entrypoint")
    world_input = next(
        (
            obj for obj in baseline
            if obj["kind"] == "Secret" and obj["metadata"]["name"] == inputs["environment"][WORLD_NAME]
        ),
        {},
    )
    _configure_world_late_pin(container, world_input)
    pods[WORLD_NAME] = world

    workloads = [*pods.values(), *deployments.values()]
    used = set()
    for workload in workloads:
        spec = workload["spec"]
        if workload["kind"] == "Deployment":
            spec = spec["template"]["spec"]
        used.update(_inputs_for(spec))
    if ("PersistentVolumeClaim", CLAIM_NAME) not in used or any(
        kind == "PersistentVolumeClaim" and name not in prebound_claims for kind, name in used
    ):
        raise ValueError("Application storage requires an exact prebound claim witness")

    inputs_to_apply = []
    for obj in baseline:
        kind, name = obj["kind"], obj["metadata"]["name"]
        identity = kind, name
        if kind == "Pod" or (kind == "Service" and name in _DATA):
            continue
        if kind != "Service" and identity not in used:
            continue
        if identity in retained:
            if kind != "PersistentVolumeClaim" or retained[identity]["spec"] != obj["spec"]:
                raise ValueError(f"Application input collides with retained {kind}/{name}")
            continue
        if identity in {("ConfigMap", marker), ("ConfigMap", account_stage.trust_config_map)}:
            raise ValueError(f"{name} must be issued by the owner after Pod observation")
        inputs_to_apply.append(obj)

    supplied = {*((obj["kind"], obj["metadata"]["name"]) for obj in inputs_to_apply), *retained}
    if used - supplied != {("ConfigMap", marker), ("ConfigMap", account_stage.trust_config_map)}:
        raise ValueError("Application references missing or unbound input objects")
    return InstalledPlayManifest(
        retained_stages,
        b"".join(_document(obj) for obj in inputs_to_apply),
        {obj["metadata"]["name"]: _document(obj) for obj in workloads},
    )


def _configure_world_late_pin(container, environment):
    text = environment.get("stringData", {})
    encoded = environment.get("data", {})
    flag = "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED"
    environment_keys = text.keys() | encoded.keys()
    if (
        flag in text and flag in encoded
        or (text.get(flag) != "true" and (flag not in encoded or b64decode(encoded[flag], validate=True) != b"true"))
    ):
        raise ValueError("World late registration requires the explicitly enabled protected fixture")
    if any(
        key in {"SPRING_APPLICATION_JSON", "SPRING_PROFILES_INCLUDE"}
        or key.replace("_", "").startswith("FIREMUDWORLDKINDINSTALLATION")
        for key in environment_keys
    ):
        raise ValueError("World late registration settings collide with an installation input")
    configuration = {
        "spring": {"profiles": {"include": "run-owned-kind-world-installation"}},
        "firemud": {"world": {"kind-installation": {"socket": WORLD_SOCKET_PATH, "late-pin": True}}},
    }
    container["env"] = [{"name": "SPRING_APPLICATION_JSON", "value": json.dumps(configuration, sort_keys=True)}]


def _document(obj):
    return b"---\n" + json.dumps(obj, sort_keys=True).encode() + b"\n"


def _index_retained(namespace, stages):
    if (
        type(stages) is not tuple
        or not stages
        or any(
            type(stage) is not bytes or not stage.startswith(b"---\n") or not stage.endswith(b"\n") for stage in stages
        )
    ):
        raise ValueError("Original explicit retained-stage bytes are required")
    objects = {}
    for stage in stages:
        for obj in yaml.safe_load_all(stage):
            kind, metadata = obj["kind"], obj["metadata"]
            identity = kind, metadata["name"]
            expected_namespace = None if kind == "PersistentVolume" else namespace
            if (
                obj["apiVersion"] != "v1"
                or kind not in _RETAINED_KINDS
                or metadata.get("namespace") != expected_namespace
                or identity in objects
            ):
                raise ValueError("Unexpected or duplicate retained-stage object")
            objects[identity] = obj
    if {name for kind, name in objects if kind == "Pod"} != _DATA or {
        name for kind, name in objects if kind == "Service"
    } != _DATA - {"minio-setup"}:
        raise ValueError("Retained data stage requires the exact five backing workloads")
    return objects


def _verify_claim_witnesses(objects, node, node_uid, witnesses):
    claims = {name for kind, name in objects if kind == "PersistentVolumeClaim"}
    pvs = {name for kind, name in objects if kind == "PersistentVolume"}
    if (
        not node
        or not node_uid
        or claims != witnesses.keys()
        or pvs != {pin.volume_name for pin in witnesses.values()}
        or len(claims) != len(pvs)
    ):
        raise ValueError("Retained storage requires a complete, non-aliased prebound witness roster")
    identities = {node_uid}
    for name, pin in witnesses.items():
        if (
            type(pin) is not PreboundClaim
            or pin.node_uid != node_uid
            or not pin.volume_uid
            or not pin.claim_uid
            or pin.volume_uid == pin.claim_uid
            or pin.volume_uid in identities
            or pin.claim_uid in identities
        ):
            raise ValueError(f"{name} requires independent claim and volume identities for the held node")
        identities.update((pin.volume_uid, pin.claim_uid))
        claim = objects["PersistentVolumeClaim", name]
        pv = objects["PersistentVolume", pin.volume_name]
        expected_affinity = {
            "required": {
                "nodeSelectorTerms": [
                    {"matchExpressions": [{"key": "kubernetes.io/hostname", "operator": "In", "values": [node]}]}
                ]
            }
        }
        if (
            claim["spec"].get("volumeName") != pin.volume_name
            or pv["spec"].get("claimRef") != {"namespace": claim["metadata"]["namespace"], "name": name}
            or pv["spec"].get("nodeAffinity") != expected_affinity
            or not pv["spec"].get("local", {}).get("path")
        ):
            raise ValueError(f"{name} does not match the retained static-volume declaration")


def _stage_account(deployment, stage):
    spec = deployment["spec"]["template"]["spec"]
    container = spec["containers"][0]
    mounts = container["volumeMounts"]
    obsolete = {mount["name"] for mount in mounts if mount["mountPath"] in _COMPOSE_ACCOUNT_MOUNTS}
    if (
        {mount["mountPath"] for mount in mounts if mount["name"] in obsolete} != _COMPOSE_ACCOUNT_MOUNTS
        or len(obsolete) != len(_COMPOSE_ACCOUNT_MOUNTS)
        or container.get("command") != ["/bin/bash", "/pre-v1/pre-v1-account-entrypoint.sh"]
        or container.get("args")
        or spec.get("serviceAccountName")
        or container.get("securityContext", {}).get("runAsUser") != 0
    ):
        raise ValueError("Account staging requires the exact authored launcher and fixture mount layout")
    spec["serviceAccountName"] = stage.service_account
    container["command"] = account_owned_stage_command()
    container["volumeMounts"] = [
        *[mount for mount in mounts if mount["name"] not in obsolete],
        {"name": stage.token_volume, "mountPath": TOKEN_STAGE_ROOT, "readOnly": True},
        {"name": stage.trust_volume, "mountPath": TRUST_ROOT, "readOnly": True},
    ]
    spec["volumes"] = [
        *[volume for volume in spec["volumes"] if volume["name"] not in obsolete],
        {
            "name": stage.token_volume,
            "projected": {
                "defaultMode": 0o440,
                "sources": [
                    {
                        "serviceAccountToken": {
                            "audience": stage.audience,
                            "expirationSeconds": stage.expiration_seconds,
                            "path": "token",
                        }
                    },
                ],
            },
        },
        {
            "name": stage.trust_volume,
            "configMap": {
                "name": stage.trust_config_map,
                "defaultMode": 0o440,
                "optional": True,
            },
        },
    ]


def _inputs_for(spec):
    for env in spec["containers"][0].get("envFrom", []):
        yield "Secret", env["secretRef"]["name"]
    for volume in spec.get("volumes", []):
        for source in volume.get("projected", {}).get("sources", [volume]):
            for key, kind, field in (
                ("secret", "Secret", "name" if "projected" in volume else "secretName"),
                ("configMap", "ConfigMap", "name"),
                ("persistentVolumeClaim", "PersistentVolumeClaim", "claimName"),
            ):
                if key in source:
                    yield kind, source[key][field]
