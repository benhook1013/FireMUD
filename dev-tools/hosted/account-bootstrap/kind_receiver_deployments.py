"""Render receiver Deployment templates for an owner-controlled Kind installation."""

import json
import re
from copy import deepcopy
from dataclasses import dataclass
from hashlib import sha256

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
)
from kind_application_prototype import valid_image_reference

_RECEIVERS = {"account-service", "game-session-service"}
_ENV_NAME = re.compile(r"[A-Za-z_][A-Za-z0-9_]*")
_ENV_DIGEST = re.compile(r"[0-9a-f]{64}")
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
) -> dict[str, dict]:
    """Render the two authored fixed Pod templates with independently pinned literal settings.

    Supply only values the run owner authorizes for display in Pod and Deployment specs.
    The owner retains responsibility for admission, live lineage and mutation exclusion.
    """
    if not valid_kind_namespace(namespace) or set(pods) != _RECEIVERS or set(inputs) != _RECEIVERS:
        raise ValueError("Receiver Deployments require the exact namespace and receiver pair")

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
        _verify_literal_environment(name, pin)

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


def _verify_literal_environment(name, pin):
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
            entry["name"]
            in {
                "FIREMUD_KIND_POD_IP",
                "FIREMUD_KIND_POD_UID",
                "SPRING_APPLICATION_JSON",
                "JAVA_TOOL_OPTIONS",
                "JDK_JAVA_OPTIONS",
                "FIREMUD_AUTH_JWT_SECRET",
                "FIREMUD_AUTH_JWT_SECRET_PATH",
            }
            or "JWT_HMAC" in entry["name"]
            or "JWT_SIGNING_KEY" in entry["name"]
            for entry in env
        )
        or not _ENV_DIGEST.fullmatch(pin.literal_env_sha256)
    ):
        raise ValueError(f"{name} requires unambiguous pinned literal environment entries")
    encoded = json.dumps(env, sort_keys=True, separators=(",", ":")).encode()
    if sha256(encoded).hexdigest() != pin.literal_env_sha256:
        raise ValueError(f"{name} literal environment differs from its independent pin")
    # The authored Account entrypoint requires a dedicated nonzero numeric
    # reader group. The installation owner still binds this value to the backing.
    if name == "account-service" and not any(
        entry["name"] == _SIGNER_READER_GID and re.fullmatch(r"[1-9][0-9]{0,8}", entry["value"])
        for entry in env
    ):
        raise ValueError("Account signer-reader group must match the authored literal format")
