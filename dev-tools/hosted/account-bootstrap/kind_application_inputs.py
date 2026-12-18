"""Resolve caller-supplied inputs for a disposable, single-node Kind run."""

import base64
import binascii
import hashlib
import json
import re
from copy import deepcopy

_DNS_LABEL = re.compile(r"[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")
_DATA_KEY = re.compile(r"[-._a-zA-Z0-9]+")
_ENV_KEY = re.compile(r"[-._a-zA-Z][-._a-zA-Z0-9]*")
_ACCESS_MODES = {"ReadWriteOnce", "ReadWriteMany", "ReadOnlyMany", "ReadWriteOncePod"}
_PROJECTED_KINDS = {"configMap": "ConfigMap", "secret": "Secret"}
_MAX_PROJECTED_PAYLOAD_BYTES = 1024 * 1024
# Conservative execve per-string limit for Linux with 4 KiB pages (32 pages).
# It includes NAME, the separator, and the terminating NUL.
_MAX_PROCESS_ENV_ENTRY_BYTES = 128 * 1024
# The pinned kubelet's AtomicWriter joins each relative file path to
# an absolute directory under its default root. Deduct 512 bytes from the
# Linux path budget for the root, Pod UID, volume plugin/name, timestamp
# directory, separators and terminator. This fixture does not qualify
# deployments with a custom kubelet root.
_MAX_PROJECTED_COMPONENT_BYTES = 255
_MAX_PROJECTED_PATH_BYTES = 4096 - 512
_MAX_STORAGE_BYTES = (1 << 63) - 1
_NANOS_PER_BYTE = 10**9
_STORAGE_DECIMAL_POWERS = {"": 0, "n": -9, "u": -6, "m": -3, "k": 3, "M": 6, "G": 9, "T": 12, "P": 15, "E": 18}
_STORAGE_BINARY_POWERS = {suffix + "i": 10 * power for power, suffix in enumerate("KMGTPE", start=1)}


def decode_interpolated_compose_json(serialized):
    """Decode the escaping added by Compose v2 interpolated config JSON output.

    This is the serialization boundary only. Apply it once to stdout from
    `compose config --format json`, not to already-effective values or to a
    render using --no-interpolate. Callers still normalize paths and volume
    bindings separately.
    """
    if not isinstance(serialized, str) or re.search(r"(?<!\$)(?:\$\$)*\$(?!\$)", serialized):
        raise ValueError("Expected dollar-escaped Compose config JSON")
    try:
        rendered = json.loads(serialized.replace("$$", "$"))
    except (TypeError, ValueError):
        raise ValueError("Expected dollar-escaped Compose config JSON") from None
    if not isinstance(rendered, dict):
        raise TypeError("Expected a Compose config JSON object")
    return rendered


def _resource_name(value):
    return isinstance(value, str) and len(value) <= 253 and all(_DNS_LABEL.fullmatch(part) for part in value.split("."))


def valid_kind_namespace(value):
    return isinstance(value, str) and _DNS_LABEL.fullmatch(value) is not None


def valid_kind_node_name(value):
    """The exact single DNS label used by both local backing renderers."""
    return type(value) is str and _DNS_LABEL.fullmatch(value) is not None


def _valid_data_key(key):
    return (
        isinstance(key, str)
        and len(key) <= 253
        and bool(_DATA_KEY.fullmatch(key))
        and key != "."
        and not key.startswith("..")
    )


def _decode_data(data, encoded=False):
    if not isinstance(data, dict) or any(
        not _valid_data_key(key) or not isinstance(value, str) for key, value in data.items()
    ):
        raise ValueError("Invalid immutable resource data")
    try:
        return {
            key: base64.b64decode(value, validate=True) if encoded else value.encode("utf-8")
            for key, value in data.items()
        }
    except (ValueError, binascii.Error):
        raise ValueError("Invalid immutable resource encoding") from None


def _require_payload_size(groups, label):
    # Kubernetes bounds raw value bytes, not keys, field names or base64 overhead.
    if sum(len(value) for group in groups for value in group.values()) > _MAX_PROJECTED_PAYLOAD_BYTES:
        raise ValueError(f"{label} payload exceeds 1 MiB")


def _index_resources(namespace, resources):
    indexed = {}
    for resource in resources:
        if not isinstance(resource, dict):
            raise TypeError("Input resources must be typed objects")
        kind = resource.get("kind")
        metadata = resource.get("metadata")
        if (
            not isinstance(kind, str)
            or resource.get("apiVersion") != "v1"
            or not isinstance(metadata, dict)
            or metadata.keys() != {"name", "namespace"}
            or metadata["namespace"] != namespace
            or not _resource_name(metadata["name"])
        ):
            raise ValueError("Input resources require named v1 resources in the exact local namespace")
        identity = (kind, metadata["name"])
        if identity in indexed:
            raise ValueError("Duplicate input resource identity")
        if kind in _PROJECTED_KINDS.values():
            secondary = "binaryData" if kind == "ConfigMap" else "stringData"
            allowed = {"apiVersion", "kind", "metadata", "immutable", "data", secondary}
            if kind == "Secret":
                allowed.add("type")
            if resource.keys() - allowed or resource.get("immutable") is not True:
                raise ValueError("Projected resources must be immutable and contain only payload data")
            if kind == "Secret" and resource.get("type", "Opaque") != "Opaque":
                raise ValueError("Only opaque input Secrets are supported")
            data = resource.get("data", {})
            extra = resource.get(secondary, {})
            decoded_data = _decode_data(data, encoded=kind == "Secret")
            decoded_extra = _decode_data(extra, encoded=kind == "ConfigMap")
            # Keep the fixture's existing unambiguous key contract; disjoint
            # Secret keys are the effective API payload after stringData merge.
            if data.keys() & extra.keys():
                raise ValueError("Duplicate immutable resource data key")
            _require_payload_size((decoded_data, decoded_extra), f"{kind} {metadata['name']}")
            if kind == "Secret":
                # Match the API readback shape without mutating caller inputs.
                resource = {key: value for key, value in resource.items() if key not in {"data", "stringData"}}
                resource["type"] = "Opaque"
                payload = {
                    key: base64.b64encode(value).decode("ascii")
                    for key, value in (decoded_data | decoded_extra).items()
                }
                if payload:
                    resource["data"] = payload
            else:
                # Keep API readback's canonical binary representation and omit empty maps.
                resource = {key: value for key, value in resource.items() if key not in {"data", "binaryData"}}
                if data:
                    resource["data"] = data
                if decoded_extra:
                    resource["binaryData"] = {
                        key: base64.b64encode(value).decode("ascii") for key, value in decoded_extra.items()
                    }
        elif kind == "PersistentVolumeClaim":
            if resource.keys() != {"apiVersion", "kind", "metadata", "spec"}:
                raise ValueError("Storage claims require an explicit local spec")
            _validate_claim(resource["spec"])
        else:
            raise ValueError("Unsupported local input resource kind")
        indexed[identity] = resource
    return indexed


def _validate_claim(spec):
    required = {"storageClassName", "accessModes", "resources"}
    if (
        not isinstance(spec, dict)
        or required - spec.keys()
        or spec.keys() - required - {"volumeName", "volumeMode"}
        or not _resource_name(spec["storageClassName"])
        or ("volumeName" in spec and not _resource_name(spec["volumeName"]))
        or spec.get("volumeMode", "Filesystem") != "Filesystem"
    ):
        raise ValueError("Input claims require an explicit local filesystem storage class")
    modes = spec["accessModes"]
    if (
        not isinstance(modes, list)
        or not modes
        or any(not isinstance(mode, str) or mode not in _ACCESS_MODES for mode in modes)
    ):
        raise ValueError("Input claims require explicit access modes")
    if "ReadWriteOncePod" in modes and len(modes) != 1:
        raise ValueError("Pod-exclusive claim access must be specified alone")
    requests = spec["resources"]
    if not isinstance(requests, dict) or requests.keys() != {"requests"}:
        raise ValueError("Input claims require a storage request")
    storage = requests["requests"]
    if not isinstance(storage, dict) or storage.keys() != {"storage"} or not _quantity(storage["storage"]):
        raise ValueError("Input claims require a positive storage request")


def _quantity(value):
    if type(value) is int:
        return 0 < value <= _MAX_STORAGE_BYTES
    if not isinstance(value, str):
        return False
    match = re.fullmatch(
        r"([0-9]+(?:\.[0-9]*)?|\.[0-9]+)(?:[eE]([+-]?[0-9]+)|([numkMGTPE]|[KMGTPE]i))?", value
    )
    if not match:
        return False

    exponent, suffix = match[2], match[3] or ""
    decimal_power = _STORAGE_DECIMAL_POWERS.get(suffix, 0)
    binary_power = _STORAGE_BINARY_POWERS.get(suffix, 0)
    if exponent is not None:
        # Keep explicit exponents in the ordinary storage range, before any
        # conversion or exponentiation of caller-controlled numbers.
        digits = exponent.lstrip("+-").lstrip("0")
        if len(digits) > 2:
            return False
        decimal_power = int(digits or "0") * (-1 if exponent.startswith("-") else 1)
        if not -9 <= decimal_power <= 18:
            return False

    whole, _, fraction = match[1].partition(".")
    mantissa = (whole + fraction).lstrip("0")
    significant = mantissa.rstrip("0")
    if not significant:
        return False
    nano_power = decimal_power + 9 - len(fraction) + len(mantissa) - len(significant)
    # More than 28 decimal digits of nanobytes exceeds the byte limit. A
    # normalized mantissa cannot gain more factors of ten than the binary
    # suffix's power of two. These checks also bound all integer operations.
    if len(significant) + nano_power > 28 or nano_power < -binary_power:
        return False
    nanos = int(significant) << binary_power
    if nano_power < 0:
        nanos, remainder = divmod(nanos, 10 ** (-nano_power))
        if remainder:
            return False
    else:
        nanos *= 10**nano_power
    return 0 < nanos <= _MAX_STORAGE_BYTES * _NANOS_PER_BYTE


def _projected_path_within_writer_limits(path):
    try:
        encoded = path.encode("utf-8")
    except UnicodeEncodeError:
        return False
    return len(encoded) <= _MAX_PROJECTED_PATH_BYTES and all(
        len(part) <= _MAX_PROJECTED_COMPONENT_BYTES for part in encoded.split(b"/")
    )


def _validate_mode(mode):
    if type(mode) is not int or not 0 <= mode <= 0o777:
        raise ValueError("Invalid projected volume file mode")


def _selected_paths(kind, source, indexed, *, projected):
    name_field = "secretName" if kind == "secret" and not projected else "name"
    allowed = {name_field, "items", "optional"}
    if not projected:
        allowed.add("defaultMode")
    if not isinstance(source, dict) or source.keys() - allowed or source.get("optional", False) is not False:
        raise ValueError("Input volumes require an explicit, non-optional immutable reference")
    name = source.get(name_field)
    resource = indexed.get((_PROJECTED_KINDS[kind], name)) if _resource_name(name) else None
    if resource is None:
        raise ValueError("Input volume is missing its named immutable resource")
    if "defaultMode" in source:
        _validate_mode(source["defaultMode"])
    keys = (
        resource.get("data", {}).keys() | resource.get("binaryData", {}).keys() | resource.get("stringData", {}).keys()
    )
    if "items" not in source or source["items"] == []:
        return sorted(keys)
    items = source["items"]
    if not isinstance(items, list):
        raise TypeError("Invalid immutable volume item selection")
    paths = []
    for item in items:
        if (
            not isinstance(item, dict)
            or {"key", "path"} - item.keys()
            or item.keys() - {"key", "path", "mode"}
            or not isinstance(item["key"], str)
            or item["key"] not in keys
        ):
            raise ValueError("Input volume item requires an existing immutable data key")
        path = item["path"]
        if (
            not isinstance(path, str)
            or not path
            or any(part in {"", ".", ".."} or part.startswith("..") for part in path.split("/"))
            or "\0" in path
            or "\\" in path
            or not _projected_path_within_writer_limits(path)
        ):
            raise ValueError("Input volume item requires a confined relative file path")
        if "mode" in item:
            _validate_mode(item["mode"])
        paths.append(path)
    return paths



def projected_file_modes(volume, indexed):
    """Resolve names and effective modes using only the retained key inventory."""
    if "projected" in volume:
        projection = volume["projected"]
        sources = [next(iter(entry.items())) for entry in projection["sources"]]
        projected = True
    else:
        kind = "secret" if "secret" in volume else "configMap"
        projection = volume[kind]
        sources = [(kind, projection)]
        projected = False
    default_mode = projection.get("defaultMode", 0o644)
    _validate_mode(default_mode)
    modes = {}
    for kind, source in sources:
        paths = _selected_paths(kind, source, indexed, projected=projected)
        items = {item["path"]: item for item in source.get("items", [])}
        for path in paths:
            if path in modes:
                raise ValueError("Projected file paths must be unique")
            modes[path] = items.get(path, {}).get("mode", default_mode)
    return modes

def _has_projected_file_ancestor(paths):
    for path in paths:
        ancestor, _, _ = path.rpartition("/")
        while ancestor:
            if ancestor in paths:
                return True
            ancestor, _, _ = ancestor.rpartition("/")
    return False


def _validate_volume(kind, source, volume, indexed, used_claims):
    writers, readers = set(volume["writers"]), set(volume["readers"])
    shared = len(writers | readers) > 1
    if volume["kind"] == "ProjectedInput":
        if writers:
            raise ValueError("An immutable input cannot back a writable mount")
        if kind in _PROJECTED_KINDS:
            paths = _selected_paths(kind, source, indexed, projected=False)
        elif kind == "projected" and not source.keys() - {"sources", "defaultMode"}:
            projections = source.get("sources")
            if not isinstance(projections, list) or not projections:
                raise ValueError("A projected input requires named immutable sources")
            if "defaultMode" in source:
                _validate_mode(source["defaultMode"])
            paths = []
            for entry in projections:
                if not isinstance(entry, dict) or len(entry) != 1 or entry.keys() - _PROJECTED_KINDS.keys():
                    raise ValueError("Only named ConfigMap and Secret projections are supported")
                projection_kind, projection_source = next(iter(entry.items()))
                paths.extend(_selected_paths(projection_kind, projection_source, indexed, projected=True))
        else:
            raise ValueError("A projected input requires a named immutable resource")
        unique_paths = set(paths)
        if not paths or len(paths) != len(unique_paths) or _has_projected_file_ancestor(unique_paths):
            raise ValueError("Projected volume must resolve to non-conflicting files")
        return

    if volume["kind"] != "IsolatedRunStorage":
        raise ValueError("Unsupported mapped volume kind")
    if kind == "emptyDir" and not shared:
        if source.keys() - {"medium", "sizeLimit"} or source.get("medium", "") not in ("", "Memory"):
            raise ValueError("Unsupported isolated emptyDir backing")
        if "sizeLimit" in source and not _quantity(source["sizeLimit"]):
            raise ValueError("Invalid emptyDir size limit")
        return
    if kind != "persistentVolumeClaim" or source.keys() - {"claimName", "readOnly"}:
        raise ValueError("Run storage requires an isolated claim or a provably unshared emptyDir")
    name = source.get("claimName")
    claim = indexed.get(("PersistentVolumeClaim", name)) if _resource_name(name) else None
    if claim is None:
        raise ValueError("Run storage is missing its supplied local claim")
    modes = set(claim["spec"]["accessModes"])
    read_only = source.get("readOnly", False)
    if (
        type(read_only) is not bool
        or (writers and read_only)
        or (writers and not (modes - {"ReadOnlyMany"}))
        or (shared and modes == {"ReadWriteOncePod"})
    ):
        raise ValueError("Storage claim access modes do not support the mapped mounts")
    backing = ("volume", claim["spec"]["volumeName"]) if "volumeName" in claim["spec"] else ("claim", name)
    if backing in used_claims:
        raise ValueError("Distinct run storage references require distinct backing")
    used_claims.add(backing)


def resolve_kind_inputs(namespace, rendered, mapping, volume_bindings, *, resources=()):
    """Materialize effective Compose environment and explicit local volume bindings.

    The caller supplies normalized Compose with env files expanded, typed
    payloads, and local storage. Claim sharing assumes one Kind worker node.
    The run owner establishes storage-class and pre-bound volume custody.
    """
    if not valid_kind_namespace(namespace):
        raise ValueError("Input namespace must be a Kubernetes DNS label")
    services = rendered.get("services")
    workloads = mapping["workloads"]
    volumes = mapping["volumes"]
    if not isinstance(services, dict) or services.keys() != workloads.keys():
        raise ValueError("Effective Compose services and mapped workloads must have identical keys")
    if volume_bindings.keys() != volumes.keys():
        raise ValueError("Explicit volume bindings must cover every mapped reference exactly")

    indexed = _index_resources(namespace, resources)
    participants = {ref: (set(), set()) for ref in volumes}
    pod_refs = {}
    environment = {}
    effective_resources = list(indexed.values())
    for name, workload in sorted(workloads.items()):
        service = services[name]
        values = service.get("environment", {}) if isinstance(service, dict) else None
        if not isinstance(values, dict) or set(workload["environmentKeys"]) - values.keys():
            raise ValueError(f"Missing normalized environment for {name}")
        if any(
            not _valid_data_key(key) or not _ENV_KEY.fullmatch(key) or not isinstance(value, str) or "\0" in value
            for key, value in values.items()
        ):
            raise ValueError(f"Invalid normalized environment for {name}")
        secret_name = None
        if values:
            secret_name = "env-" + hashlib.sha256(name.encode("utf-8")).hexdigest()[:20]
            if ("Secret", secret_name) in indexed:
                raise ValueError("Generated environment Secret conflicts with a supplied resource")
            try:
                decoded = {key: values[key].encode("utf-8") for key in sorted(values)}
            except UnicodeEncodeError:
                raise ValueError(f"Invalid normalized environment encoding for {name}") from None
            if any(len(key.encode("ascii")) + len(value) + 2 > _MAX_PROCESS_ENV_ENTRY_BYTES
                   for key, value in decoded.items()):
                raise ValueError(f"Normalized environment entry for {name} exceeds 128 KiB")
            _require_payload_size((decoded,), f"Generated environment Secret for {name}")
            data = {key: base64.b64encode(value).decode("ascii") for key, value in decoded.items()}
            effective_resources.append(
                {
                    "apiVersion": "v1",
                    "kind": "Secret",
                    "metadata": {"name": secret_name, "namespace": namespace},
                    "immutable": True,
                    "type": "Opaque",
                    "data": data,
                }
            )
        environment[name] = secret_name
        refs = []
        for mount in workload["mounts"]:
            ref = mount["volumeRef"]
            read_only = mount["readOnly"]
            if ref not in participants or type(read_only) is not bool:
                raise ValueError(f"Invalid mapped mount for {name}")
            participants[ref][0 if read_only else 1].add(name)
            refs.append(ref)
        pod_refs[name] = dict.fromkeys(refs)

    used_claims = set()
    for ref, volume in volumes.items():
        if participants[ref] != (set(volume["readers"]), set(volume["writers"])) or not any(participants[ref]):
            raise ValueError("Mapped mount participants do not match declared volume usage")
        binding = volume_bindings[ref]
        if not isinstance(binding, dict) or len(binding) != 1:
            raise ValueError("Volume binding must contain exactly one supported source")
        kind, source = next(iter(binding.items()))
        if kind not in {"configMap", "secret", "projected", "persistentVolumeClaim", "emptyDir"} or not isinstance(
            source, dict
        ):
            raise ValueError("Unsupported local volume source")
        try:
            _validate_volume(kind, source, volume, indexed, used_claims)
        except (TypeError, ValueError) as error:
            raise ValueError(f"Invalid binding for {ref}. {error}") from None
    pod_volumes = {
        name: [
            {"name": "input-" + hashlib.sha256(ref.encode("utf-8")).hexdigest()[:20], **volume_bindings[ref]}
            for ref in refs
        ]
        for name, refs in pod_refs.items()
    }
    return deepcopy({"resources": effective_resources, "environment": environment, "podVolumes": pod_volumes})
