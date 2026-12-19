"""Compile the held-LOGIN Kind Pod definitions without applying them."""

import base64
import hashlib
import ipaddress
import json
import re
from copy import deepcopy
from decimal import Decimal
from pathlib import PurePosixPath
from typing import TYPE_CHECKING

from kind_application_inputs import projected_file_modes, valid_kind_namespace
from kind_application_prototype import valid_image_reference
from kind_shared_backing import CATALOG_OUTPUT_CLAIM

if TYPE_CHECKING:
    from kind_receiver_lineage import VerifiedGameSessionPod


DNS_LABEL = re.compile(r"[a-z](?:[-a-z0-9]{0,61}[a-z0-9])?")
ANNOTATION_PREFIX = "firemud.dev/"
SERVICE_FIELDS = {
    "build",
    "command",
    "cpus",
    "depends_on",
    "entrypoint",
    "env_file",
    "environment",
    "healthcheck",
    "image",
    "mem_limit",
    "networks",
    "ports",
    "pull_policy",
    "restart",
    "tmpfs",
    "user",
    "volumes",
}
# Compose's normalized field census includes image defaults as null. These
# workloads instead depend on the authored overrides to start correctly.
REQUIRED_STARTUP_OVERRIDES = {
    "account-service": {"entrypoint"},
    "minio-setup": {"entrypoint"},
    "postgres": {"entrypoint", "command"},
    "pre-v1-jwt-materializer": {"entrypoint", "command"},
}
INPUT_KINDS = {"Secret", "ConfigMap", "PersistentVolumeClaim"}
VOLUME_SOURCES = {"configMap", "secret", "projected", "persistentVolumeClaim", "emptyDir"}
INITIAL_ADMISSION_CAPABILITY = "run:initial-admission-capability.json"
RECEIVER_MARKER = "game-session-receiver-address"
RECEIVER_MOUNT = "/run/firemud-kind-startup"
RECEIVER_MARKER_PRESENT = f"test -s {RECEIVER_MOUNT}/pod-ip && test -s {RECEIVER_MOUNT}/pod-uid"
RECEIVER_IP_MATCH = f'test "$(cat {RECEIVER_MOUNT}/pod-ip)" = "$FIREMUD_KIND_POD_IP"'
RECEIVER_UID_MATCH = f'test "$(cat {RECEIVER_MOUNT}/pod-uid)" = "$FIREMUD_KIND_POD_UID"'
RUNTIME_CATALOG_PROFILE = "run-owned-kind-runtime-catalog"
RUNTIME_CATALOG_JVM_OPTIONS = {"JDK_JAVA_OPTIONS", "JAVA_TOOL_OPTIONS", "_JAVA_OPTIONS"}
# These files are projected from the existing per-run, per-workload mount.
_CATALOG_TLS_BUNDLE = "firemud-grpc"
_CATALOG_TLS_CA = "/app/certs/ca.crt"
_CATALOG_TLS_CERT = "/app/certs/client.crt"
_CATALOG_TLS_KEY = "/app/certs/client.key"
RUNTIME_CATALOG_READERS = {
    "automation-scripting-service",
    "entity-management-service",
    "social-groups-service",
    "world-management-service",
}
RECEIVER_ENTRYPOINT = f"""attempt=0
while [ "$attempt" -lt 240 ]; do
  if {RECEIVER_MARKER_PRESENT} &&
    {RECEIVER_IP_MATCH} &&
    {RECEIVER_UID_MATCH}; then
    exec /usr/local/bin/start-service.sh
  fi
  attempt=$((attempt + 1))
  sleep 1
done
exit 1"""
RECEIVER_COMMAND = ["/bin/sh", "-ec", RECEIVER_ENTRYPOINT.replace("$", "$$")]
RECEIVER_IDENTITY_ENV = [
    {
        "name": variable,
        "valueFrom": {"fieldRef": {"apiVersion": "v1", "fieldPath": field}},
    }
    for variable, field in (("FIREMUD_KIND_POD_IP", "status.podIP"), ("FIREMUD_KIND_POD_UID", "metadata.uid"))
]
# These references bind a file rather than the directory prepared by the input compiler.
FILE_REFERENCES = {
    "repo:config/redis/redis-cache.conf",
    "repo:config/redis/redis.conf",
    "repo:dev-tools/smoke/pre-v1-account-entrypoint.sh",
    "repo:dev-tools/smoke/pre-v1-jwt-materializer-standin.py",
    "repo:dev-tools/smoke/pre-v1-kube-api-standin.py",
    "repo:docker/postgres-data-layout-entrypoint.sh",
    "run:certificates/workloads/game-session-service/client.crt",
    "run:certificates/workloads/world-management-service/client.crt",
    INITIAL_ADMISSION_CAPABILITY,
    "run:signer/account-jwt-api/validator-inventory.json",
}
GAME_DESIGN_TLS_REFERENCE = "run:certificates/workloads/game-design-service"
GAME_DESIGN_TLS_FILES = ("ca.crt", "client.crt", "client.key")
# The Compose default network exposes these listeners to peers without publishing them.
INTERNAL_TCP_PORTS = {
    "account-service": [6565],
    "automation-scripting-service": [6565],
    "entity-management-service": [6565],
    "game-design-service": [6565],
    "game-logic-service": [6565],
    "game-session-service": [6565],
    "gateway": [8443],
    "logging-admin-service": [6565],
    "pre-v1-kube-api": [6443],
    "social-groups-service": [6565],
    "world-management-service": [6565],
}


def volume_name(reference: str) -> str:
    return "input-" + hashlib.sha256(reference.encode()).hexdigest()[:20]


def build_kind_manifest(
    namespace: str,
    rendered: dict,
    mapping: dict,
    inputs: dict,
    *,
    repo_root: str,
    run_root: str,
    enable_runtime_catalog_reads: bool = False,
) -> list[dict]:
    """Return namespaced inputs, cluster-internal Services, and one fixed Pod per workload.

    The owner must act on the firemud.dev annotations before scheduling any Pod.
    This function does not establish a build receipt, runtime readiness, or installation authority.
    """
    roots = {"repo": _pinned_bind_root(repo_root), "run": _pinned_bind_root(run_root)}
    workloads = mapping["workloads"]
    services = rendered["services"]
    if not valid_kind_namespace(namespace):
        raise ValueError("the Kind namespace must be a DNS label")
    if enable_runtime_catalog_reads and namespace != "dev":
        raise ValueError("Runtime catalog readers require the exact disposable dev namespace")
    if len(workloads) != 21 or any(
        keys != workloads.keys()
        for keys in (services.keys(), inputs["environment"].keys(), inputs["podVolumes"].keys())
    ):
        raise ValueError("normalized services, mapping, and resolved inputs must cover the exact 21 workloads")
    if (
        {key for key in rendered if not (isinstance(key, str) and key.startswith("x-"))}
        - {"name", "services", "networks", "volumes"}
        or set(rendered.get("networks", {})) != {"default"}
        or mapping["networks"] != ["default"]
        or sorted(rendered.get("volumes", {})) != sorted(mapping["namedVolumeSources"])
    ):
        raise ValueError("normalized Compose resource inventory differs from the mapping")
    resources = {}
    for resource in inputs["resources"]:
        kind = resource["kind"]
        metadata = resource["metadata"]
        identity = kind, metadata["name"]
        if (
            kind not in INPUT_KINDS
            or resource["apiVersion"] != "v1"
            or metadata.get("namespace") != namespace
            or identity in resources
        ):
            raise ValueError("expected unique namespaced Secret, ConfigMap or PVC inputs")
        resources[identity] = deepcopy(resource)

    manifest = list(resources.values())
    pods = []
    for name, plan in sorted(workloads.items()):
        service = services[name]
        authored_fields = set(plan["composeConfigFields"])
        allowed_fields = authored_fields | ({"environment"} if "env_file" in authored_fields else set())
        if not DNS_LABEL.fullmatch(name) or set(service) - SERVICE_FIELDS or set(service) - allowed_fields:
            raise ValueError(f"{name} has unsupported normalized service fields")
        required = authored_fields - {"env_file", "command", "entrypoint"}
        if not required <= service.keys():
            raise ValueError(f"{name} is missing mapped Compose fields")
        if (
            plan["kind"] != "Pod"
            or plan["restartPolicy"] != "Never"
            or plan["automountServiceAccountToken"] is not False
            or plan["controller"] is not None
            or plan["dockerAccess"] is not False
            or not valid_image_reference(plan["image"])
        ):
            raise ValueError(f"{name} requires a fixed Pod and digest-pinned image")
        metadata = {"name": name, "namespace": namespace, "labels": {"firemud.dev/workload": name}}
        metadata["annotations"] = _owner_annotations(name, service, services)
        environment = service.get("environment", {})
        staged_receiver = name == "game-session-service" and ANNOTATION_PREFIX + "compose-fixed-ip" in metadata["annotations"]
        if staged_receiver and any(entry["name"] in environment for entry in RECEIVER_IDENTITY_ENV):
            raise ValueError("Game Session environment must not define reserved Pod identity variables")
        secret = resources.get(("Secret", inputs["environment"][name]))
        if not set(plan["environmentKeys"]) <= environment.keys() or (
            bool(environment) != (secret is not None)
            or (secret is None and inputs["environment"][name] is not None)
            or (secret is not None and not _matches_environment(secret, environment))
        ):
            raise ValueError(f"{name} requires an immutable environment input")
        if name in RUNTIME_CATALOG_READERS | {"game-session-service"}:
            _reject_authored_catalog_activation(name, environment)
        volumes, mounts = _pod_mounts(
            name, service, plan, mapping["volumes"], inputs["podVolumes"][name], roots, resources
        )
        if any(volume.get("persistentVolumeClaim", {}).get("claimName") == CATALOG_OUTPUT_CLAIM for volume in volumes):
            raise ValueError("Only the exact staged Game Session deployment can mount catalog output")
        container = {
            "name": name,
            "image": plan["image"],
            "imagePullPolicy": "Never",
            "securityContext": {"allowPrivilegeEscalation": False},
        }
        for compose_key, kube_key in (("entrypoint", "command"), ("command", "args")):
            value = service.get(compose_key)
            required_override = compose_key in REQUIRED_STARTUP_OVERRIDES.get(name, ())
            if value is None and not required_override:
                continue
            if (
                not isinstance(value, list)
                or not value
                or any(not isinstance(arg, str) for arg in value)
                or (required_override and not value[0].strip())
            ):
                raise ValueError(f"{name} requires normalized nonempty argv for {compose_key}")
            # Kubernetes expands $(VAR) and pairs of dollar signs in argv.
            container[kube_key] = [arg.replace("$", "$$") for arg in value]
        if "user" in service:
            user = re.fullmatch(r"(\d+)(?::(\d+))?", str(service["user"]))
            if not user:
                raise ValueError(f"{name} requires numeric Compose user and group")
            container["securityContext"]["runAsUser"] = int(user[1])
            if user[2] is not None:
                container["securityContext"]["runAsGroup"] = int(user[2])
        limits = _limits(service)
        if limits:
            container["resources"] = {"limits": limits}
        if secret is not None:
            container["envFrom"] = [{"secretRef": {"name": secret["metadata"]["name"]}}]
        if enable_runtime_catalog_reads and name in RUNTIME_CATALOG_READERS:
            _configure_runtime_catalog_reader(container, name, secret)
        if mounts:
            container["volumeMounts"] = mounts
        readiness = _readiness(service.get("healthcheck", {}))
        if readiness is not None:
            container["readinessProbe"] = readiness

        pod_spec = {
            "restartPolicy": "Never",
            "automountServiceAccountToken": False,
            "enableServiceLinks": False,
            "containers": [container],
        }
        if volumes:
            pod_spec["volumes"] = volumes
        if staged_receiver:
            if ("ConfigMap", RECEIVER_MARKER) in resources:
                raise ValueError("Staged receiver marker is reserved for the run owner")
            _stage_receiver_address(pod_spec, container)
            metadata["annotations"][ANNOTATION_PREFIX + "receiver-address-marker"] = RECEIVER_MARKER
        ports = _ports(name, service)
        if ports:
            container["ports"] = [
                {"name": f"{protocol.lower()}-{port}", "containerPort": port, "protocol": protocol}
                for port, protocol in ports
            ]
            manifest.append(
                {
                    "apiVersion": "v1",
                    "kind": "Service",
                    "metadata": {"name": name, "namespace": namespace},
                    "spec": {
                        "type": "ClusterIP",
                        "selector": metadata["labels"],
                        "ports": [
                            {
                                "name": item["name"],
                                "port": item["containerPort"],
                                "targetPort": item["name"],
                                "protocol": item["protocol"],
                            }
                            for item in container["ports"]
                        ],
                    },
                }
            )
        pods.append({"apiVersion": "v1", "kind": "Pod", "metadata": metadata, "spec": pod_spec})
    return manifest + pods


def _reject_authored_catalog_activation(name: str, environment: dict) -> None:
    def uses_catalog_settings(path, value):
        pending = [(path, value)]
        while pending:
            path, value = pending.pop()
            normalized = re.sub(r"[_.\[\]-]", "", path).upper()
            if normalized == "FIREMUDSMOKEKINDRUNTIMECATALOGENABLED" or (
                name == "game-session-service" and normalized in {
                    "FIREMUDSMOKEKINDRUNTIMECATALOGCAPTUREENABLED",
                    "FIREMUDSMOKEKINDRUNTIMECATALOGCAPTUREREQUESTID",
                }
            ):
                return True
            if normalized.startswith("SPRINGPROFILES") and isinstance(value, str):
                if RUNTIME_CATALOG_PROFILE in {profile.strip() for profile in value.split(",")}:
                    return True
            elif isinstance(value, dict):
                pending.extend((f"{path}.{key}", item) for key, item in value.items())
            elif isinstance(value, list):
                pending.extend((path, item) for item in value)
        return False

    for key, value in environment.items():
        if key in RUNTIME_CATALOG_JVM_OPTIONS:
            raise ValueError(f"{name} runtime catalog activation must come from the explicit fixture opt-in")
        if re.sub(r"[_.-]", "", key).upper() == "SPRINGAPPLICATIONJSON":
            try:
                value = json.loads(value)
            except (TypeError, ValueError, RecursionError):
                raise ValueError(f"{name} requires a valid Spring application input") from None
            key = ""
        if uses_catalog_settings(key, value):
            raise ValueError(f"{name} runtime catalog activation must come from the explicit fixture opt-in")


def incompatible_fixture_spring_profile(key: str, value: str, *, installed_signer: bool = False) -> bool:
    """Accept only the fixture's existing profile selectors, without rewriting them."""
    if installed_signer and key == "SPRING_PROFILES_ACTIVE" and value == "installed-play-kind":
        return False
    if key in RUNTIME_CATALOG_JVM_OPTIONS:
        return True
    normalized = re.sub(r"[_.\[\]-]", "", key).upper()
    if normalized == "SPRINGAPPLICATIONJSON" or normalized.startswith(
        ("SPRINGPROFILESINCLUDE", "SPRINGPROFILESGROUP")
    ):
        return True
    if re.fullmatch(r"SPRINGPROFILES(?:ACTIVE|DEFAULT)[0-9]*", normalized):
        return any(profile.strip() not in {"local-fixture", "default"} for profile in value.split(","))
    return False


def fixture_profile_selector(key: str, profile: str) -> str | None:
    """Recognize the fixture's supported Spring Boot property spellings."""
    if key == f"spring.profiles.{profile}":
        return ""
    # Preserve Boot's property element boundaries; compressed tokens are not aliases.
    env = f"SPRING_PROFILES_{profile.upper()}"
    if re.fullmatch(env, key, re.IGNORECASE | re.ASCII):
        return ""
    match = re.fullmatch(env + r"_([0-9]+)_?", key, re.IGNORECASE | re.ASCII)
    if not match:
        match = re.fullmatch(r"spring\.profiles\." + profile + r"\[([0-9]+)\]", key)
    return match.group(1) if match else None


def preserve_local_fixture_default(projected):
    """Whether adding a fixture include would otherwise hide the authored default."""
    # An included profile is active in Spring Boot, so it makes Spring stop
    # using its defaults. Retain the explicitly selected local fixture only
    # when no authored active-profile selector was present.
    selectors = [(fixture_profile_selector(key, "default"), value) for key, value in projected.items()]
    scalar = [value for index, value in selectors if index == ""]
    indexed = [(index, value) for index, value in selectors if index not in (None, "")]
    if len(scalar) > 1 or (scalar and indexed):
        raise ValueError("Multiple fixture default-profile selectors")
    defaults = []
    if scalar:
        defaults = [profile.strip() for profile in scalar[0].split(",")]
    elif indexed:
        values = dict(indexed)
        if len(values) != len(indexed) or set(values) != {str(index) for index in range(len(indexed))}:
            raise ValueError("Fixture default-profile indexes must be contiguous and unique")
        defaults = [value.strip() for value in values.values()]
    return "local-fixture" in defaults and not any(
        fixture_profile_selector(key, "active") is not None for key in projected
    )


def _configure_runtime_catalog_reader(container, name, secret):
    projected = {} if secret is None else (
        {key: base64.b64decode(value, validate=True).decode("utf-8") for key, value in secret.get("data", {}).items()}
        | secret.get("stringData", {})
    )
    fixed_inputs = {
        "FIREMUDAUTHGRPCINTERCEPTORENABLED": "true",
        "GRPCSERVERTLSENABLED": "true",
        "SPRINGGRPCSERVERSSLENABLED": "true",
        "SPRINGGRPCSERVERSSLSECURE": "true",
        "SPRINGGRPCSERVERSSLBUNDLE": _CATALOG_TLS_BUNDLE,
        "FIREMUDGRPCWORKLOADNAMESPACE": "dev",
        "FIREMUDGRPCCACERTPATH": _CATALOG_TLS_CA,
        "FIREMUDGRPCCERTCHAINPATH": _CATALOG_TLS_CERT,
        "FIREMUDGRPCPRIVATEKEYPATH": _CATALOG_TLS_KEY,
    }
    client_auth_inputs = {"GRPCSERVERCLIENTAUTH", "SPRINGGRPCSERVERSSLCLIENTAUTH"}
    fixed_inputs.update(dict.fromkeys(client_auth_inputs, "REQUIRE"))
    bundle_input_prefixes = ("SPRINGSSLBUNDLEPEMFIREMUDGRPC", "SPRINGSSLBUNDLEJKSFIREMUDGRPC")
    observed = set()
    for key, value in projected.items():
        normalized = re.sub(r"[_.\[\]-]", "", key).upper()
        comparable = value.upper() if normalized in client_auth_inputs and isinstance(value, str) else value
        if (
            incompatible_fixture_spring_profile(key, value)
            or normalized == "FIREMUDSMOKEKINDRUNTIMECATALOGENABLED"
            or normalized.startswith(bundle_input_prefixes)
            or (normalized.startswith("SPRINGGRPCSERVERSSL") and normalized not in fixed_inputs)
            or (normalized in fixed_inputs and (normalized in observed or comparable != fixed_inputs[normalized]))
        ):
            raise ValueError(f"{name} runtime catalog settings collide with a declared input")
        observed.add(normalized)
    profiles = [RUNTIME_CATALOG_PROFILE]
    if preserve_local_fixture_default(projected):
        profiles.append("local-fixture")
    settings = {
        "spring": {
            "profiles": {"include": profiles},
            "grpc": {"server": {"ssl": {
                "enabled": True, "secure": True, "bundle": _CATALOG_TLS_BUNDLE, "client-auth": "REQUIRE",
            }}},
            "ssl": {"bundle": {"pem": {_CATALOG_TLS_BUNDLE: {
                "keystore": {"certificate": f"file:{_CATALOG_TLS_CERT}", "private-key": f"file:{_CATALOG_TLS_KEY}"},
                "truststore": {"certificate": f"file:{_CATALOG_TLS_CA}"},
            }}}},
        },
        "firemud": {
            "auth": {"grpc": {"interceptor-enabled": True}},
            "grpc": {"workload-namespace": "dev"},
            "smoke": {"kind-runtime-catalog": {"enabled": True}},
        },
    }
    container["env"] = [{"name": "SPRING_APPLICATION_JSON", "value": json.dumps(settings, sort_keys=True)}]


def _matches_environment(secret, environment):
    data = secret.get("data", {})
    strings = secret.get("stringData", {})
    if (
        secret.get("immutable") is not True
        or secret.get("type", "Opaque") != "Opaque"
        or not isinstance(data, dict)
        or not isinstance(strings, dict)
        or data.keys() & strings.keys()
    ):
        return False
    try:
        decoded = {key: base64.b64decode(value, validate=True).decode("utf-8") for key, value in data.items()}
    except (ValueError, TypeError):
        return False
    return decoded | strings == environment


def _stage_receiver_address(pod_spec, container):
    # The marker is the only optional input. The application starts only after
    # the run owner has observed and bound this same Pod's address.
    if "command" in container or "args" in container:
        raise ValueError("Game Session address staging requires its source-built default entrypoint")
    container["command"] = RECEIVER_COMMAND.copy()
    container["env"] = deepcopy(RECEIVER_IDENTITY_ENV)
    container.setdefault("volumeMounts", []).append(
        {"name": RECEIVER_MARKER, "mountPath": RECEIVER_MOUNT, "readOnly": True}
    )
    pod_spec.setdefault("volumes", []).append(
        {"name": RECEIVER_MARKER, "configMap": {"name": RECEIVER_MARKER, "optional": True}}
    )


def receiver_address_marker(
    namespace: str,
    pod: dict,
    expected_uid: str,
    validator_ip: str,
    *,
    verified_receiver: "VerifiedGameSessionPod | None" = None,
) -> dict:
    """Build the startup marker after the owner pins the signer fixture to the observed receiver."""
    metadata = pod["metadata"]
    ip = str(ipaddress.IPv4Address(validator_ip))
    if verified_receiver is None:
        owns_pod = metadata.get("name") == "game-session-service" and not metadata.get("ownerReferences")
    else:
        from kind_receiver_lineage import VerifiedGameSessionPod

        owns_pod = isinstance(verified_receiver, VerifiedGameSessionPod) and verified_receiver.matches(pod)
    if (
        not valid_kind_namespace(namespace)
        or metadata.get("namespace") != namespace
        or not owns_pod
        or metadata.get("deletionTimestamp")
        or not expected_uid
        or metadata.get("uid") != expected_uid
        or pod["status"].get("podIP") != ip
    ):
        raise ValueError("Signer fixture address does not match the owned Game Session Pod")
    return {
        "apiVersion": "v1",
        "kind": "ConfigMap",
        "metadata": {"name": RECEIVER_MARKER, "namespace": namespace},
        "immutable": True,
        "data": {"pod-ip": ip, "pod-uid": expected_uid},
    }


def _owner_annotations(name, service, services):
    networks = service.get("networks")
    if not isinstance(networks, dict) or set(networks) != {"default"}:
        raise ValueError(f"{name} requires the Compose default network")
    default = networks["default"] or {}
    if set(default) - {"aliases", "ipv4_address"} or set(default.get("aliases", [])) - {name}:
        raise ValueError(f"{name} has unsupported default network options")
    annotations = {
        ANNOTATION_PREFIX + "image-intake": "Owner must verify the build and load the exact digest into Kind.",
    }
    dependencies = service.get("depends_on", {})
    conditions = {}
    for dependency, options in dependencies.items():
        if (
            dependency not in services
            or set(options) - {"condition", "required", "restart"}
            or options.get("required", True) is not True
            or options.get("restart", False) is not False
            or options.get("condition") not in {"service_started", "service_healthy", "service_completed_successfully"}
        ):
            raise ValueError(f"{name} has an unsupported Compose startup dependency")
        conditions[dependency] = options["condition"]
    if conditions:
        annotations[ANNOTATION_PREFIX + "compose-start-dependencies"] = json.dumps(conditions, sort_keys=True)
    if "ipv4_address" in default:
        annotations[ANNOTATION_PREFIX + "compose-fixed-ip"] = default["ipv4_address"]
        annotations[ANNOTATION_PREFIX + "network-custody"] = (
            "Owner must bind validator identity inputs to the actual Kind network before scheduling."
        )
    if "build" in service:
        annotations[ANNOTATION_PREFIX + "compose-build"] = "Requires an independently verified local build receipt."
    if "ports" in service:
        annotations[ANNOTATION_PREFIX + "compose-published-ports"] = (
            "ClusterIP only; owner arranges any external access."
        )
    if "restart" in service:
        annotations[ANNOTATION_PREFIX + "compose-restart"] = service["restart"]
    if "healthcheck" in service:
        annotations[ANNOTATION_PREFIX + "compose-health"] = (
            "Readiness observation only; no restart or startup ordering."
        )
    if name == "pre-v1-jwt-materializer":
        annotations[ANNOTATION_PREFIX + "runtime-dependencies"] = (
            "The authored command installs Python packages; owner must qualify dependency availability."
        )
    return annotations


def _pod_mounts(name, service, plan, references, declared_volumes, roots, resources):
    by_name = {}
    for volume in declared_volumes:
        sources = set(volume) - {"name"}
        if len(sources) != 1 or not sources <= VOLUME_SOURCES or volume["name"] in by_name:
            raise ValueError(f"{name} requires unique isolated volume declarations")
        projected = volume.get("projected", {}).get("sources", [])
        if any(set(source) not in ({"secret"}, {"configMap"}) for source in projected):
            raise ValueError(f"{name} requires projected Secret or ConfigMap inputs")
        by_name[volume["name"]] = volume
    compose_mounts = service.get("volumes", [])
    by_target = {mount["target"]: mount for mount in compose_mounts}
    mounts = []
    reserved_targets = {"/var/run/docker.sock", "/run/docker.sock", "/var/run/secrets/kubernetes.io/serviceaccount"}
    for mount in plan["mounts"]:
        reference = mount["volumeRef"]
        target = mount["target"]
        source = references[reference]
        rendered = by_target.get(target)
        if (
            rendered is None
            or rendered["type"] != source["sourceKind"]
            or rendered.get("read_only", False) != mount["readOnly"]
            or not _matches_mount_source(rendered["source"], source, roots)
            or not PurePosixPath(target).is_absolute()
            or ".." in PurePosixPath(target).parts
            or any(target == path or target.startswith(path + "/") for path in reserved_targets)
        ):
            raise ValueError(f"{name} has a mismatched or unsupported Compose mount")
        if (
            set(rendered) - {"type", "source", "target", "read_only", "bind", "volume"}
            or set(rendered.get("bind", {})) - {"create_host_path"}
            or rendered.get("volume")
        ):
            raise ValueError(f"{name} has unsupported Compose mount options")
        identifier = volume_name(reference)
        volume = by_name.get(identifier)
        if volume is None:
            raise ValueError(f"{name} is missing a resolved volume")
        entry = {"name": identifier, "mountPath": target, "readOnly": mount["readOnly"]}
        if name == "game-design-service" and reference == GAME_DESIGN_TLS_REFERENCE:
            # The source owner opens its pinned CA without following symlinks. A
            # directory-mounted Kubernetes projection publishes symbolic links.
            if target != "/app/certs" or not entry["readOnly"]:
                raise ValueError("Game Design requires its exact read-only TLS directory")
            modes = _require_projected_mtls_readability(name, volume, service.get("user"), resources)
            if modes is None:
                raise ValueError(f"{name} requires a read-only projected TLS file")
            for filename in GAME_DESIGN_TLS_FILES:
                mode = modes[filename]
                if not mode & 0o400 or mode & 0o222:
                    raise ValueError(
                        f"{name} requires a read-only projected TLS file; "
                        "set the projection defaultMode or item mode to 0444"
                    )
                mounts.append({**entry, "mountPath": f"{target}/{filename}", "subPath": filename})
            continue
        if reference == INITIAL_ADMISSION_CAPABILITY and not mount["readOnly"]:
            raise ValueError(f"{name} requires a read-only initial-admission capability mount")
        if reference in FILE_REFERENCES:
            entry["subPath"] = _projected_file(name, reference, volume)
        elif target == "/app/certs" and reference == f"run:certificates/workloads/{name}":
            _require_projected_mtls_readability(name, volume, service.get("user"), resources)
        mounts.append(entry)
    if (
        len(compose_mounts) != len(plan["mounts"])
        or by_target.keys() != {mount["target"] for mount in plan["mounts"]}
        or len({mount["mountPath"] for mount in mounts}) != len(mounts)
        or set(by_name) != {m["name"] for m in mounts}
    ):
        raise ValueError(f"{name} requires exact mapped and resolved mount coverage")
    volumes = deepcopy(declared_volumes)
    if service.get("tmpfs"):
        if name != "pre-v1-jwt-materializer" or service["tmpfs"] != ["/tmp"] or "/tmp" in by_target:
            raise ValueError(f"{name} has unsupported Compose tmpfs options")
        volumes.append({"name": "compose-tmp", "emptyDir": {"medium": "Memory"}})
        mounts.append({"name": "compose-tmp", "mountPath": "/tmp"})
    return volumes, mounts


def _pinned_bind_root(value):
    root = PurePosixPath(value)
    if root.anchor != "/" or len(root.parts) < 2 or ".." in root.parts or str(root) != value:
        raise ValueError("bind roots must be explicit canonical absolute paths")
    return root


def _matches_mount_source(rendered, source, roots):
    if source["sourceKind"] == "volume":
        return rendered == source["source"]
    origin, _, relative = source["source"].partition(":")
    suffix = PurePosixPath(relative)
    root = roots.get(origin)
    return (
        root is not None
        and not suffix.is_absolute()
        and bool(suffix.parts)
        and ".." not in suffix.parts
        and str(suffix) == relative
        and rendered == str(root / suffix)
    )


def _require_projected_mtls_readability(name, volume, compose_user, resources):
    if not volume.keys() & {"projected", "secret", "configMap"}:
        # This check qualifies only root-owned Kubernetes projections.
        return
    user = re.fullmatch(r"(\d+)(?::(\d+))?", str(compose_user))
    if user and int(user[1]) == 0:
        read_bit = 0o400
    elif user and user[2] is not None and int(user[2]) == 0:
        read_bit = 0o040
    else:
        # Image-default users and supplementary groups are not attested by the
        # manifest. Do not rely on owner or group permissions for those readers.
        read_bit = 0o004
    modes = projected_file_modes(volume, resources)
    if any(not modes.get(path, 0) & read_bit for path in ("client.crt", "client.key", "ca.crt")):
        raise ValueError(f"{name} requires readable projected mTLS files for the configured user")
    return modes


def _projected_file(name, reference, volume):
    if "projected" in volume:
        projection = volume["projected"]
        sources = [next(iter(source.values())) for source in projection["sources"]]
    else:
        projection = volume.get("secret", volume.get("configMap", {}))
        sources = [projection]
    entries = [item for source in sources for item in source.get("items", [])]
    if len(entries) != 1 or any(not source.get("items") for source in sources):
        raise ValueError(f"{name} requires one explicit projected file item for its file mount")
    entry = entries[0]
    mode = entry.get("mode", projection.get("defaultMode", 0o644))
    # Match the native isolated fixture (0444), for both existing
    # ConfigMap and Secret projections. No fsGroup is assumed here;
    # image-default firemud is not the owner of the projected file.
    if reference == INITIAL_ADMISSION_CAPABILITY and (type(mode) is not int or mode != 0o444):
        raise ValueError(f"{name} requires a projected initial-admission capability file with mode 0444")
    if reference in (
        "run:certificates/workloads/game-session-service/client.crt",
        "run:certificates/workloads/world-management-service/client.crt",
    ) and (type(mode) is not int or not (mode & 0o004)):
        raise ValueError(f"{name} requires a readable projected client certificate: {reference}")
    if reference == "repo:docker/postgres-data-layout-entrypoint.sh" and not (mode & 0o001):
        raise ValueError("postgres requires an executable projected entrypoint")
    return entry["path"]


def _limits(service):
    limits = {}
    if "cpus" in service:
        cpu = Decimal(str(service["cpus"])) * 1000
        if not cpu.is_finite() or cpu <= 0 or cpu != cpu.to_integral_value():
            raise ValueError("Compose CPU limit must be positive with millicore precision")
        limits["cpu"] = f"{int(cpu)}m"
    if "mem_limit" in service:
        memory = re.fullmatch(r"(\d+)([bkmg]?)", str(service["mem_limit"]), re.IGNORECASE)
        if memory is None or int(memory[1]) <= 0:
            raise ValueError("Compose memory limit must be a positive byte quantity")
        unit = {"": "", "b": "", "k": "Ki", "m": "Mi", "g": "Gi"}[memory[2].lower()]
        limits["memory"] = f"{memory[1]}{unit}"
    return limits


def _readiness(health):
    test = health.get("test", [])
    if not health or health.get("disable") is True or test == ["NONE"]:
        return None
    if set(health) - {"test", "interval", "timeout", "retries", "start_period", "start_interval", "disable"}:
        raise ValueError("unsupported Compose healthcheck fields")
    if not isinstance(test, list) or not test or any(not isinstance(arg, str) for arg in test):
        raise ValueError("expected normalized Compose healthcheck argv")
    if test[0] == "CMD" and len(test) > 1 and test[1]:
        command = test[1:]
    elif test[0] == "CMD-SHELL" and len(test) == 2 and test[1].strip():
        command = ["/bin/sh", "-c", test[1]]
    else:
        raise ValueError("unsupported Compose healthcheck command")
    if "start_interval" in health:
        raise ValueError("fast startup healthcheck interval requires owner scheduling")
    retries = health.get("retries", 3)
    if type(retries) is not int or retries < 1:
        raise ValueError("Compose healthcheck retries must be a positive integer")
    return {
        "exec": {"command": [arg.replace("$", "$$") for arg in command]},
        "initialDelaySeconds": _whole_seconds(health.get("start_period", "0s")),
        "periodSeconds": _whole_seconds(health.get("interval", "30s"), minimum=1),
        "timeoutSeconds": _whole_seconds(health.get("timeout", "30s"), minimum=1),
        "failureThreshold": retries,
    }


def _whole_seconds(duration, minimum=0):
    parts = re.fullmatch(r"(?:(\d+)h)?(?:(\d+)m)?(?:(\d+)s)?", duration)
    if not parts or not duration:
        raise ValueError("Compose healthcheck durations require whole-second precision")
    hours, minutes, seconds = (int(value or "0") for value in parts.groups())
    total = 3600 * hours + 60 * minutes + seconds
    if total < minimum:
        raise ValueError("Compose healthcheck duration is too short")
    return total


def _ports(name, service):
    ports = {(port, "TCP") for port in INTERNAL_TCP_PORTS.get(name, [])}
    for item in service.get("ports", []):
        target, protocol = item["target"], item.get("protocol", "tcp").upper()
        if (
            set(item) - {"target", "published", "host_ip", "protocol", "mode", "name", "app_protocol"}
            or item.get("mode", "ingress") != "ingress"
            or type(target) is not int
            or not 1 <= target <= 65535
            or protocol not in {"TCP", "UDP", "SCTP"}
        ):
            raise ValueError(f"{name} has an unsupported published Compose port")
        ports.add((target, protocol))
    return sorted(ports)
