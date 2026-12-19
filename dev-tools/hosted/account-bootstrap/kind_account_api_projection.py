"""Verify the isolated Account reader's one explicitly pinned API projection.

The run owner retains independent pins for the Pod and immutable ConfigMap.
For staged trust, the owner also obtains effective protected-file digests from
the pinned Pod. This module never reads or requests bearer credentials.
"""

import hashlib
import re
from collections.abc import Mapping
from dataclasses import dataclass
from pathlib import Path
from types import MappingProxyType

from kind_world_socket_backing import is_canonical_mount_path, mount_paths_overlap

ACCOUNT = "account-service"
TOKEN_ROOT = "/var/run/secrets/firemud/account-jwt-api-token"
TOKEN_STAGE_ROOT = "/run/firemud-kube-token"
# Kubernetes projects ConfigMap files through symlinks. The Java verifier
# requires regular root-owned files in its protected path; the owned launcher
# must materialize this read-only source using the established permissions.
TRUST_ROOT = "/pre-v1-fixtures/account-jwt-api"
_PROTECTED_PATHS = (
    TOKEN_ROOT,
    TOKEN_STAGE_ROOT,
    "/run/secrets/firemud/account-jwt-api-token",
    TRUST_ROOT,
    "/etc/firemud/account-jwt-api",
)
def _canonical_runtime_mount(path):
    """Compare only the established runtime-directory alias, without filesystem access."""
    if path == "/var/run" or path.startswith("/var/run/"):
        return path.removeprefix("/var")
    return path


TRUST_KEYS = {"binding.json", "serving-ca.pem", "validator-inventory.json"}
_DNS = re.compile(r"[a-z0-9](?:[-a-z0-9]{0,61}[a-z0-9])?\Z")
_DIGEST = re.compile(r"[0-9a-f]{64}\Z")


@dataclass(frozen=True)
class AccountApiProjectionStage:
    namespace: str
    pod_name: str
    service_account: str
    audience: str
    expiration_seconds: int
    token_volume: str
    trust_volume: str
    trust_config_map: str


@dataclass(frozen=True)
class AccountApiProjectionPlan(AccountApiProjectionStage):
    trust_sha256: Mapping[str, str]

    def __post_init__(self):
        object.__setattr__(self, "trust_sha256", MappingProxyType(dict(self.trust_sha256)))


@dataclass(frozen=True)
class AccountApiProjectionPin(AccountApiProjectionPlan):
    pod_uid: str
    trust_uid: str


def _require(condition, reason):
    if not condition:
        raise ValueError("Account API projection: " + reason)


def account_owned_stage_command():
    """Render the sole supported staging command without a launcher volume."""
    script = Path(__file__).with_name("kind-account-owned-entrypoint.sh").read_text(encoding="utf-8")
    # Keep shell expansions literal through kubelet's command expansion.
    return ["/bin/bash", "-p", "-c", script.replace("$", "$$")]


def verify_account_api_projection(pods, trust_config_map, *, pin: AccountApiProjectionPin):
    """Return the only live Pod UID/volume pair eligible for the exception."""
    return _verify_live_projection(pods, trust_config_map, pin, staged=False)


def verify_staged_account_api_projection(
    pods,
    trust_config_map,
    *,
    pin: AccountApiProjectionPin,
    effective_trust_sha256: Mapping[str, str],
):
    """Check staged Account trust using independent live and effective readback.

    The owner must call this successfully before sealing a fixture that uses
    the staged Account projection. The owner observes the regular files under
    /etc/firemud/account-jwt-api on the pinned Pod and passes their SHA-256
    digests as effective readback. The generic manifest seal does not call
    this verifier.
    """
    result = _verify_live_projection(pods, trust_config_map, pin, staged=True)
    _require(effective_trust_sha256 == pin.trust_sha256, "effective trust does not match the owner pins")
    return result


def _verify_live_projection(pods, trust_config_map, pin, *, staged):
    _require(
        isinstance(pin, AccountApiProjectionPin)
        and isinstance(pin.pod_uid, str)
        and bool(pin.pod_uid)
        and isinstance(pin.trust_uid, str)
        and bool(pin.trust_uid),
        "invalid independent live object pins",
    )
    _verify_trust(trust_config_map, pin, trust_uid=pin.trust_uid)
    _verify_pods(pods, pin, pod_uid=pin.pod_uid, staged=staged)
    return pin.pod_uid, pin.token_volume


def verify_account_api_projection_plan(pods, trust_config_map, *, plan: AccountApiProjectionPlan):
    """Return the render-time Pod name/volume pair with mandatory immutable trust."""
    _require(type(plan) is AccountApiProjectionPlan, "expected a render-only plan")
    _verify_trust(trust_config_map, plan, trust_uid=None)
    _verify_pods(pods, plan, pod_uid=None, staged=False)
    return plan.pod_name, plan.token_volume


def verify_account_api_projection_stage(pods, *, stage: AccountApiProjectionStage):
    """Return the render-time Pod name/volume pair for the isolated waiting launcher.

    This only checks the render-time shape for scheduling and Pod observation.
    The run owner must call verify_staged_account_api_projection before sealing
    a fixture that uses this stage; this check provides no live trust readback.
    """
    _require(type(stage) is AccountApiProjectionStage, "expected a render-only stage")
    _verify_pods(pods, stage, pod_uid=None, staged=True)
    return stage.pod_name, stage.token_volume


def _references_trust_config_map(spec, trust_name):
    for volume in spec.get("volumes", []):
        if volume.get("configMap", {}).get("name") == trust_name:
            return True
        if any(
            source.get("configMap", {}).get("name") == trust_name
            for source in volume.get("projected", {}).get("sources", [])
        ):
            return True
    for group in ("containers", "initContainers", "ephemeralContainers"):
        for container in spec.get(group, []):
            if any(ref.get("configMapRef", {}).get("name") == trust_name for ref in container.get("envFrom", [])):
                return True
            if any(
                env.get("valueFrom", {}).get("configMapKeyRef", {}).get("name") == trust_name
                for env in container.get("env", [])
            ):
                return True
    return False


def _verify_pods(pods, pin, *, pod_uid, staged):
    _require(
        all(
            isinstance(value, str) and _DNS.fullmatch(value)
            for value in (
                pin.namespace,
                pin.pod_name,
                pin.service_account,
                pin.token_volume,
                pin.trust_volume,
                pin.trust_config_map,
            )
        )
        and pin.service_account == ACCOUNT
        and pin.token_volume != pin.trust_volume
        and isinstance(pin.audience, str)
        and 0 < len(pin.audience) <= 256
        and all("!" <= char <= "~" for char in pin.audience)
        and type(pin.expiration_seconds) is int
        and 600 <= pin.expiration_seconds <= 3600,
        "invalid independent pins",
    )
    observed = False
    for pod in pods:
        metadata, spec = pod.get("metadata", {}), pod.get("spec", {})
        _require(
            pod.get("apiVersion", "v1") == "v1"
            and pod.get("kind", "Pod") == "Pod"
            and metadata.get("namespace") == pin.namespace
            and spec.get("automountServiceAccountToken") is False,
            "unexpected Pod or implicit API token",
        )
        is_account = (metadata.get("name"), metadata.get("uid")) == (pin.pod_name, pod_uid)
        volumes = spec.get("volumes", [])
        named = {volume.get("name"): volume for volume in volumes}
        _require(len(named) == len(volumes) and None not in named, "ambiguous Pod volumes")
        token_volumes = [
            volume
            for volume in volumes
            if any("serviceAccountToken" in source for source in volume.get("projected", {}).get("sources", []))
        ]
        if not is_account:
            _require(
                not token_volumes and metadata.get("name") != pin.pod_name,
                "unexpected projected API token or replaced Account Pod",
            )
            _require(
                not _references_trust_config_map(spec, pin.trust_config_map),
                "Account trust ConfigMap reference outside the pinned Pod",
            )
            continue
        _require(
            not observed
            and not metadata.get("deletionTimestamp")
            and not spec.get("ephemeralContainers")
            and not spec.get("initContainers")
            and all(spec.get(key, False) is False for key in ("hostPID", "hostIPC", "hostNetwork", "shareProcessNamespace"))
            and spec.get("serviceAccountName") == pin.service_account
            and spec.get("serviceAccount", pin.service_account) == pin.service_account,
            "wrong or ambiguous Account service identity",
        )
        observed = True
        expected_token = {
            "name": pin.token_volume,
            "projected": {
                "defaultMode": 0o440,
                "sources": [
                    {
                        "serviceAccountToken": {
                            "audience": pin.audience,
                            "expirationSeconds": pin.expiration_seconds,
                            "path": "token",
                        }
                    },
                ],
            },
        }
        _require(token_volumes == [expected_token], "unexpected API token projection")
        expected_trust = {
            "name": pin.trust_volume,
            "configMap": {
                "name": pin.trust_config_map,
                "defaultMode": 0o440,
            },
        }
        if staged:
            expected_trust["configMap"]["optional"] = True
        _require(named.get(pin.trust_volume) == expected_trust, "unexpected trust projection")
        expected_mounts = [
            {"name": pin.token_volume, "mountPath": TOKEN_STAGE_ROOT if staged else TOKEN_ROOT, "readOnly": True},
            {"name": pin.trust_volume, "mountPath": TRUST_ROOT, "readOnly": True},
        ]
        containers = spec.get("containers", [])
        _require(
            len(containers) == 1 and containers[0].get("name") == ACCOUNT,
            "wrong Account application container",
        )
        for group in (containers, spec.get("initContainers", [])):
            for container in group:
                if staged and group is containers and container.get("name") == ACCOUNT:
                    _require(
                        container.get("command") == account_owned_stage_command() and container.get("args", []) == [],
                        "unexpected Account trust staging command",
                    )
                mounts = []
                for mount in container.get("volumeMounts", []):
                    path = mount.get("mountPath")
                    _require(is_canonical_mount_path(path), "noncanonical absolute mount path")
                    overlaps = any(
                        mount_paths_overlap(path, target)
                        or mount_paths_overlap(_canonical_runtime_mount(path), _canonical_runtime_mount(target))
                        for target in _PROTECTED_PATHS
                    )
                    if mount.get("name") in (pin.token_volume, pin.trust_volume) or overlaps:
                        mounts.append(mount)
                expected = expected_mounts if group is containers and container.get("name") == ACCOUNT else []
                _require(
                    len(mounts) == len(expected)
                    and all(mount in expected for mount in mounts)
                    and all(mount in mounts for mount in expected),
                    "API files are not exclusive to Account",
                )
    _require(observed, "pinned Account Pod was not observed")


def _verify_trust(trust_config_map, pin, *, trust_uid):
    _require(isinstance(trust_config_map, dict), "missing immutable trust")
    _require(
        set(pin.trust_sha256) == TRUST_KEYS
        and all(isinstance(digest, str) and _DIGEST.fullmatch(digest) for digest in pin.trust_sha256.values()),
        "invalid trust pins",
    )
    metadata = trust_config_map.get("metadata", {})
    data = trust_config_map.get("data", {})
    _require(
        trust_config_map.get("kind", "ConfigMap") == "ConfigMap"
        and trust_config_map.get("apiVersion", "v1") == "v1"
        and metadata.get("name") == pin.trust_config_map
        and metadata.get("namespace") == pin.namespace
        and metadata.get("uid") == trust_uid
        and not metadata.get("deletionTimestamp")
        and trust_config_map.get("immutable") is True
        and not trust_config_map.get("binaryData")
        and set(data) == TRUST_KEYS
        and all(
            isinstance(value, str) and bool(value)
            and hashlib.sha256(value.encode()).hexdigest() == pin.trust_sha256[key]
            for key, value in data.items()
        ),
        "live immutable trust does not match the owner pins",
    )
