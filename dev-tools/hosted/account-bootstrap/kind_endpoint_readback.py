"""Verify current internal endpoints of the isolated, fixed-Pod Kind fixture.

This is a pure readback check. The caller owns the authenticated Kubernetes reads,
the independently retained deployment pins, and the replacement-exclusion hold.
It must supply complete namespace Pod and EndpointSlice lists and recheck the
seal at acquisition, currentness, and close. No DNS resolution, credential
reads, network requests, TLS/JWKS proof or authority issuance happens here.
"""

import hashlib
import ipaddress
import json
import re
from uuid import UUID

from kind_application_manifest import INTERNAL_TCP_PORTS
from kind_coordination_tls import REDIS_PORT
from kind_receiver_lineage import VerifiedGameSessionPod

REQUIRED_PORTS = {
    "postgres": 5432,
    "redis-coord": REDIS_PORT,
    "redis-cache": 6379,
    "minio": 9000,
    "gateway": 8443,
    "game-session-service": 8444,
}
_WORKLOAD_LABEL = "firemud.dev/workload"
_SLICE_SERVICE_LABEL = "kubernetes.io/service-name"
_SLICE_MANAGER_LABEL = "endpointslice.kubernetes.io/managed-by"
_DNS = re.compile(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
_PORT_NAME = re.compile(r"tcp-[0-9]{1,5}")
_BINDING = re.compile(r"[a-z0-9](?:[a-z0-9._-]{0,126}[a-z0-9])?")
_SHA256 = re.compile(r"sha256:[0-9a-f]{64}")


def _require(condition, message):
    if not condition:
        raise ValueError(message)


def _object(value):
    _require(type(value) is dict, "expected Kubernetes or owner object")
    return value


def _array(value):
    _require(type(value) is list, "expected complete Kubernetes or owner list")
    return value


def _uid(value):
    try:
        canonical = UUID(value)
    except (ValueError, AttributeError, TypeError) as exc:
        raise ValueError("expected an independent Kubernetes object UID pin") from exc
    _require(str(canonical) == value and canonical.int != 0, "noncanonical object UID")
    return value


def _ipv4(value):
    _require(type(value) is str, "expected a pinned IPv4 address")
    ip = ipaddress.IPv4Address(value)
    _require(
        str(ip) == value and not (ip.is_unspecified or ip.is_loopback or ip.is_multicast),
        "expected a routable fixture IPv4 address",
    )
    return value


def _metadata(resource, api_version, kind, namespace=None, *, listed=False, require_current=True):
    resource = _object(resource)
    _require(
        resource.get("apiVersion", api_version if listed else None) == api_version
        and resource.get("kind", kind if listed else None) == kind,
        f"unexpected {kind} resource type",
    )
    meta = _object(resource.get("metadata"))
    _require(
        meta.get("namespace") == namespace
        and (not require_current or meta.get("deletionTimestamp") is None),
        f"{kind} namespace or lifecycle differs from the fixture",
    )
    return meta


def _complete_items(resource, api_version, kind):
    resource = _object(resource)
    _require(
        resource.get("apiVersion") == api_version and resource.get("kind") == kind,
        f"expected complete {kind} read",
    )
    meta = _object(resource.get("metadata"))
    _require(
        type(meta.get("resourceVersion")) is str
        and bool(meta["resourceVersion"])
        and not meta.get("continue")
        and meta.get("remainingItemCount", 0) == 0,
        f"{kind} read is not complete",
    )
    return _array(resource.get("items"))


def _named_ports(value, name, number):
    ports = {}
    for item in _array(value):
        item = _object(item)
        key, port = item.get(name), item.get(number)
        _require(
            type(key) is str
            and _PORT_NAME.fullmatch(key)
            and key not in ports
            and type(port) is int
            and 1 <= port <= 65535
            and item.get("protocol") == "TCP",
            "invalid, duplicate or ambiguous fixture port",
        )
        ports[key] = port
    return ports


def _pin(raw, required_ports):
    raw = _object(raw)
    _require(
        set(raw) == {"serviceUid", "clusterIp", "podUid", "podIp", "ports"},
        "endpoint pin does not match the owner contract",
    )
    _uid(raw["serviceUid"])
    _uid(raw["podUid"])
    _require(_ipv4(raw["clusterIp"]) != _ipv4(raw["podIp"]), "Service and Pod addresses alias")
    ports = _object(raw["ports"])
    _require(
        len(ports) <= 16
        and required_ports.issubset(ports.values())
        and all(
            type(port) is int and 1 <= port <= 65535 and key == f"tcp-{port}"
            for key, port in ports.items()
        ),
        "owner port pins omit a required internal TCP listener",
    )
    return raw


def _verify_service(service, namespace, name, pin):
    meta = _metadata(service, "v1", "Service", namespace)
    spec = _object(service.get("spec"))
    _require(
        meta.get("name") == name
        and meta.get("uid") == pin["serviceUid"]
        and spec.get("selector") == {_WORKLOAD_LABEL: name}
        and spec.get("type") == "ClusterIP"
        and spec.get("clusterIP") == pin["clusterIp"]
        and spec.get("clusterIPs") == [pin["clusterIp"]]
        and spec.get("ipFamilies") == ["IPv4"]
        and spec.get("publishNotReadyAddresses", False) is False
        and not spec.get("externalIPs")
        and not spec.get("externalName")
        and not spec.get("loadBalancerIP")
        and not spec.get("loadBalancerClass"),
        f"{name} Service readback differs from the owned internal endpoint",
    )
    ports = _array(spec.get("ports"))
    _require(
        _named_ports(ports, "name", "port") == pin["ports"]
        and all(item.get("targetPort") == item["name"] and not item.get("nodePort") for item in ports),
        f"{name} Service port mapping differs from the owner pins",
    )


def _verify_pod(pod, namespace, name, pin, held_receiver):
    meta = _metadata(pod, "v1", "Pod", namespace, listed=True)
    spec = _object(pod.get("spec"))
    status = _object(pod.get("status"))
    containers = _array(spec.get("containers"))
    if held_receiver is None:
        _require(
            meta.get("name") == name and not meta.get("ownerReferences") and spec.get("restartPolicy") == "Never",
            f"{name} is not the pinned ready fixed Pod",
        )
    else:
        _require(
            held_receiver.matches({"apiVersion": "v1", "kind": "Pod", **pod})
            and held_receiver.namespace == namespace
            and len(containers) == 1
            and containers[0].get("restartPolicy") == "Never",
            f"{name} is not the independently pinned held receiver",
        )
    readiness = "False" if held_receiver is not None else "True"
    _require(
        meta.get("uid") == pin["podUid"]
        and _object(meta.get("labels")).get(_WORKLOAD_LABEL) == name
        and not spec.get("hostNetwork")
        and type(spec.get("nodeName")) is str
        and bool(spec["nodeName"])
        and status.get("phase") == "Running"
        and status.get("podIP") == pin["podIp"]
        and status.get("podIPs") == [{"ip": pin["podIp"]}]
        and [item.get("status") for item in _array(status.get("conditions"))
             if item.get("type") == "Ready"] == [readiness]
        and len(containers) == 1
        and containers[0].get("name") == name
        and _named_ports(containers[0].get("ports"), "name", "containerPort") == pin["ports"],
        f"{name} is not the pinned ready fixed Pod",
    )


def _verify_endpoint_slice(resource, namespace, name, pin, node_name, pod_name, ready):
    meta = _metadata(resource, "discovery.k8s.io/v1", "EndpointSlice", namespace, listed=True)
    _uid(meta.get("uid"))
    labels = _object(meta.get("labels"))
    owners = _array(meta.get("ownerReferences"))
    _require(
        labels.get(_SLICE_SERVICE_LABEL) == name
        and labels.get(_SLICE_MANAGER_LABEL) == "endpointslice-controller.k8s.io"
        and len(owners) == 1
        and all(
            owners[0].get(key) == value
            for key, value in {
                "apiVersion": "v1", "kind": "Service", "name": name,
                "uid": pin["serviceUid"], "controller": True,
            }.items()
        )
        and resource.get("addressType") == "IPv4"
        and _named_ports(resource.get("ports"), "name", "port") == pin["ports"],
        f"{name} EndpointSlice is not controlled by the pinned Service",
    )
    endpoints = _array(resource.get("endpoints"))
    _require(len(endpoints) == 1, f"{name} requires exactly one owned endpoint")
    endpoint = _object(endpoints[0])
    ref = _object(endpoint.get("targetRef"))
    condition = _object(endpoint.get("conditions"))
    _require(
        endpoint.get("addresses") == [pin["podIp"]]
        and endpoint.get("nodeName") == node_name
        and ref.get("apiVersion", "v1") == "v1"
        and all(
            ref.get(key) == value
            for key, value in {
                "kind": "Pod", "namespace": namespace,
                "name": pod_name, "uid": pin["podUid"],
            }.items()
        )
        and condition.get("ready") is ready
        # Discovery v1 treats omitted serving as true; held proof requires
        # the controller to have explicitly reported serving=false.
        and condition.get("serving", True) is ready
        and condition.get("terminating", False) is False,
        f"{name} endpoint address, Pod ownership or readiness differs",
    )


def verify_kind_internal_endpoint_readback(
    *, namespace, namespace_uid, pins, namespace_resource, services, pod_list, endpoint_slice_list,
    held_game_session=None,
):
    """Check the complete namespace readback against separately captured owner pins.

    `services` maps the six exact names to fresh API Service reads. Both lists must
    be read from that namespace without selectors or pagination. The caller must
    ensure same protected observation/exclusion; this function only checks data.
    The known pre-OPEN Game Session receiver must be supplied from independent
    deployment lineage verification. That endpoint must still be closed to traffic.
    """
    _require(type(namespace) is str and _DNS.fullmatch(namespace), "invalid fixture namespace")
    _uid(namespace_uid)
    meta = _metadata(namespace_resource, "v1", "Namespace")
    _require(
        meta.get("name") == namespace
        and meta.get("uid") == namespace_uid
        and _object(namespace_resource.get("status")).get("phase") == "Active",
        "active namespace differs from the independently pinned installation",
    )
    _require(
        set(_object(pins)) == set(REQUIRED_PORTS) == set(_object(services)),
        "owner pins and API reads must cover exactly the required internal endpoints",
    )
    pins = {
        name: _pin(
            pins[name],
            {port, *INTERNAL_TCP_PORTS["game-session-service"]} if name == "game-session-service" else {port},
        )
        for name, port in REQUIRED_PORTS.items()
    }
    for fields in (("serviceUid", "podUid"), ("clusterIp", "podIp")):
        distinct = {pin[key] for pin in pins.values() for key in fields}
        _require(len(distinct) == 2 * len(pins), "independent endpoint identities alias")

    pods = _complete_items(pod_list, "v1", "PodList")
    slices = _complete_items(endpoint_slice_list, "discovery.k8s.io/v1", "EndpointSliceList")
    _require(
        held_game_session is None or type(held_game_session) is VerifiedGameSessionPod,
        "held Game Session requires an independently verified receiver",
    )
    result = {}
    for name, pin in pins.items():
        _verify_service(services[name], namespace, name, pin)
        held_receiver = held_game_session if name == "game-session-service" else None
        candidates = []
        for pod in pods:
            meta = _metadata(pod, "v1", "Pod", namespace, listed=True, require_current=False)
            if (
                held_receiver is not None
                and meta.get("uid") != held_receiver.uid
                and _object(pod.get("status")).get("phase") in {"Failed", "Succeeded"}
                and not any(
                    "running" in status.get("state", {})
                    for status in pod.get("status", {}).get("containerStatuses", [])
                )
            ):
                continue
            if meta.get("name") == name or _object(meta.get("labels", {})).get(_WORKLOAD_LABEL) == name:
                candidates.append(pod)
        _require(len(candidates) == 1, f"{name} selector does not select exactly one fixture Pod")
        pod = candidates[0]
        _verify_pod(pod, namespace, name, pin, held_receiver)
        matches = []
        for resource in slices:
            meta = _metadata(
                resource, "discovery.k8s.io/v1", "EndpointSlice", namespace,
                listed=True, require_current=False,
            )
            label_match = _object(meta.get("labels", {})).get(_SLICE_SERVICE_LABEL) == name
            owner_match = any(
                ref.get("kind") == "Service"
                and (ref.get("name") == name or ref.get("uid") == pin["serviceUid"])
                for ref in _array(meta.get("ownerReferences", []))
            )
            if label_match or owner_match:
                matches.append(resource)
        _require(len(matches) == 1, f"{name} has incomplete or competing EndpointSlices")
        _verify_endpoint_slice(
            matches[0], namespace, name, pin, pod["spec"]["nodeName"],
            pod["metadata"]["name"], held_receiver is None,
        )
        result[name] = {
            **pin,
            "ports": dict(pin["ports"]),
            "endpointSliceUid": matches[0]["metadata"]["uid"],
        }
        if held_receiver is not None:
            # This proves exclusion from normal Service routing, not network isolation.
            result[name]["trafficHeld"] = True
    return result


def verify_kind_off_cluster_dispositions(*, namespace_uid, installation_id, binding_names, owner, pinned_sha256, witness):
    """Check the exact independently witnessed negative off-cluster inventory.

    `binding_names` is the closed set of planned non-issuer/non-JWKS external
    bindings, including an explicitly empty plan when appropriate. The trusted
    installation owner provides the digest of the witness encoded as UTF-8
    JSON with sorted keys, unescaped Unicode and no separator whitespace. Every
    entry must explicitly be absent or blocked and have no reachable endpoint.
    Blocked remains a blocker. This is not an issuer, JWKS or external
    endpoint trust validator; positive bindings are out of scope.
    """
    _uid(namespace_uid)
    _require(
        type(owner) is str
        and bool(_BINDING.fullmatch(owner))
        and type(installation_id) is str
        and bool(_BINDING.fullmatch(installation_id))
        and type(pinned_sha256) is str
        and bool(_SHA256.fullmatch(pinned_sha256)),
        "independent external owner witness pin is required",
    )
    names = _array(binding_names)
    _require(
        all(type(name) is str and _BINDING.fullmatch(name) for name in names)
        and len(names) == len(set(names)),
        "external binding plan is not an exact set",
    )
    witness = _object(witness)
    _require(
        set(witness) == {"namespaceUid", "installationId", "owner", "bindings"}
        and witness["namespaceUid"] == namespace_uid
        and witness["installationId"] == installation_id
        and witness["owner"] == owner,
        "external witness is not for the pinned namespace and owner",
    )
    entries = _object(witness["bindings"])
    _require(set(entries) == set(names), "external witness omits an explicit disposition")
    blocked = []
    for name, entry in entries.items():
        entry = _object(entry)
        _require(
            set(entry) == {"disposition", "observedEndpoints"}
            and entry["disposition"] in ("absent", "blocked")
            and entry["observedEndpoints"] == [],
            "off-cluster endpoints require an explicit owner-witnessed absence or block",
        )
        if entry["disposition"] == "blocked":
            blocked.append(name)

    canonical = json.dumps(witness, sort_keys=True, ensure_ascii=False, separators=(",", ":"))
    _require(
        "sha256:" + hashlib.sha256(canonical.encode("utf-8")).hexdigest() == pinned_sha256,
        "off-cluster witness differs from the independently pinned receipt",
    )
    return {
        "witnessDigest": pinned_sha256,
        "blocked": sorted(blocked),
        "externalWitnessQualifies": not blocked,
    }
