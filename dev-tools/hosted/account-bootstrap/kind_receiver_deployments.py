"""Render receiver Deployment templates for an owner-controlled Kind installation."""

import json
import re
from copy import deepcopy
from dataclasses import dataclass
from hashlib import sha256
from uuid import UUID

from kind_application_inputs import valid_kind_namespace
from kind_application_manifest import (
    ANNOTATION_PREFIX,
    RECEIVER_COMMAND,
    RECEIVER_IDENTITY_ENV,
    RECEIVER_IP_MATCH,
    RECEIVER_MARKER,
    RECEIVER_MARKER_PRESENT,
    RECEIVER_MOUNT,
    RECEIVER_UID_MATCH,
    RUNTIME_CATALOG_JVM_OPTIONS,
    RUNTIME_CATALOG_PROFILE,
    incompatible_fixture_spring_profile,
    preserve_local_fixture_default,
)
from kind_application_prototype import valid_image_reference
from kind_shared_backing import CATALOG_OUTPUT_CLAIM
from kind_world_socket_backing import is_canonical_mount_path, runtime_mount_paths_overlap

_RECEIVERS = {"account-service", "game-session-service"}
_ENV_NAME = re.compile(r"[A-Za-z_][A-Za-z0-9_]*")
_ENV_DIGEST = re.compile(r"[0-9a-f]{64}")
CATALOG_OUTPUT_PATH = "/run/firemud-kind-runtime-catalog"
_CAPTURE_PROFILE = "SPRING_PROFILES_INCLUDE"
_CAPTURE_ENABLED = "FIREMUD_SMOKE_KINDRUNTIMECATALOG_CAPTUREENABLED"
_CAPTURE_REQUEST = "FIREMUD_SMOKE_KINDRUNTIMECATALOG_CAPTUREREQUESTID"
_CAPTURE_CONTROLS = {_CAPTURE_PROFILE, _CAPTURE_ENABLED, _CAPTURE_REQUEST}
FIRST_OPEN_PROFILE = "installed-play-first-open-only"
FIRST_OPEN_CAPTURE_SELECTOR = f"{RUNTIME_CATALOG_PROFILE},{FIRST_OPEN_PROFILE}"
_SIGNER_READER_GID = "FIREMUD_PRE_V1_SIGNER_READER_GID"

# Exact staged Deployment representation: this prefix is followed by the
# authored readiness argv as positional parameters, not interpolated shell.
_STAGED_READINESS_PREFIX = (
    "/bin/sh",
    "-ec",
    "\n".join((
        RECEIVER_MARKER_PRESENT + " || exit 1",
        'test -n "$FIREMUD_KIND_POD_IP" && test -n "$FIREMUD_KIND_POD_UID" || exit 1',
        RECEIVER_IP_MATCH + " || exit 1",
        RECEIVER_UID_MATCH + " || exit 1",
        'exec "$@"',
    )).replace("$", "$$"),
    "receiver-readiness",
)



@dataclass(frozen=True)
class ReceiverDeploymentInput:
    image: str
    environment_source: str | None
    literal_env: list[dict[str, str]]
    literal_env_sha256: str


def build_receiver_deployments(
    namespace: str,
    pods: dict[str, dict],
    inputs: dict[str, ReceiverDeploymentInput],
    *,
    catalog_capture_request_id: UUID | None = None,
    catalog_writer_uid: int | None = None,
    first_open_only: bool = False,
    installed_signer: bool = False,
) -> dict[str, dict]:
    """Render the two authored fixed Pod templates with independently pinned literal settings.

    Supply only values the run owner authorizes for display in Pod and Deployment specs.
    The owner retains responsibility for admission, live lineage and mutation exclusion.
    """
    if not valid_kind_namespace(namespace) or set(pods) != _RECEIVERS or set(inputs) != _RECEIVERS:
        raise ValueError("Receiver Deployments require the exact namespace and receiver pair")
    if catalog_capture_request_id is not None and namespace != "dev":
        raise ValueError("Game Session catalog capture requires the disposable dev namespace")
    if first_open_only and catalog_capture_request_id is None:
        raise ValueError("First OPEN requires the exact installed catalog capture")
    if first_open_only and not installed_signer:
        raise ValueError("First OPEN requires the installed-play-kind profile")

    if catalog_capture_request_id is not None:
        if type(catalog_writer_uid) is not int or not 0 < catalog_writer_uid < 2**31:
            raise ValueError("Game Session catalog capture requires the retained nonroot writer UID")
    elif catalog_writer_uid is not None:
        raise ValueError("Catalog writer UID requires a capture request")

    deployments = {}
    for name, pod in pods.items():
        pin = inputs[name]
        labels = {"firemud.dev/workload": name}
        metadata = pod["metadata"]
        spec = pod["spec"]
        annotations = metadata.get("annotations", {})
        if (
            pod.get("apiVersion") != "v1"
            or pod.get("kind") != "Pod"
            or set(pod) != {"apiVersion", "kind", "metadata", "spec"}
            or set(metadata) - {"name", "namespace", "labels", "annotations"}
            or metadata.get("name") != name
            or metadata.get("namespace") != namespace
            or metadata.get("labels") != labels
            or spec.get("restartPolicy") != "Never"
            or spec.get("automountServiceAccountToken") is not False
            or spec.get("enableServiceLinks") is not False
            or spec.get("initContainers")
            or spec.get("ephemeralContainers")
            or len(spec.get("containers", [])) != 1
            or any(
                volume.get("persistentVolumeClaim", {}).get("claimName") == CATALOG_OUTPUT_CLAIM
                for volume in spec.get("volumes", [])
            )
        ):
            raise ValueError(f"{name} requires its authored fixed Pod template")

        container = spec["containers"][0]
        staged = (
            name == "game-session-service"
            and annotations.get(ANNOTATION_PREFIX + "receiver-address-marker") == RECEIVER_MARKER
        )
        reserved_command = container.get("command") == RECEIVER_COMMAND
        if staged != reserved_command or (
            staged and (container.get("args") or not valid_receiver_startup_projection(spec, container))
        ):
            raise ValueError("Game Session startup marker requires the exact authored staged entrypoint and projection")
        if staged and not _has_authored_readiness_probe(container):
            raise ValueError("Staged Game Session requires its authored exec readiness probe")
        identity_env = RECEIVER_IDENTITY_ENV if staged else []
        expected_source = [] if pin.environment_source is None else [{"secretRef": {"name": pin.environment_source}}]
        if (
            container.get("name") != name
            or not valid_image_reference(pin.image)
            or container.get("image") != pin.image
            or container.get("envFrom", []) != expected_source
            or container.get("env", []) != identity_env
            or "restartPolicy" in container
            or "restartPolicyRules" in container
        ):
            raise ValueError(f"{name} container differs from its pinned template")
        capture = (
            catalog_capture_environment(
                catalog_capture_request_id, environment=pin.literal_env, installed_signer=installed_signer,
                first_open_only=first_open_only,
            )
            if name == "game-session-service" and catalog_capture_request_id is not None
            else ()
        )
        if capture and (not staged or any(entry not in pin.literal_env for entry in capture)):
            raise ValueError("Game Session capture requires the staged receiver and its exact pinned inputs")
        _verify_literal_environment(name, pin, capture, installed_signer=installed_signer)
        if first_open_only and capture and {
            "name": "SPRING_PROFILES_ACTIVE", "value": "installed-play-kind",
        } not in pin.literal_env:
            raise ValueError("First OPEN requires the pinned installed-play-kind profile")

        template_spec = deepcopy(spec)
        template_spec["restartPolicy"] = "Always"
        template_container = template_spec["containers"][0]
        template_container["restartPolicy"] = "Never"
        template_container.pop("envFrom", None)
        template_container["env"] = deepcopy([*identity_env, *pin.literal_env])
        if staged:
            stage_protected_pod_uid(template_spec)
            probe = template_container["readinessProbe"]["exec"]
            # Preserve the already-escaped authored argv as positional
            # parameters, never as part of the marker-check shell body.
            probe["command"] = [*_STAGED_READINESS_PREFIX, *probe["command"]]
        if capture:
            security = template_container.setdefault("securityContext", {})
            pod_user = template_spec.get("securityContext", {}).get("runAsUser")
            current = security.get("runAsUser", pod_user)
            if current is not None and (type(current) is not int or current != catalog_writer_uid):
                raise ValueError("Game Session identity differs from its retained catalog writer UID")
            security.update(runAsUser=catalog_writer_uid, runAsNonRoot=True)
            _mount_catalog_output(template_spec, template_container)
        template_metadata = deepcopy({"labels": labels, "annotations": annotations})
        deployments[name] = {
            "apiVersion": "apps/v1",
            "kind": "Deployment",
            "metadata": {"name": name, "namespace": namespace, **deepcopy(template_metadata)},
            "spec": {
                "replicas": 1,
                "strategy": {"type": "Recreate"},
                "selector": {"matchLabels": labels},
                "template": {"metadata": template_metadata, "spec": template_spec},
            },
        }
    return deployments


def _has_authored_readiness_probe(container: dict) -> bool:
    probe = container.get("readinessProbe")
    if not isinstance(probe, dict) or any(key in probe for key in ("httpGet", "tcpSocket", "grpc")):
        return False
    probe_exec = probe.get("exec")
    command = probe_exec.get("command") if isinstance(probe_exec, dict) else None
    return (
        isinstance(command, list)
        and bool(command)
        and all(isinstance(argument, str) for argument in command)
        and bool(command[0])
    )


def valid_receiver_startup_projection(spec: dict, container: dict) -> bool:
    mount = {"name": RECEIVER_MARKER, "mountPath": RECEIVER_MOUNT, "readOnly": True}
    mounts = [
        entry for entry in container.get("volumeMounts", [])
        if entry.get("name") == RECEIVER_MARKER or entry.get("mountPath") == RECEIVER_MOUNT
    ]
    volumes = [entry for entry in spec.get("volumes", []) if entry.get("name") == RECEIVER_MARKER]
    if mounts != [mount] or len(volumes) != 1 or volumes[0].keys() != {"name", "configMap"}:
        return False
    config = volumes[0]["configMap"]
    if not isinstance(config, dict) or config.get("name") != RECEIVER_MARKER or config.get("optional") is not True:
        return False
    mode = config.get("defaultMode", 0o644)
    if type(mode) is not int or mode != 0o644:
        return False
    items = config.get("items", [])
    required = ("pod-ip", "pod-uid")
    return isinstance(items, list) and (
        not items
        or (len(items) == len(required) and all({"key": name, "path": name} in items for name in required))
    )


def receiver_preserves_local_fixture_default(environment) -> bool:
    # This projection selects the expected overlay, not whether the pin is valid.
    # The independent pin validator still rejects missing or malformed entries.
    if not isinstance(environment, (tuple, list)):
        return False
    return preserve_local_fixture_default({
        entry["name"]: entry["value"]
        for entry in environment
        if isinstance(entry, dict)
        and isinstance(entry.get("name"), str)
        and isinstance(entry.get("value"), str)
    })


def catalog_capture_environment(
    request_id: UUID, *, environment=(), installed_signer=False, first_open_only: bool = False,
) -> tuple[dict[str, str], ...]:
    """Render narrow capture properties compatible with the signer inventory's closed env."""
    if not isinstance(request_id, UUID) or request_id.int == 0:
        raise ValueError("Game Session catalog capture requires a nonnil UUID")
    profiles = [FIRST_OPEN_CAPTURE_SELECTOR if first_open_only else RUNTIME_CATALOG_PROFILE]
    if not first_open_only and not installed_signer and receiver_preserves_local_fixture_default(environment):
        profiles.append("local-fixture")
    return (
        {"name": _CAPTURE_PROFILE, "value": ",".join(profiles)},
        {"name": "FIREMUD_GRPC_WORKLOAD_NAMESPACE", "value": "dev"},
        {"name": _CAPTURE_ENABLED, "value": "true"},
        {"name": _CAPTURE_REQUEST, "value": str(request_id)},
    )


def _mount_catalog_output(spec, container):
    volumes = spec.setdefault("volumes", [])
    mounts = container.setdefault("volumeMounts", [])
    if not all(is_canonical_mount_path(item.get("mountPath")) for item in mounts):
        raise ValueError("Game Session catalog output requires canonical absolute mount paths")
    if any(
        item["name"] == CATALOG_OUTPUT_CLAIM
        or item.get("persistentVolumeClaim", {}).get("claimName") == CATALOG_OUTPUT_CLAIM
        for item in volumes
    ) or any(
        item["name"] == CATALOG_OUTPUT_CLAIM
        or runtime_mount_paths_overlap(item["mountPath"], CATALOG_OUTPUT_PATH)
        for item in mounts
    ):
        raise ValueError("Game Session catalog output must have its own exclusive volume mount")
    volumes.append(
        {"name": CATALOG_OUTPUT_CLAIM, "persistentVolumeClaim": {"claimName": CATALOG_OUTPUT_CLAIM}}
    )
    mounts.append({"name": CATALOG_OUTPUT_CLAIM, "mountPath": CATALOG_OUTPUT_PATH, "readOnly": False})


def stage_protected_pod_uid(spec: dict) -> None:
    """Add the kubelet-owned identity that the authenticated receiver reads."""
    volume_name = "protected-pod-identity"
    mount_path = "/var/run/secrets/firemud/pod-identity"
    (container,) = spec["containers"]
    volumes = spec.setdefault("volumes", [])
    mounts = container.setdefault("volumeMounts", [])
    if any(volume["name"] == volume_name for volume in volumes) or any(
        mount["name"] == volume_name or mount["mountPath"] == mount_path for mount in mounts
    ):
        raise ValueError("Game Session protected Pod identity projection collides with a declared input")
    volumes.append(
        {
            "name": volume_name,
            "downwardAPI": {
                "defaultMode": 0o444,
                "items": [{"path": "uid", "fieldRef": {"apiVersion": "v1", "fieldPath": "metadata.uid"}}],
            },
        }
    )
    mounts.append({"name": volume_name, "mountPath": mount_path, "readOnly": True})


def has_signer_reader_gid(env):
    """Use the launcher's exact numeric syntax; live backing still owns the GID."""
    return any(
        entry["name"] == _SIGNER_READER_GID and re.fullmatch(r"[1-9][0-9]{0,8}", entry["value"])
        for entry in env
    )


def selects_first_open_profile(entry):
    normalized = re.sub(r"[_.-]", "", entry["name"]).upper()
    return normalized.startswith("SPRINGPROFILES") and FIRST_OPEN_PROFILE in {
        profile.strip() for profile in entry["value"].split(",")
    }


def _authored_catalog_activation(entry):
    name = re.sub(r"[_.-]", "", entry["name"]).upper()
    return name in {
        "FIREMUDSMOKEKINDRUNTIMECATALOGENABLED",
        "FIREMUDSMOKEKINDRUNTIMECATALOGCAPTUREENABLED",
        "FIREMUDSMOKEKINDRUNTIMECATALOGCAPTUREREQUESTID",
    } or (
        name.startswith("SPRINGPROFILES")
        and RUNTIME_CATALOG_PROFILE in {profile.strip() for profile in entry["value"].split(",")}
    )


def _verify_literal_environment(name, pin, capture=(), *, installed_signer=False):
    env = pin.literal_env
    if (
        not isinstance(env, list)
        or not all(
            isinstance(entry, dict)
            and entry.keys() == {"name", "value"}
            and isinstance(entry["name"], str)
            and _ENV_NAME.fullmatch(entry["name"])
            and isinstance(entry["value"], str)
            and "$(" not in entry["value"]
            and "$$" not in entry["value"]
            and "\x00" not in entry["value"]
            for entry in env
        )
        or len({entry["name"] for entry in env}) != len(env)
        or not any(entry["name"] == "FIREMUD_JWT_VERIFIER_CONFIG" and entry["value"] for entry in env)
        or any(
            entry["name"] in {
                "FIREMUD_KIND_POD_IP",
                "FIREMUD_KIND_POD_UID",
                "FIREMUD_AUTH_JWT_SECRET",
                "FIREMUD_AUTH_JWT_SECRET_PATH",
            }
            or entry["name"].upper() == "SPRING_APPLICATION_JSON"
            or entry["name"] in RUNTIME_CATALOG_JVM_OPTIONS
            or (
                entry["name"] in _CAPTURE_CONTROLS
                and entry not in capture
                and (entry["name"] != _CAPTURE_PROFILE or capture or installed_signer)
            )
            or "JWT_HMAC" in entry["name"]
            or "JWT_SIGNING_KEY" in entry["name"]
            for entry in env
        )
        or not _ENV_DIGEST.fullmatch(pin.literal_env_sha256)
    ):
        raise ValueError(f"{name} requires unambiguous pinned literal environment entries")
    if any(entry not in capture and selects_first_open_profile(entry) for entry in env):
        raise ValueError(f"{name} first-OPEN profile requires the exact generated capture selector")
    if any(entry not in capture and _authored_catalog_activation(entry) for entry in env):
        raise ValueError(f"{name} runtime catalog activation requires the explicit fixture opt-in")
    if capture and any(
        entry not in capture and entry["name"].upper() in {
            "FIREMUD_GRPC_WORKLOAD_NAMESPACE", "FIREMUD_GRPC_WORKLOADNAMESPACE",
        } for entry in env
    ):
        raise ValueError(f"{name} catalog capture requires its exact generated workload namespace")
    # The signer stage independently validates the exact authored ACTIVE value.
    # Do not let another Spring alias add a profile around that pinned value.
    if installed_signer and any(
        entry not in capture
        and entry["name"] != "SPRING_PROFILES_ACTIVE"
        and re.sub(r"[_.-]", "", entry["name"]).upper().startswith("SPRINGPROFILES")
        for entry in env
    ):
        raise ValueError(f"{name} installed signer requires its exact authored Spring profile selectors")
    if capture and any(
        entry not in capture and incompatible_fixture_spring_profile(
            entry["name"], entry["value"], installed_signer=installed_signer,
        ) for entry in env
    ):
        raise ValueError("Game Session catalog capture requires fixture-only Spring profiles")
    encoded = json.dumps(env, sort_keys=True, separators=(",", ":")).encode()
    if sha256(encoded).hexdigest() != pin.literal_env_sha256:
        raise ValueError(f"{name} literal environment differs from its independent pin")
    # The authored Account entrypoint requires a dedicated nonzero numeric
    # reader group. The installation owner still binds this value to the backing.
    if name == "account-service" and not has_signer_reader_gid(env):
        raise ValueError("Account signer-reader group requires a pinned signer reader GID")
