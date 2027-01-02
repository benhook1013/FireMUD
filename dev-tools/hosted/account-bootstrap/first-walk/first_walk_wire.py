"""Closed byte formats the install tool exchanges: canonical JSON, length frames and protobuf fields."""

import hashlib
import json
import re
from uuid import UUID

import first_walk_layout as layout
from kind_native_backing import require

_SHA = re.compile(r"sha256:[0-9a-f]{64}")
_SLUG = re.compile(r"[a-z0-9]+(?:-[a-z0-9]+)*")


def canonical(document):
    """RFC 8785 for the ASCII keys, text and integers used here."""
    raw = json.dumps(document, ensure_ascii=True, separators=(",", ":"), sort_keys=True).encode("ascii")
    require(b"\\u" not in raw and b"\x7f" not in raw, "Only printable ASCII values are canonical here")
    return raw


def digest(raw):
    return "sha256:" + hashlib.sha256(raw).hexdigest()


def frame(*values):
    encoded = (value if isinstance(value, bytes) else value.encode("utf-8") for value in values)
    return b"".join(len(value).to_bytes(4, "big") + value for value in encoded)


def unframe(raw, count):
    values, position = [], 0
    while position < len(raw):
        size = int.from_bytes(raw[position:position + 4], "big")
        position += 4
        require(position <= len(raw) and size <= len(raw) - position, "Truncated owner receipt")
        values.append(raw[position:position + size])
        position += size
    require(len(values) == count, "The owner receipt has another shape")
    return values


def exact_uuid(value):
    try:
        parsed = UUID(value)
    except (AttributeError, TypeError, ValueError):
        raise RuntimeError("An exact owner UUID is required") from None
    require(parsed.int != 0 and str(parsed) == value, "An exact owner UUID is required")
    return value


def _sha(value):
    require(_SHA.fullmatch(value) is not None, "An exact owner digest is required")
    return value


def _positive(value):
    require(re.fullmatch(r"[1-9][0-9]{0,18}", value) and int(value) < 2**63, "An exact owner row is required")
    return int(value)


def successor_request(installed, journal):
    """Keep the installation's creator, source and tenant. Only the order and Version change."""
    first = decode_initial_draft_receipt(installed)
    fields = unframe(unframe(installed, 26)[1], 25)
    return frame("dev-revised-draft-creation-request/v1", journal.operation("draft-operator"),
                 journal.operation("draft-target"), *fields[3:20], "World update", *fields[21:], first["versionId"])


def decode_initial_draft_receipt(raw, *, successor=None):
    """The committed receipt of Game Design's initial Draft, checked against its own request copy."""
    parts = unframe(raw, 26)
    if successor is not None:
        require(parts[1] == successor, "The Draft answered a different update")
    request = [value.decode("utf-8") for value in unframe(parts[1], 25 if successor is None else 26)]
    target = [value.decode("utf-8") for value in parts[2:12]]
    source = [value.decode("utf-8") for value in parts[12:]]
    require(
        parts[0] == b"dev-initial-draft-creation-receipt/v2"
        and (request[0] == "dev-initial-draft-creation-request/v2" if successor is None
             else request[0] == "dev-revised-draft-creation-request/v1" and target[1] != request[25])
        and request[3] == request[10] == source[1] == layout.NAMESPACE
        and request[4] == request[11]
        and request[7] == request[13]
        and target[0] == request[14] == source[5]
        and target[4] == request[15] == source[9]
        and target[5] == request[16] == source[10]
        and target[6] == request[17] == source[11] == "NEW_GAME_ROW"
        and source[2] == request[21]
        and source[6:9] == request[22:25],
        "The initial Draft receipt does not match its own request",
    )
    require(_SLUG.fullmatch(source[6]) and _SLUG.fullmatch(source[7]), "Canonical slugs are required")
    return {
        "tenantId": exact_uuid(target[0]),
        "versionId": exact_uuid(target[1]),
        "gameDesignVersionRowId": _positive(target[2]),
        "creatorAccountId": exact_uuid(request[6]),
        "tenantCreationRequestId": exact_uuid(request[4]),
        "tenantCreationRequestDigest": _sha(request[7]),
        "tenantSlug": source[6],
        "worldSlug": source[7],
        "sourceOperationId": exact_uuid(source[3]),
        "sourceEvidenceDigest": _sha(source[12]),
        "worldIntakeRequestId": exact_uuid(source[13]),
        "initialReceiptDigest": digest(raw),
    }


def target_descriptor(initial, *, cluster_uid, namespace_uid):
    """The immutable target.json that World mounts."""
    return canonical({
        "schema": "firemud-first-walk-authored-target/v2",
        "namespace": layout.NAMESPACE,
        "clusterUid": exact_uuid(cluster_uid),
        "namespaceUid": exact_uuid(namespace_uid),
        "generation": layout.GENERATION,
        "realmSlug": layout.REALM_SLUG,
        **{name: initial[name] for name in (
            "tenantId", "versionId", "gameDesignVersionRowId", "tenantSlug", "worldSlug",
            "sourceOperationId", "sourceEvidenceDigest", "initialReceiptDigest",
        )},
    })


def launch_request(operation_id, initial, published):
    """OrdinaryFirstWalkLaunchRequest.canonicalBytes()."""
    require(operation_id not in {
        initial["sourceOperationId"], initial["worldIntakeRequestId"], initial["tenantCreationRequestId"],
    }, "The launch needs its own operation ID")
    raw = frame(
        "ordinary-first-walk-launch-request/v1", layout.NAMESPACE, exact_uuid(operation_id), initial["tenantId"],
        initial["creatorAccountId"], initial["versionId"], str(_positive(str(published["templateId"]))),
        initial["sourceOperationId"], initial["worldIntakeRequestId"], initial["tenantCreationRequestId"],
        initial["tenantCreationRequestDigest"], initial["worldSlug"], layout.REALM_SLUG,
        published["publishWorkflowId"], _sha(published["releaseDigest"]),
    )
    require(len(raw) <= 4096, "The launch request is too large")
    return raw


def _varint(number):
    require(type(number) is int and 0 <= number < 2**63, "Invalid protobuf integer")
    out = bytearray()
    while number > 127:
        out.append(number & 127 | 128)
        number >>= 7
    return bytes((*out, number))


def message(*fields):
    """Encode (number, value) pairs in order. A false, zero or empty value is still written."""
    out = b""
    for number, value in fields:
        if isinstance(value, int):
            out += _varint(number << 3) + _varint(int(value))
        else:
            raw = value.encode("utf-8") if isinstance(value, str) else value
            out += _varint(number << 3 | 2) + _varint(len(raw)) + raw
    return out


def fields(raw, schema):
    """Decode one closed message. ``schema`` maps number to (name, int | str | bytes | nested schema)."""
    position, result = 0, {}

    def varint():
        nonlocal position
        number = shift = 0
        while True:
            require(position < len(raw) and shift < 63, "Truncated owner reply")
            byte = raw[position]
            position += 1
            number |= (byte & 127) << shift
            shift += 7
            if byte < 128:
                return number

    while position < len(raw):
        tag = varint()
        require(tag >> 3 in schema, "Unknown field in an owner reply")
        name, kind = schema[tag >> 3]
        require(name not in result, "Repeated field in an owner reply")
        if tag & 7 == 0:
            require(kind is int, "Wrong field type in an owner reply")
            result[name] = varint()
            continue
        require(tag & 7 == 2, "Wrong field type in an owner reply")
        size = varint()
        require(size <= len(raw) - position, "Truncated owner reply")
        value = raw[position:position + size]
        position += size
        if kind is int:
            # A packed list of exactly one number, as proto3 writes a repeated integer.
            require(value and all(byte > 127 for byte in value[:-1]) and value[-1] < 128 and len(value) < 10,
                    "Wrong field type in an owner reply")
            result[name] = sum((byte & 127) << 7 * index for index, byte in enumerate(value))
        elif isinstance(kind, dict):
            result[name] = fields(value, kind)
        else:
            result[name] = value.decode("utf-8") if kind is str else value
    return result
