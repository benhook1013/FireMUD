"""Closed Account/Game Session qualification readback, not mutation authority."""

import json
import re
from dataclasses import dataclass, replace
from hashlib import sha256
from ipaddress import ip_address
from types import MappingProxyType

from kind_application_custody import matches_pinned_runtime_image
from kind_application_manifest import RECEIVER_COMMAND, RECEIVER_IDENTITY_ENV
from kind_coordination_tls import receiver_coordination_prefix, receiver_coordination_reference
from kind_first_open_storage import (
    FIRST_OPEN_READINESS_COMMAND,
    first_open_database_reference,
    first_open_storage_environment,
)
from kind_installed_issuer_layout import (
    ADMISSION_DATABASE_CREDENTIALS,
    admission_database_reference,
    issuer_database_reference,
)
from kind_receiver_deployments import (
    _STAGED_READINESS_PREFIX,
    FIRST_OPEN_CAPTURE_SELECTOR,
    _has_authored_readiness_probe,
    has_signer_reader_gid,
    selects_first_open_profile,
    stage_protected_pod_uid,
    valid_receiver_startup_projection,
)

_RECEIVERS = frozenset(("account-service", "game-session-service"))
_OCI = re.compile(r"[^@]+@sha256:[0-9a-f]{64}\Z")
ACCOUNT_DATABASE_SECRET = "installed-account-postgres"


def account_database_reference():
    return {
        "name": "FIREMUD_POSTGRES_PASSWORD",
        "valueFrom": {"secretKeyRef": {"name": ACCOUNT_DATABASE_SECRET, "key": "password"}},
    }


@dataclass(frozen=True)
class ReceiverPin:
    deployment_uid: str
    generation: int
    replica_set: str
    replica_set_uid: str
    selector: dict[str, str]
    template_hash: str
    replicas: int
    image: str
    literal_env_sha256: str
    pods: dict[str, tuple[str, str]]  # Pod UID -> (canonical IP, container incarnation ID)
    coordination_credential: bool = False
    first_open_credential: bool = False
    issuer_credential: bool = False
    initial_account_credential: bool = False
    original_new_credential: bool = False
    final_admission_credential: bool = False
    account_database_credential: bool = False


@dataclass(frozen=True)
class VerifiedGameSessionPod:
    namespace: str
    name: str
    uid: str
    ip: str
    container_id: str
    replica_set: str
    replica_set_uid: str
    readiness_command: tuple[str, ...]

    def matches(self, pod):
        try:
            metadata = _object(pod, "v1", "Pod", self.namespace, self.name, self.uid)
            _controller(metadata, "ReplicaSet", self.replica_set, self.replica_set_uid)
            status = pod["status"]
            containers = pod["spec"]["containers"]
            return (
                isinstance(containers, list)
                and len(containers) == 1
                and isinstance(containers[0], dict)
                and containers[0].get("name") == "game-session-service"
                and bool(self.readiness_command)
                and _readiness_command(containers[0]) == self.readiness_command
                and status.get("phase") == "Running"
                and status.get("podIP") == self.ip
                and any(
                    row.get("name") == "game-session-service"
                    and row.get("containerID") == self.container_id
                    and isinstance(row.get("state", {}).get("running"), dict)
                    for row in status["containerStatuses"]
                )
            )
        except (KeyError, ValueError):
            return False


@dataclass(frozen=True)
class VerifiedReceiverLineages:
    pods: dict[str, dict[str, tuple[str, str]]]
    staged_game_session: dict[str, VerifiedGameSessionPod]
    namespace: str
    namespace_uid: str
    node: str
    node_uid: str
    pins: dict[str, ReceiverPin]

    def __post_init__(self):
        object.__setattr__(self, "pods", MappingProxyType({
            name: MappingProxyType(dict(pods)) for name, pods in self.pods.items()
        }))
        object.__setattr__(self, "staged_game_session", MappingProxyType(dict(self.staged_game_session)))
        object.__setattr__(self, "pins", MappingProxyType({
            name: _snapshot_pin(pin) for name, pin in self.pins.items()
        }))


def _snapshot_pin(pin):
    _require(type(pin) is ReceiverPin)
    return replace(
        pin, selector=MappingProxyType(dict(pin.selector)),
        pods=MappingProxyType({uid: tuple(identity) for uid, identity in pin.pods.items()}),
    )


def _require(ok):
    if not ok:
        raise ValueError("fixture receiver lineage or held identity unavailable")


def _object(value, api, kind, namespace, name, uid):
    metadata = value["metadata"]
    _require(
        value.get("apiVersion") == api
        and value.get("kind") == kind
        and bool(uid)
        and metadata.get("namespace") == namespace
        and metadata.get("name") == name
        and metadata.get("uid") == uid
        and not metadata.get("deletionTimestamp")
    )
    return metadata


def _controller(metadata, kind, name, uid):
    owners = metadata.get("ownerReferences")
    _require(isinstance(owners, list) and len(owners) == 1)
    owner = owners[0]
    _require(
        owner.get("apiVersion") == "apps/v1"
        and owner.get("kind") == kind
        and owner.get("controller") is True
        and owner.get("name") == name
        and owner.get("uid") == uid
    )


def _readiness_command(container):
    if not _has_authored_readiness_probe(container):
        return None
    return tuple(container["readinessProbe"]["exec"]["command"])


def _has_staged_readiness_guard(container):
    command = _readiness_command(container)
    prefix_size = len(_STAGED_READINESS_PREFIX)
    return (
        command is not None
        and command[:prefix_size] == _STAGED_READINESS_PREFIX
        and len(command) > prefix_size
        and bool(command[prefix_size])
    )


def _verify_container(spec, workload, pin):
    _require(not spec.get("initContainers") and not spec.get("ephemeralContainers"))
    containers = spec.get("containers")
    _require(isinstance(containers, list) and len(containers) == 1)
    container = containers[0]
    env = container.get("env", [])
    _require(
        spec.get("restartPolicy") == "Always"
        and spec.get("automountServiceAccountToken") is False
        and spec.get("enableServiceLinks") is False
        and container.get("restartPolicy") == "Never"
        and not container.get("restartPolicyRules")
        and container.get("name") == workload
        and container.get("image") == pin.image
        and _OCI.fullmatch(pin.image) is not None
        and not container.get("envFrom")
        and isinstance(env, list)
    )
    staged = workload == "game-session-service" and container.get("command") == RECEIVER_COMMAND
    if staged:
        # Compare the live shape with the renderer's exact projection contract.
        protected = {"containers": [{}]}
        stage_protected_pod_uid(protected)
        (uid_volume,) = protected["volumes"]
        (uid_mount,) = protected["containers"][0]["volumeMounts"]
        _require(
            [volume for volume in spec.get("volumes", []) if volume.get("name") == uid_volume["name"]] == [uid_volume]
            and [
                mount
                for mount in container.get("volumeMounts", [])
                if mount.get("name") == uid_mount["name"] or mount.get("mountPath") == uid_mount["mountPath"]
            ]
            == [uid_mount]
        )
        _require(
            env[:2] == RECEIVER_IDENTITY_ENV
            and not container.get("args")
            and valid_receiver_startup_projection(spec, container)
            and _has_staged_readiness_guard(container)
        )
    _require(all(isinstance(entry, dict) for entry in env))
    _require(len({entry.get("name") for entry in env if isinstance(entry.get("name"), str)}) == len(env))
    installed_account = workload == "account-service" and any(
        entry.get("name") == "FIREMUD_SMOKE_AUTHENTIC_SIGNER_READINESS_ENABLED"
        and entry.get("value") == "true"
        for entry in env
    )
    if installed_account:
        _require(env[:2] == RECEIVER_IDENTITY_ENV)
    literals = env[2:] if staged or installed_account else env
    ca_prefix = receiver_coordination_prefix(workload) + "INSTALLED_CA_"
    _require(all(type(value) is bool for value in (
        pin.coordination_credential, pin.first_open_credential, pin.issuer_credential,
        pin.initial_account_credential, pin.original_new_credential, pin.final_admission_credential,
        pin.account_database_credential,
    )))
    _require(not pin.final_admission_credential or pin.original_new_credential)
    _require(not pin.original_new_credential or pin.initial_account_credential)
    _require(not pin.initial_account_credential or pin.issuer_credential)
    expected_references = []
    if pin.coordination_credential:
        expected_references.append(receiver_coordination_reference(workload))
    if pin.account_database_credential:
        _require(workload == "account-service")
        expected_references.append(account_database_reference())
    if pin.issuer_credential:
        _require(workload == "game-session-service" and staged and pin.first_open_credential)
        expected_references.append(issuer_database_reference())
    admission_credentials = (
        pin.initial_account_credential, pin.original_new_credential, pin.final_admission_credential,
    )
    for enabled, (_, variable, role) in zip(admission_credentials, ADMISSION_DATABASE_CREDENTIALS, strict=True):
        if enabled:
            expected_references.append(admission_database_reference(variable, role))
    if pin.first_open_credential:
        _require(staged and _readiness_command(container) == FIRST_OPEN_READINESS_COMMAND)
        expected_references.append(first_open_database_reference())
    if expected_references:
        count = len(expected_references)
        _require(literals[-count:] == expected_references)
        literals = literals[:-count]
    _require(
        {entry["name"] for entry in literals if isinstance(entry.get("name"), str)
             and entry["name"].startswith(ca_prefix)}
        == ({ca_prefix + "PEM_BASE64", ca_prefix + "SHA256"} if pin.coordination_credential else set())
    )
    _require(
        all(
            entry.keys() in ({"name"}, {"name", "value"})
            and bool(entry["name"])
            and isinstance(entry.get("value", ""), str)
            for entry in literals
        )
    )
    literals = [{"name": entry["name"], "value": entry.get("value", "")} for entry in literals]
    _require(any(entry["name"] == "FIREMUD_JWT_VERIFIER_CONFIG" and entry["value"] for entry in literals))
    environment = {entry["name"]: entry["value"] for entry in literals}
    if pin.issuer_credential:
        _require(environment.get("FIREMUD_SMOKE_ISSUER_BOOTSTRAP_ENABLED") == "true")
    else:
        _require("FIREMUD_SMOKE_ISSUER_BOOTSTRAP_ENABLED" not in environment)
    for enabled, (selector, _, _) in zip(admission_credentials, ADMISSION_DATABASE_CREDENTIALS, strict=True):
        _require(environment.get(selector) == "true" if enabled else selector not in environment)
    _require(
        environment.get("FIREMUD_SMOKE_INSTALLED_CANONICAL_LOOK") == "true"
        if pin.final_admission_credential
        else "FIREMUD_SMOKE_INSTALLED_CANONICAL_LOOK" not in environment
    )
    first_open_selectors = [entry for entry in literals if selects_first_open_profile(entry)]
    expected_selector = {"name": "SPRING_PROFILES_INCLUDE", "value": FIRST_OPEN_CAPTURE_SELECTOR}
    _require(first_open_selectors == ([expected_selector] if pin.first_open_credential else []))
    if pin.first_open_credential:
        _require(all(environment.get(name) == value for name, value in first_open_storage_environment().items()))
    if workload == "account-service":
        _require(has_signer_reader_gid(literals))
    raw = json.dumps(literals, sort_keys=True, separators=(",", ":")).encode()
    _require(sha256(raw).hexdigest() == pin.literal_env_sha256)
    return staged


def verify_receiver_lineages(
    namespace,
    namespace_uid,
    namespace_observation,
    node,
    node_uid,
    node_observation,
    pins,
    observed,
    *,
    require_mutation_exclusion,
    owner_images=None,
):
    """Verify exact observed receivers under caller-retained external custody.

    The callback must affirm actual mutation/replacement exclusion for the
    fixed namespace, node, and deployment UIDs, not merely reread snapshots.
    Its owner must continue holding that authority through World commit.
    """
    _require(bool(namespace_uid) and bool(node_uid) and set(pins) == _RECEIVERS and set(observed) == _RECEIVERS)
    pins = {name: _snapshot_pin(pin) for name, pin in pins.items()}
    _require(namespace == "dev" or not any(
        pin.coordination_credential or pin.first_open_credential for pin in pins.values()
    ))
    deployments = frozenset(pin.deployment_uid for pin in pins.values())
    _require(len(deployments) == 2 and all(deployments))

    def held():
        _require(require_mutation_exclusion(namespace_uid, node_uid, deployments) is True)

    held()
    _object(namespace_observation, "v1", "Namespace", None, namespace, namespace_uid)
    _object(node_observation, "v1", "Node", None, node, node_uid)
    result = {}
    staged_game_session = {}
    seen_uids = set()
    for workload, pin in pins.items():
        deployment, replica_set, pods = observed[workload]
        _require(
            type(pin.replicas) is int
            and 1 <= pin.replicas <= 128
            and len(pin.pods) == len(pods) == pin.replicas
            and type(pin.generation) is int
            and pin.generation > 0
            and bool(pin.template_hash)
            and bool(pin.selector)
            and "pod-template-hash" not in pin.selector
        )
        dep = _object(deployment, "apps/v1", "Deployment", namespace, workload, pin.deployment_uid)
        rs = _object(replica_set, "apps/v1", "ReplicaSet", namespace, pin.replica_set, pin.replica_set_uid)
        _require(
            not dep.get("ownerReferences")
            and dep.get("generation") == pin.generation
            and deployment["status"].get("observedGeneration") == pin.generation
            and deployment["status"].get("updatedReplicas") == pin.replicas
        )
        _controller(rs, "Deployment", workload, pin.deployment_uid)
        staged = None
        readiness_command = None
        for obj, labels in (
            (deployment, pin.selector),
            (
                replica_set,
                {
                    **pin.selector,
                    "pod-template-hash": pin.template_hash,
                },
            ),
        ):
            spec = obj["spec"]
            selector = spec["selector"]
            template = spec["template"]
            _require(
                spec.get("replicas") == pin.replicas
                and selector.get("matchLabels") == labels
                and not selector.get("matchExpressions")
                and all(template["metadata"]["labels"].get(k) == v for k, v in labels.items())
            )
            template_staged = _verify_container(template["spec"], workload, pin)
            _require(staged is None or template_staged == staged)
            staged = template_staged
            if staged:
                command = _readiness_command(template["spec"]["containers"][0])
                _require(readiness_command is None or command == readiness_command)
                readiness_command = command
        found = {}
        for pod in pods:
            metadata, spec, status = pod["metadata"], pod["spec"], pod["status"]
            uid = metadata.get("uid")
            _object(pod, "v1", "Pod", namespace, metadata.get("name"), uid)
            _require(
                bool(metadata.get("name"))
                and uid in pin.pods
                and uid not in seen_uids
                and spec.get("nodeName") == node
                and status.get("phase") == "Running"
                and metadata.get("labels", {}).get("pod-template-hash") == pin.template_hash
                and all(metadata.get("labels", {}).get(k) == v for k, v in pin.selector.items())
            )
            _controller(metadata, "ReplicaSet", pin.replica_set, pin.replica_set_uid)
            _require(_verify_container(spec, workload, pin) == staged)
            if staged:
                _require(_readiness_command(spec["containers"][0]) == readiness_command)
            ip = str(ip_address(status["podIP"]))
            statuses = status["containerStatuses"]
            _require(
                len(statuses) == 1
                and statuses[0].get("name") == workload
                and isinstance(statuses[0].get("state", {}).get("running"), dict)
            )
            container = statuses[0].get("containerID")
            _require(
                isinstance(container, str)
                and bool(container)
                and pin.pods[uid] == (ip, container)
                and matches_pinned_runtime_image(
                    image=pin.image,
                    runtime_image_id=statuses[0].get("imageID"),
                    node=node,
                    node_uid=node_uid,
                    pod_uid=uid,
                    container_id=container,
                    owner_images=owner_images,
                )
            )
            seen_uids.add(uid)
            found[uid] = (ip, container)
            if staged:
                staged_game_session[uid] = VerifiedGameSessionPod(
                    namespace,
                    metadata["name"],
                    uid,
                    ip,
                    container,
                    pin.replica_set,
                    pin.replica_set_uid,
                    readiness_command,
                )
        _require(found == pin.pods)
        result[workload] = found
    held()
    return VerifiedReceiverLineages(result, staged_game_session, namespace, namespace_uid, node, node_uid, pins)
