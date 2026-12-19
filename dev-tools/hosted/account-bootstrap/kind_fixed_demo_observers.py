"""Replace the fixed Demo Automation and Social writers with catalog-only processes."""

import json
import re
from collections.abc import Mapping
from dataclasses import dataclass, field
from hashlib import sha256
from uuid import UUID

_OBSERVERS = {
    "automation-scripting-service": ("automationscripting", "Automation"),
    "social-groups-service": ("socialgroups", "Social"),
}
_ENTITY = {"entity-management-service": ("entitymanagement", "Entity")}
_ROOT = "/run/firemud-fixed-demo"
_PRIVATE_FILES = ("ca.crt", "client.crt", "client.key", "password")


@dataclass(frozen=True)
class FixedDemoObserverInput:
    binding: bytes
    private_files: Mapping[str, str] = field(repr=False)


def stage_fixed_demo_observers(
    pods: dict,
    services: dict,
    observers: Mapping[str, FixedDemoObserverInput],
    node: str,
    request: UUID | None,
    *,
    include_entity: bool = False,
) -> tuple[dict, ...]:
    workloads = {**_OBSERVERS, **_ENTITY} if include_entity else _OBSERVERS
    if set(observers) != workloads.keys() or not isinstance(request, UUID) or request.int == 0:
        if include_entity:
            raise ValueError("Fixed Demo first OPEN requires all three observers and one nonnil request")
        raise ValueError("Fixed Demo catalog staging requires both observers and one nonnil request")
    sources = []
    run = None
    for name in workloads:
        source = observers[name]
        if type(source) is not FixedDemoObserverInput or type(source.binding) is not bytes:
            raise ValueError("Expected an immutable fixed Demo owner binding")
        run = _observer_binding_run(source.binding, name, request, run)
        if source.private_files.keys() != set(_PRIVATE_FILES) or any(
            not isinstance(value, str) or not value for value in source.private_files.values()
        ):
            raise ValueError("Fixed Demo requires the exact database and mTLS inputs")
        # FixedDemoCatalogObserver reads the original ASCII bytes without trimming.
        if not re.fullmatch(r"[a-zA-Z0-9_-]{32,128}", source.private_files["password"]):
            raise ValueError("Fixed Demo database password does not match the observer startup grammar")
        sources.append((name, source))
    inputs = []
    for name, source in sources:
        package, service = workloads[name]
        pod = pods[name]
        if pod["metadata"]["namespace"] != "dev":
            raise ValueError("Fixed Demo observers require the isolated dev namespace")
        container, = pod["spec"]["containers"]
        ports = [port for port in container.get("ports", []) if (port["containerPort"], port["protocol"]) == (6565, "TCP")]
        if len(ports) != 1:
            raise ValueError("Fixed Demo observers require the exact existing catalog listener port")
        endpoint = services[name]["spec"]
        endpoint["ports"] = [port for port in endpoint["ports"] if port["targetPort"] == ports[0]["name"]]
        if len(endpoint["ports"]) != 1:
            raise ValueError("Fixed Demo observers require the existing catalog service endpoint")
        identity = f"{name}-fixed-demo"
        metadata = {"name": identity, "namespace": "dev"}
        inputs.extend((
            {"apiVersion": "v1", "kind": "ConfigMap", "metadata": metadata, "immutable": True,
             "data": {"installation.json": source.binding.decode("utf-8")}},
            {"apiVersion": "v1", "kind": "Secret", "metadata": metadata, "immutable": True,
             "stringData": dict(source.private_files)},
        ))
        entrypoint = f"net.firedevops.firemud.{package}.runtimecatalog.InstalledFixedDemo{service}Observer"
        environment = {
            "FIREMUD_SMOKE_FIXED_DEMO_OBSERVER_ENABLED": "true",
            "FIREMUD_SMOKE_FIXED_DEMO_OBSERVER_BINDING_SHA256": "sha256:" + sha256(source.binding).hexdigest(),
            "FIREMUD_SMOKE_RUN_ID": run,
            "FIREMUD_GRPC_WORKLOAD_NAMESPACE": "dev",
            "FIREMUD_GRPC_CERT_CHAIN_PATH": f"{_ROOT}/client.crt",
            "FIREMUD_GRPC_PRIVATE_KEY_PATH": f"{_ROOT}/client.key",
            "FIREMUD_GRPC_CA_CERT_PATH": f"{_ROOT}/ca.crt",
        }
        pod["spec"] = {
            "nodeName": node, "restartPolicy": "Never", "automountServiceAccountToken": False,
            "enableServiceLinks": False, "securityContext": {"fsGroup": 10001},
            "containers": [{
                "name": name, "image": container["image"], "imagePullPolicy": "Never",
                "command": ["java", "-Djava.io.tmpdir=/tmp", "-Dloader.main=" + entrypoint,
                            "-cp", "/app/app.jar", "org.springframework.boot.loader.launch.PropertiesLauncher"],
                "env": [{"name": key, "value": value} for key, value in environment.items()],
                "ports": ports,
                "readinessProbe": {"tcpSocket": {"port": 6565}, "periodSeconds": 2},
                "resources": {"requests": {"memory": "96Mi", "cpu": "50m"},
                              "limits": {"memory": "384Mi", "cpu": "500m"}},
                "securityContext": {
                    "runAsUser": 10001, "runAsGroup": 10001, "runAsNonRoot": True,
                    "readOnlyRootFilesystem": True, "allowPrivilegeEscalation": False,
                    "capabilities": {"drop": ["ALL"]},
                },
                "volumeMounts": [
                    _file_mount("configuration", "installation.json"),
                    *(_file_mount("private-inputs", filename) for filename in _PRIVATE_FILES),
                    {"name": "temporary", "mountPath": "/tmp"},
                ],
            }],
            "volumes": [
                {"name": "configuration", "configMap": {"name": identity, "defaultMode": 0o444}},
                {"name": "private-inputs", "secret": {"secretName": identity, "defaultMode": 0o440}},
                {"name": "temporary", "emptyDir": {"medium": "Memory", "sizeLimit": "32Mi"}},
            ],
        }
    return tuple(inputs)



_BINDING_FIELDS = {
    "schema", "runId", "workload", "namespace", "catalogRequestId", "database",
    "databaseId", "sqlSchema", "schemaId", "schemaOwnerId", "login", "loginId", "relationIds",
}


def _observer_binding_run(raw, name, request, run):
    def refuse():
        return ValueError("Fixed Demo catalog binding does not match the installation")

    def unique(pairs):
        fields = dict(pairs)
        if len(fields) != len(pairs):
            raise refuse()
        return fields

    def identifier(value):
        return isinstance(value, str) and re.fullmatch(r"[a-z][a-z0-9_]{0,62}", value)

    def oid(value):
        return type(value) is int and 1 <= value <= 0xffffffff

    if not 0 < len(raw) <= 8192:
        raise refuse()
    try:
        binding = json.loads(raw.decode("utf-8"), object_pairs_hook=unique)
    except (UnicodeDecodeError, ValueError, RecursionError):
        raise refuse() from None
    if (
        not isinstance(binding, dict)
        or binding.keys() != _BINDING_FIELDS
        or binding["schema"] != "firemud-fixed-demo-catalog-observer/v1"
        or binding["workload"] != name
        or binding["namespace"] != "dev"
        or binding["catalogRequestId"] != str(request)
        or not isinstance(binding["runId"], str)
        or not re.fullmatch(r"[a-z0-9][a-z0-9-]{0,127}", binding["runId"])
        or (run is not None and binding["runId"] != run)
        or not all(identifier(binding[key]) for key in ("database", "sqlSchema", "login"))
        or not all(oid(binding[key]) for key in ("databaseId", "schemaId", "schemaOwnerId", "loginId"))
        or not isinstance(binding["relationIds"], dict)
        or not 0 < len(binding["relationIds"]) <= 64
        or not all(identifier(key) and oid(value) for key, value in binding["relationIds"].items())
    ):
        raise refuse()
    return binding["runId"]


def _file_mount(volume: str, filename: str) -> dict:
    return {"name": volume, "mountPath": f"{_ROOT}/{filename}", "readOnly": True, "subPath": filename}
