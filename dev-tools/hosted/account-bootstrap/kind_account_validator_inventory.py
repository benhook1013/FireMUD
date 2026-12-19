"""Bind the existing Account inventory format to the fixture's current receiver lineages."""

import hashlib
import ipaddress
import json
import re
from dataclasses import asdict
from urllib.parse import urlsplit
from uuid import UUID

from kind_account_api_projection import TOKEN_ROOT, AccountApiProjectionPlan, AccountApiProjectionStage
from kind_receiver_lineage import ReceiverPin, VerifiedReceiverLineages

_WORKLOADS = ("account-service", "game-session-service")
_API_SCOPE = (
    "environmentId", "clusterId", "namespace", "expectedClusterIncarnationUid", "expectedNamespaceUid",
)
_DIGEST = re.compile(r"[0-9a-f]{64}")
_IMAGE = re.compile(r"[^\s@]+@sha256:[0-9a-f]{64}")
_NAME = re.compile(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
_RBAC = "rbac.authorization.k8s.io"
INSTALLED_VALIDATOR_CACHE_AGE_SECONDS = 60
_MAX_RUNTIME_CONFIG_BYTES = 8 * 1024


def require_installed_game_session_verifier_cache(literal: str) -> None:
    """Check the inventory's fixed cache policy without changing pinned bytes."""
    def invalid():
        return ValueError("Installed Game Session verifier cache must match the inventory policy")

    def unique(pairs):
        document = dict(pairs)
        if len(document) != len(pairs):
            raise invalid()
        return document

    def refuse_constant(_):
        raise invalid()

    try:
        if len(literal) > _MAX_RUNTIME_CONFIG_BYTES or len(literal.encode("utf-8")) > _MAX_RUNTIME_CONFIG_BYTES:
            raise invalid()
        document = json.loads(literal, object_pairs_hook=unique, parse_constant=refuse_constant)
    except (ValueError, RecursionError):
        raise invalid() from None
    if not isinstance(document, dict):
        raise invalid()
    value = document.get("maxCacheAgeSeconds")
    if type(value) is not int or value != INSTALLED_VALIDATOR_CACHE_AGE_SECONDS:
        raise invalid()


def render_staged_account_trust(stage, api_binding, serving_ca, **inventory_inputs):
    """Return the immutable Account projection and the matching readback plan."""
    if (
        type(stage) is not AccountApiProjectionStage or stage.namespace != "dev"
        or stage.pod_name != "account-service" or stage.service_account != "account-service"
        or not isinstance(serving_ca, bytes) or not 0 < len(serving_ca) <= 64 * 1024
        or api_binding.get("servingCaSha256") != hashlib.sha256(serving_ca).hexdigest()
        or api_binding.get("servingCaPath") != "/etc/firemud/account-jwt-api/serving-ca.pem"
        or api_binding.get("bearerTokenPath") != f"{TOKEN_ROOT}/token"
        or api_binding.get("expectedApiUsername") != f"system:serviceaccount:dev:{stage.service_account}"
    ):
        raise ValueError("Account trust inputs differ from the pinned isolated projection")
    inventory = serialize_kind_account_validator_inventory(api_binding, **inventory_inputs)
    data = {
        "binding.json": _canonical(api_binding).decode("utf-8") + "\n",
        "serving-ca.pem": serving_ca.decode("utf-8"),
        "validator-inventory.json": inventory.decode("utf-8"),
    }
    config_map = {
        "apiVersion": "v1",
        "kind": "ConfigMap",
        "metadata": {"name": stage.trust_config_map, "namespace": stage.namespace},
        "immutable": True,
        "data": data,
    }
    digests = {name: hashlib.sha256(value.encode("utf-8")).hexdigest() for name, value in data.items()}
    return config_map, AccountApiProjectionPlan(**asdict(stage), trust_sha256=digests)


def kind_account_receiver_access(stage, receiver_pins, verify_current_receivers):
    """Render the existing Account Kubernetes reader/publisher permission in the held dev run."""
    if (
        type(stage) is not AccountApiProjectionStage or stage.namespace != "dev"
        or stage.service_account != "account-service" or stage.pod_name != "account-service"
        or set(receiver_pins) != set(_WORKLOADS)
    ):
        raise ValueError("Account receiver access requires the exact isolated installer stage")
    observed = verify_current_receivers()
    if (
        not _matches_verified_receivers(observed, receiver_pins, stage.namespace)
        or any(not _NAME.fullmatch(pin.replica_set) for pin in observed.pins.values())
    ):
        raise ValueError("Account receiver access requires both exact observed ReplicaSets")
    replicasets = sorted({pin.replica_set for pin in observed.pins.values()})
    if len(replicasets) != len(_WORKLOADS) or verify_current_receivers() != observed:
        raise ValueError("Account access scope changed during ReplicaSet qualification")
    return (
        *_role_and_binding("ClusterRole", "firemud-fixture-account-api", None, [
            {"apiGroups": [""], "resources": ["namespaces"], "resourceNames": ["dev", "kube-system"], "verbs": ["get"]},
            {"apiGroups": ["authentication.k8s.io"], "resources": ["selfsubjectreviews"], "verbs": ["create"]},
        ]),
        *_role_and_binding("Role", "firemud-fixture-account-validators", "dev", [
            {"apiGroups": ["apps"], "resources": ["deployments"], "resourceNames": list(_WORKLOADS), "verbs": ["get"]},
            {"apiGroups": ["apps"], "resources": ["replicasets"], "resourceNames": replicasets, "verbs": ["get"]},
            {"apiGroups": [""], "resources": ["pods"], "verbs": ["list"]},
            {"apiGroups": [""], "resources": ["configmaps"], "resourceNames": ["jwt-jwks"], "verbs": ["get", "patch"]},
        ]),
    )



def _matches_verified_receivers(observed, expected, namespace, namespace_uid=None):
    return (
        type(observed) is VerifiedReceiverLineages
        and observed.namespace == namespace
        and bool(observed.namespace_uid and observed.node and observed.node_uid)
        and (namespace_uid is None or observed.namespace_uid == namespace_uid)
        and set(observed.pods) == set(observed.pins) == set(_WORKLOADS)
        and all(
            type(expected[name]) is ReceiverPin
            and expected[name] == observed.pins[name]
            and observed.pins[name].pods == observed.pods[name]
            for name in _WORKLOADS
        )
    )

def _role_and_binding(kind, name, namespace, rules):
    api_version = _RBAC + "/v1"
    metadata = {"name": name}
    if namespace is not None:
        metadata["namespace"] = namespace
    return (
        {"apiVersion": api_version, "kind": kind, "metadata": metadata.copy(), "rules": rules},
        {
            "apiVersion": api_version,
            "kind": f"{kind}Binding",
            "metadata": metadata,
            "roleRef": {"apiGroup": _RBAC, "kind": kind, "name": name},
            "subjects": [{"kind": "ServiceAccount", "name": "account-service", "namespace": "dev"}],
        },
    )


def serialize_kind_account_validator_inventory(
    api_binding, *, protected_api_digest, cluster_uid, namespace_uid, receiver_pins,
    leaf_spki_pins, jwks_uri, verify_current_receivers,
):
    """Return installation input for the two fixed LOGIN validators.

    The caller holds the node and input mutation exclusion, and retains the
    selected Deployment pins, mounted leaf keys and API binding independently.
    The callback must actively re-run the closed lineage verification through
    that owner. The serialized input does not attest signer readiness.
    """
    previous = {key: value for key, value in api_binding.items() if key != "bindingDigest"}
    if (
        api_binding.get("version") != "account-jwt-jwks-api-binding/v1"
        or api_binding.get("enabled") != "true"
        or api_binding.get("namespace") != "dev"
        or api_binding.get("expectedClusterIncarnationUid") != _uid(cluster_uid)
        or api_binding.get("expectedNamespaceUid") != _uid(namespace_uid)
        or not isinstance(protected_api_digest, str)
        or not _DIGEST.fullmatch(protected_api_digest)
        or api_binding.get("bindingDigest") != protected_api_digest
        or hashlib.sha256(_canonical(previous)).hexdigest() != protected_api_digest
    ):
        raise ValueError("Expected the exact protected fixture Account API binding")
    if set(receiver_pins) != set(_WORKLOADS) or set(leaf_spki_pins) != set(_WORKLOADS):
        raise ValueError("Account fixture requires the exact two validator pins")
    if (not isinstance(jwks_uri, str)
            or not re.fullmatch(r"https://account-service(?::[1-9][0-9]{0,4})?/\.well-known/jwks\.json", jwks_uri)
            or (urlsplit(jwks_uri).port or 443) > 65535):
        raise ValueError("Expected the pinned internal Account JWKS URL")

    current = verify_current_receivers()
    if not _matches_verified_receivers(current, receiver_pins, api_binding["namespace"], namespace_uid):
        raise ValueError("Expected current Account and Game Session deployment lineages")
    validators = []
    deployment_uids = set()
    pod_uids = set()
    pod_ips = set()
    leaf_pins = set()
    for name in _WORKLOADS:
        pin = current.pins[name]
        leaf = leaf_spki_pins[name]
        if (
            type(pin) is not ReceiverPin or pin.replicas != 1 or len(pin.pods) != 1
            or pin.pods != current.pods[name] or not _IMAGE.fullmatch(pin.image)
            or pin.selector != {"firemud.dev/workload": name}
            or not isinstance(leaf, str) or not _DIGEST.fullmatch(leaf)
        ):
            raise ValueError(f"Fixture validator {name} differs from its exact held pins")
        pod_uid, (pod_ip, _) = next(iter(pin.pods.items()))
        canonical_ip = ipaddress.IPv4Address(pod_ip)
        if (
            str(canonical_ip) != pod_ip
            or canonical_ip.is_unspecified or canonical_ip.is_loopback or canonical_ip.is_multicast
            or _uid(pin.deployment_uid) in deployment_uids or _uid(pod_uid) in pod_uids
            or pod_ip in pod_ips or leaf in leaf_pins
        ):
            raise ValueError("Fixture validators require distinct actual Deployment, Pod, IP and leaf pins")
        deployment_uids.add(pin.deployment_uid)
        pod_uids.add(pod_uid)
        pod_ips.add(pod_ip)
        leaf_pins.add(leaf)
        validators.append(_validator(name, pin, jwks_uri, pod_uid, pod_ip, leaf))
    if verify_current_receivers() != current:
        raise ValueError("Fixture validator lineage changed during inventory rendering")

    inventory = {
        "version": "account-jwt-validator-inventory-binding/v2",
        "enabled": "true",
        "configRevision": api_binding["configRevision"],
        **{key: api_binding[key] for key in _API_SCOPE},
        "apiBindingRevision": api_binding["configRevision"],
        "apiBindingDigest": protected_api_digest,
        "validators": validators,
    }
    inventory["bindingDigest"] = hashlib.sha256(_canonical(inventory)).hexdigest()
    return _canonical(inventory) + b"\n"


def _validator(name, pin, jwks_uri, pod_uid, pod_ip, leaf):
    delegation = {"tokenProfile": "game-session-account-delegation", "audience": "account-service"}
    profiles = [delegation]
    if name == "account-service":
        profiles = [
            {"tokenProfile": "control-ui", "audience": "control-ui"},
            {"tokenProfile": "player-bootstrap", "audience": "player-bootstrap"},
            delegation,
        ]
    return {
        "validatorId": name,
        "deploymentName": name,
        "deploymentUid": pin.deployment_uid,
        "selector": dict(pin.selector),
        "replicas": 1,
        "containerName": name,
        "image": pin.image,
        "jwksUri": jwks_uri,
        "maxCacheAgeSeconds": INSTALLED_VALIDATOR_CACHE_AGE_SECONDS,
        "profiles": profiles,
        "receiverServiceUri": f"spiffe://firemud/ns/dev/sa/{name}",
        "receiverPort": 6565,
        "receiverPods": [{"podUid": pod_uid, "podIp": pod_ip, "leafSpkiSha256": leaf}],
    }


def _uid(value):
    parsed = UUID(value)
    if str(parsed) != value or parsed.version not in range(1, 9):
        raise ValueError("Expected a current canonical Kubernetes UID")
    return value


def _canonical(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")
