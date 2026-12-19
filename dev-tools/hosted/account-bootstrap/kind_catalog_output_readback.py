"""Read catalog source evidence from the held fixture Game Session output mount."""

import base64
import hashlib
import json
import os
import re
import stat
import struct
from dataclasses import dataclass
from io import BytesIO
from uuid import UUID

from kind_receiver_lineage import VerifiedGameSessionPod

_SCHEMA = "firemud-run-owned-runtime-catalog-capture/v1"
_MAX_OUTPUT_BYTES = 32 * 1024 * 1024
_MAX_FRAME_BYTES = 2 * 1024 * 1024 + 4096
_DIGEST = re.compile(r"sha256:[0-9a-f]{64}")
_OWNERS = {
    "automation-scripting-service": b"A",
    "entity-management-service": b"E",
    "game-session-service": b"G",
    "social-groups-service": b"S",
    "world-management-service": b"W",
}


# The owner catalog explicitly distinguishes these retained facts from payload.
_AUTOMATION_NON_PAYLOAD = {
    "SOURCE": "SOURCE_ONLY",
    "CONTROL": "CONTROL_ONLY",
    "AUDIT": "AUDIT_ONLY",
    "PROVENANCE": "PROVENANCE_ONLY",
    "CATALOG": "CATALOG_ONLY",
}


@dataclass(frozen=True)
class CatalogOutputReadback:
    request_id: UUID
    writer: VerifiedGameSessionPod
    file_identity: tuple[int, int]
    exact_bytes: bytes
    digest: str


def read_held_catalog_output(directories, *, request_id, writer, verify_current_writer):
    """Consume the publication through the installation owner's private backing."""
    with directories.open_catalog_output() as output:
        return read_catalog_output(
            output, request_id=request_id, writer=writer,
            writer_uid=directories.catalog_writer_uid, verify_current_writer=verify_current_writer,
        )


def read_catalog_output(directory_fd, *, request_id, writer, writer_uid, verify_current_writer):
    """Return original bytes while the installer independently holds the node, mount, and writer.

    The four foreign owner frames and the local owner frame were authenticated by the
    Game Session producer. File readback binds that publication to a held installation;
    it does not supply family classifications or cleanup authority.
    """
    if not isinstance(request_id, UUID) or request_id.int == 0:
        raise ValueError("A durable nonnil catalog capture request is required")
    if (type(writer) is not VerifiedGameSessionPod or writer.namespace != "dev"
            or type(writer_uid) is not int or writer_uid <= 0 or verify_current_writer() != writer):
        raise ValueError("The exact disposable Game Session writer is not held")
    directory = os.fstat(directory_fd)
    if not stat.S_ISDIR(directory.st_mode) or stat.S_IMODE(directory.st_mode) != 0o700 or directory.st_uid != writer_uid:
        raise ValueError("Catalog output directory is not private to the held writer")
    name = "catalogs.json"
    descriptor = os.open(name, os.O_RDONLY | os.O_NOFOLLOW | os.O_CLOEXEC | os.O_NONBLOCK, dir_fd=directory_fd)
    try:
        stream = os.fdopen(descriptor, "rb")
    except BaseException:
        os.close(descriptor)
        raise
    with stream:
        before = os.fstat(stream.fileno())
        if (not stat.S_ISREG(before.st_mode) or stat.S_IMODE(before.st_mode) != 0o600
                or before.st_uid != writer_uid or before.st_nlink != 1
                or not 0 < before.st_size <= _MAX_OUTPUT_BYTES):
            raise ValueError("Catalog output is not a bounded private file from the held writer")
        exact_bytes = stream.read(before.st_size + 1)
        _validate(exact_bytes, request_id)
        current_writer = verify_current_writer()
        after = os.stat(name, dir_fd=directory_fd, follow_symlinks=False)
        if (current_writer != writer or len(exact_bytes) != before.st_size
                or _identity(before) != _identity(after)
                or _identity(after) != _identity(os.fstat(stream.fileno()))):
            raise ValueError("Catalog output or writer changed during readback")
    return CatalogOutputReadback(
        request_id, writer, (before.st_dev, before.st_ino), exact_bytes,
        "sha256:" + hashlib.sha256(exact_bytes).hexdigest(),
    )


def _identity(value):
    return value.st_dev, value.st_ino, value.st_size, value.st_mtime_ns, value.st_ctime_ns


def _unique_fields(pairs):
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError("Duplicate catalog capture field")
    return result


def captured_catalog_bindings(captured):
    """Project exact epoch, digest and required family roster from the original owner frames."""
    return _validate(captured.exact_bytes, captured.request_id, include_bindings=True)


def _blocks_s3(owner, family):
    # Neither owner catalog declares S3. Keep those source facts without
    # allowing the installation declaration to supply missing S3 authority.
    if owner in {"automation-scripting-service", "social-groups-service"}:
        return True
    state = family.get("stateClass")
    disposition = family.get("freshDisposition")
    return state in ("UNKNOWN", "UNRESOLVED") or (
        isinstance(disposition, str)
        and (disposition.startswith("BLOCKING_") or disposition.endswith("_BLOCKING"))
    )


def _catalog_family_ids(owner, catalog):
    families = catalog.get("families")
    if families is None or not isinstance(families, list):
        raise ValueError(f"Missing runtime catalog family inventory for {owner}")
    seen = set()
    identifiers = set()
    non_payload = set()
    blocking = set()
    resolved_owner_classes = {}
    for family in families:
        identifier = family.get("familyId") if isinstance(family, dict) else None
        if not isinstance(identifier, str) or not identifier or identifier in seen:
            raise ValueError(f"Invalid or duplicate runtime catalog family ID for {owner}")
        seen.add(identifier)
        # Complete capture is still retained. Only the full-owner binding
        # needs a resolved Entity classification; an installation label
        # cannot supply owner resolution for an explicitly unresolved family.
        if owner == "entity-management-service":
            state = family.get("stateClass")
            if state in {"UNRESOLVED", "CONDITIONAL_HOLDER", "CONDITIONAL_S1_S2"}:
                raise ValueError("Installed Entity catalog requires owner resolution for a FRESH family")
            if state == "NOT_PAYLOAD":
                non_payload.add(identifier)
                continue
            if state in ("S1", "S2", "S3"):
                resolved_owner_classes[identifier] = state
        if owner == "automation-scripting-service":
            state = family.get("stateClass")
            disposition = family.get("freshDisposition")
            if state == "NOT_PAYLOAD":
                role = family.get("role")
                expected = _AUTOMATION_NON_PAYLOAD.get(role) if isinstance(role, str) else None
                if expected is None or disposition != expected:
                    raise ValueError("Installed Automation catalog contains a blocking or unknown non-payload disposition")
                # Keep this fact in its exact source frame, not the replacement
                # roster. No declarative label can turn it into payload or S3.
                non_payload.add(identifier)
                blocking.add(identifier)
                continue
            if state == "S2" and disposition == "NAMESPACE_MAPPING_BLOCKING":
                resolved_owner_classes[identifier] = "S2"
        if owner == "social-groups-service" and (
            family.get("role") == "CATALOG" or family.get("freshDisposition") == "CATALOG_ONLY"
        ):
            if (family.get("role"), family.get("freshDisposition"), family.get("targetOwner")) != (
                "CATALOG", "CATALOG_ONLY", "NONE",
            ):
                raise ValueError("Installed Social catalog-only family contradicts its owner classification")
            non_payload.add(identifier)
            blocking.add(identifier)
            continue
        if owner == "social-groups-service" and family.get("freshDisposition") in (
            "GUILD_SUBJECT_TYPE_UNSUPPORTED",
            "SAGA_ADOPTER_UNRESOLVED",
        ):
            # The exact source frame remains valid evidence. It does not
            # authorize a replacement class for either unresolved family.
            raise ValueError("Installed Social catalog requires owner resolution for a FRESH family")
        if _blocks_s3(owner, family):
            blocking.add(identifier)
        # The authenticated owner catalog, not the installation's proposed
        # replacement labels, decides whether a captured source can qualify.
        if owner == "game-session-service" and (
            family.get("stateClass") != "NOT_PAYLOAD" or family.get("freshDisposition") not in {
                "SOURCE_ONLY", "CONTROL_ONLY", "AUDIT_ONLY", "PROVENANCE_ONLY", "CATALOG_ONLY",
            }
        ):
            raise ValueError("Installed Game Session catalog contains a blocking or unknown FRESH family")
        if owner == "game-session-service":
            # Retain authenticated source/control facts without projecting a payload family.
            non_payload.add(identifier)
            blocking.add(identifier)
            continue
        if owner == "world-management-service":
            # The source digest still covers every record. Private FRESH only
            # consumes the S3 payload roster from this authenticated catalog.
            classification = family.get("stateClass")
            if classification not in ("S3", "NOT_PAYLOAD"):
                raise ValueError(f"Invalid runtime catalog family class for {owner}")
            if classification == "NOT_PAYLOAD":
                non_payload.add(identifier)
                continue
        identifiers.add(identifier)
    return identifiers, non_payload, blocking, resolved_owner_classes


def _require_non_sql_qualification(owner, catalog):
    if owner not in ("game-session-service", "automation-scripting-service"):
        return
    # Both owner schemas admit only blocking non-SQL gap dispositions.
    gaps = catalog.get("nonSqlGaps")
    if not isinstance(gaps, list) or gaps:
        raise ValueError(f"Installed {owner} catalog lacks qualified non-SQL inventory")


def _validate(exact_bytes, request_id, *, include_bindings=False):
    document = json.loads(exact_bytes.decode("utf-8"), object_pairs_hook=_unique_fields)
    if (not isinstance(document, dict)
            or document.keys() != {"schema", "targetNamespace", "readRequestId", "sources"}
            or document["schema"] != _SCHEMA or document["targetNamespace"] != "dev"
            or document["readRequestId"] != str(request_id) or not isinstance(document["sources"], dict)
            or document["sources"].keys() != set(_OWNERS)):
        raise ValueError("Catalog capture does not match the exact request and source set")
    bindings = {}
    for owner, source in document["sources"].items():
        if (not isinstance(source, dict) or source.keys() != {"catalogEpoch", "catalogDigest", "exactFrame"}
                or type(source["catalogEpoch"]) is not int or not 0 < source["catalogEpoch"] < 2**63
                or not isinstance(source["catalogDigest"], str) or not _DIGEST.fullmatch(source["catalogDigest"])
                or not isinstance(source["exactFrame"], str)
                or not 0 < len(source["exactFrame"]) <= 4 * ((_MAX_FRAME_BYTES + 2) // 3)):
            raise ValueError(f"Invalid catalog source observation for {owner}")
        value = base64.b64decode(source["exactFrame"], validate=True)
        if not 0 < len(value) <= _MAX_FRAME_BYTES or base64.b64encode(value).decode("ascii") != source["exactFrame"]:
            raise ValueError(f"Invalid original catalog evidence frame for {owner}")
        catalog = _verify_frame(owner, request_id, source, value)
        if include_bindings:
            _require_non_sql_qualification(owner, catalog)
            payload, non_payload, blocking, resolved = _catalog_family_ids(owner, catalog)
            if owner == "automation-scripting-service" and any(
                family.get("stateClass") in ("UNKNOWN", "UNRESOLVED")
                or family.get("freshDisposition") == "STATE_CLASS_UNKNOWN_BLOCKING"
                for family in catalog["families"]
            ):
                raise ValueError("Installed Automation catalog requires owner resolution for a FRESH family")
            bindings[owner] = source["catalogEpoch"], source["catalogDigest"], payload, non_payload, blocking, resolved
    return bindings


def _verify_frame(owner, request_id, source, raw):
    """Cross-check the original version-one owner frame with the installer envelope."""
    tag = _OWNERS[owner]
    frame = BytesIO(raw)

    def field(maximum):
        length = frame.read(4)
        if len(length) != 4:
            raise ValueError(f"Truncated runtime catalog frame for {owner}")
        size, = struct.unpack(">I", length)
        if size > maximum or size > len(raw) - frame.tell():
            raise ValueError(f"Invalid runtime catalog frame field for {owner}")
        return frame.read(size)

    request = tag + b"CR1" + request_id.bytes + b"\x00\x00\x00\x03dev"
    if frame.read(4) != tag + b"CE1" or field(1024) != request or frame.read(16) == bytes(16):
        raise ValueError(f"Runtime catalog frame does not bind the exact {owner} request and snapshot")
    digest = field(71)
    catalog = field(_MAX_FRAME_BYTES - 4096)
    if (frame.read(1) or digest != source["catalogDigest"].encode("ascii")
            or digest != b"sha256:" + hashlib.sha256(catalog).hexdigest().encode("ascii")):
        raise ValueError(f"Runtime catalog frame digest differs for {owner}")
    document = json.loads(catalog.decode("utf-8"), object_pairs_hook=_unique_fields)
    if (not isinstance(document, dict) or document.get("owner") != owner
            or document.get("catalogEpoch") != str(source["catalogEpoch"])):
        raise ValueError(f"Runtime catalog frame owner or epoch differs for {owner}")
    return document
