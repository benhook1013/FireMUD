"""Verify one source-built OCI image archive before the disposable Kind import."""

import hashlib
import json
import os
import re
import stat
import tarfile
from dataclasses import dataclass
from pathlib import Path

_DIGEST = re.compile(r"sha256:[0-9a-f]{64}")
_TAGGED_REFERENCE = re.compile(
    r"(?P<repository>[a-z0-9][a-z0-9._:/-]*[a-z0-9]|[a-z0-9]):"
    r"(?P<tag>[A-Za-z0-9_][A-Za-z0-9_.-]{0,127})"
)
_BLOB = re.compile(r"blobs/sha256/[0-9a-f]{64}")
_INDEX = "application/vnd.oci.image.index.v1+json"
_MANIFEST = "application/vnd.oci.image.manifest.v1+json"
_CONFIG = "application/vnd.oci.image.config.v1+json"
_LAYER_TYPES = {
    "application/vnd.oci.image.layer.v1.tar",
    "application/vnd.oci.image.layer.v1.tar+gzip",
    "application/vnd.oci.image.layer.v1.tar+zstd",
}
_PLATFORM = ("linux", "amd64")
_INDEX_FIELDS = ("schemaVersion", "mediaType", "artifactType", "manifests", "subject", "annotations")
_MANIFEST_FIELDS = ("schemaVersion", "mediaType", "artifactType", "config", "layers", "subject", "annotations")
_DESCRIPTOR_FIELDS = ("mediaType", "digest", "size", "urls", "annotations", "data", "platform", "artifactType")
_PLATFORM_FIELDS = ("architecture", "os", "os.version", "os.features", "variant")
_MAX_JSON = 4 * 1024 * 1024
_MAX_MEMBERS = 4096
_MAX_ARCHIVE = 16 * 1024**3
_CHUNK_SIZE = 1024 * 1024


class _OciTarInfo(tarfile.TarInfo):
    """Use only fixed headers in the outer OCI archive, not in its layer blobs."""

    def _proc_member(self, archive):
        # tarfile invokes this hook after decoding one fixed-size header and
        # before dispatching to readers that buffer extension payloads.
        # Reject here rather than in _members(), which sees their results.
        if self.type not in (tarfile.REGTYPE, tarfile.AREGTYPE, tarfile.DIRTYPE):
            raise ValueError(f"unexpected or duplicate OCI archive member: {self.name!r} (unsupported header type)")
        return super()._proc_member(archive)


@dataclass(frozen=True)
class LocalOciImage:
    image_reference: str
    config_digest: str
    archive_digest: str


def _unique_fields(pairs: list[tuple[str, object]]) -> dict:
    fields = dict(pairs)
    if len(fields) != len(pairs):
        raise ValueError("duplicate field in OCI JSON")
    return fields


def _invalid_constant(value: str) -> None:
    raise ValueError(f"invalid constant in OCI JSON: {value}")


def _json_object(raw: bytes) -> dict:
    value = json.loads(
        raw.decode("utf-8"),
        object_pairs_hook=_unique_fields,
        parse_constant=_invalid_constant,
    )
    if not isinstance(value, dict):
        raise TypeError("OCI metadata must be an object")
    return value


def _members(tar: tarfile.TarFile) -> dict[str, tarfile.TarInfo]:
    members = {}
    seen = set()
    for member in tar:
        name = member.name.removeprefix("./")
        if member.type == tarfile.DIRTYPE:
            valid = name in {".", "blobs", "blobs/", "blobs/sha256", "blobs/sha256/"}
            name = name.removesuffix("/")
        else:
            valid = member.type in {tarfile.REGTYPE, tarfile.AREGTYPE} and (
                name in {"oci-layout", "index.json", "manifest.json"} or _BLOB.fullmatch(name)
            )
        if not valid or name in seen or member.sparse is not None:
            raise ValueError(f"unexpected or duplicate OCI archive member: {member.name!r}")
        seen.add(name)
        if len(seen) > _MAX_MEMBERS:
            raise ValueError("too many OCI archive members")
        if member.type != tarfile.DIRTYPE:
            members[name] = member
    return members


def _require_canonical_fields(document: dict, names: tuple[str, ...]) -> None:
    # Containerd decodes these fixed objects with Go's case-insensitive
    # struct-field matching. Do not apply that grammar to annotation maps.
    canonical = {name.casefold(): name for name in names}
    for key in document:
        if canonical.get(key.casefold(), key) != key:
            raise ValueError("noncanonical field in OCI JSON")


def _require_annotation_map(document: dict) -> None:
    # Optional means absent or an empty map, not an explicit null.
    annotations = document.get("annotations", {})
    if not isinstance(annotations, dict) or any(
        not isinstance(key, str) or not isinstance(value, str) for key, value in annotations.items()
    ):
        raise ValueError("OCI annotations must map strings to strings")


def _descriptor_field_spelling(document: dict) -> None:
    _require_canonical_fields(document, _DESCRIPTOR_FIELDS)
    _require_annotation_map(document)
    if isinstance(platform := document.get("platform"), dict):
        _require_canonical_fields(platform, _PLATFORM_FIELDS)


def _schema(document: dict, media_type: str) -> None:
    _require_canonical_fields(document, _INDEX_FIELDS if media_type == _INDEX else _MANIFEST_FIELDS)
    _require_annotation_map(document)
    if "subject" in document:
        subject = document["subject"]
        if not isinstance(subject, dict):
            raise TypeError("OCI subject descriptor must be an object")
        _descriptor_field_spelling(subject)
        # Subject describes a relationship, so verify its descriptor shape
        # without consuming or treating that referenced blob as image input.
        media_type_value = subject.get("mediaType")
        digest = subject.get("digest")
        size = subject.get("size")
        if not isinstance(media_type_value, str) or not media_type_value.strip():
            raise ValueError("OCI subject descriptor requires mediaType")
        if not isinstance(digest, str) or not _DIGEST.fullmatch(digest):
            raise ValueError("OCI subject descriptor requires an exact SHA-256 digest")
        if type(size) is not int or not 0 <= size <= (1 << 63) - 1:
            raise ValueError("OCI subject descriptor requires a nonnegative signed 64-bit size")
    if type(document.get("schemaVersion")) is not int or document["schemaVersion"] != 2:
        raise ValueError("unsupported OCI schema version")
    if document.get("mediaType", media_type) != media_type:
        raise ValueError("unexpected OCI document media type")


def _platform(document: object, *, descriptor: bool = False) -> None:
    if (
        not isinstance(document, dict)
        or (document.get("os"), document.get("architecture")) != _PLATFORM
        or document.get("variant", "") != ""
        or (descriptor and document.get("os.version", "") != "")
        or (descriptor and document.get("os.features", []) != [])
    ):
        raise ValueError("expected the linux/amd64 OCI platform")


def _config_platform(raw: bytes) -> None:
    document = _json_object(raw)
    _require_canonical_fields(document, _PLATFORM_FIELDS)
    _platform(document)


def _matches_reference(descriptor: dict, reference: str, tag: str) -> None:
    annotations = descriptor.get("annotations")
    if not isinstance(annotations, dict):
        raise TypeError("OCI index descriptor is missing source image annotations")
    ref_name = annotations.get("org.opencontainers.image.ref.name")
    image_name = annotations.get("io.containerd.image.name")
    if (
        ref_name not in (None, reference, tag)
        or image_name not in (None, reference)
        or reference not in (ref_name, image_name)
    ):
        raise ValueError("OCI index descriptor does not identify the selected source image reference")


def _read_metadata(tar: tarfile.TarFile, member: tarfile.TarInfo) -> bytes:
    if not 0 < member.size <= _MAX_JSON:
        raise ValueError("OCI metadata exceeds its size boundary")
    with tar.extractfile(member) as stream:
        return stream.read()


def _stream_digest(stream) -> str:
    digest = hashlib.sha256()
    for chunk in iter(lambda: stream.read(_CHUNK_SIZE), b""):
        digest.update(chunk)
    return digest.hexdigest()


def _blob_path(digest: str) -> str:
    return f"blobs/sha256/{digest.removeprefix('sha256:')}"


def _read_blob(
    tar: tarfile.TarFile,
    members: dict[str, tarfile.TarInfo],
    consumed: set[str],
    descriptor: object,
    media_types: set[str],
    *,
    metadata: bool = False,
) -> tuple[str, bytes | None]:
    if not isinstance(descriptor, dict):
        raise TypeError("OCI descriptor must be an object")
    _descriptor_field_spelling(descriptor)
    digest = descriptor.get("digest")
    if not isinstance(digest, str) or not _DIGEST.fullmatch(digest):
        raise ValueError("OCI descriptor must use an exact SHA-256 digest")
    media_type = descriptor.get("mediaType")
    if not isinstance(media_type, str) or media_type not in media_types or {"urls", "data"} & descriptor.keys():
        raise ValueError("unexpected or external OCI descriptor")
    size = descriptor.get("size")
    name = _blob_path(digest)
    member = members.get(name)
    if type(size) is not int or size < 0 or member is None or member.size != size:
        raise ValueError(f"missing or incorrectly sized OCI blob: {digest}")
    raw = None
    if metadata:
        raw = _read_metadata(tar, member)
        observed = hashlib.sha256(raw).hexdigest()
    elif name in consumed:
        # Repeated layers share the already verified blob bytes.
        return digest, None
    else:
        with tar.extractfile(member) as stream:
            observed = _stream_digest(stream)
    if digest != f"sha256:{observed}":
        raise ValueError(f"OCI blob digest mismatch: {digest}")
    consumed.add(name)
    return digest, raw


def _docker_manifest(
    raw: bytes, reference: str, config_digest: str, layer_digests: list[str]
) -> None:
    allowed_tags = {reference}
    library_prefix = "docker.io/library/"
    short = reference.removeprefix(library_prefix)
    if "/" not in short:
        allowed_tags.update({short, f"{library_prefix}{short}"})
    expected_files = {
        "Config": _blob_path(config_digest),
        "Layers": [_blob_path(digest) for digest in layer_digests],
    }
    entries = json.loads(
        raw.decode("utf-8"),
        object_pairs_hook=_unique_fields,
        parse_constant=_invalid_constant,
    )
    if not isinstance(entries, list) or len(entries) != 1 or not isinstance(entries[0], dict):
        raise ValueError("Docker manifest must contain exactly one entry")
    entry = entries[0]
    tags = entry.pop("RepoTags", None)
    if (
        entry != expected_files
        or not isinstance(tags, list)
        or len(tags) != 1
        or not isinstance(tags[0], str)
        or tags[0] not in allowed_tags
    ):
        raise ValueError("Docker manifest differs from the selected OCI image")


class _OpenedArchive:
    """Keep all reads within the size witnessed on the open descriptor."""

    def __init__(self, source, size):
        self.source = source
        self.size = size

    def tell(self):
        return self.source.tell()

    def seek(self, offset, whence=os.SEEK_SET):
        base = {os.SEEK_SET: 0, os.SEEK_CUR: self.tell(), os.SEEK_END: self.size}[whence]
        if not 0 <= base + offset <= self.size:
            raise ValueError("OCI archive read exceeds its opened size")
        return self.source.seek(base + offset)

    def read(self, count=-1):
        remaining = self.size - self.tell()
        expected = remaining if count < 0 else min(count, remaining)
        chunk = self.source.read(expected)
        if len(chunk) != expected:
            raise ValueError("OCI archive shortened during verification")
        return chunk


def verify_local_oci_archive(
    archive: Path, source_reference: str, expected_platform_manifest_digest: str
) -> LocalOciImage:
    """Bind one uncompressed OCI-layout tar to an independently known build.

    The export must identify a single tagged image with a full source name on
    its index descriptor and the independently inspected platform manifest
    digest. Its outer tar must use fixed regular-file and directory headers;
    extensions and sparse members are unsupported. An optional Docker view
    must match exactly. Import and installed runtime readback are separate.
    """
    reference = _TAGGED_REFERENCE.fullmatch(source_reference)
    if reference is None:
        raise ValueError("an exact tagged source image reference is required")
    registry, separator, repository_path = reference["repository"].partition("/")
    if not separator or (registry != "localhost" and "." not in registry and ":" not in registry):
        raise ValueError("a registry-qualified source image reference is required")
    # Refuse Docker Hub aliases that CRI normalizes to another repository.
    if registry == "index.docker.io" or (registry == "docker.io" and "/" not in repository_path):
        raise ValueError("an exact canonical source image repository is required")
    if not _DIGEST.fullmatch(expected_platform_manifest_digest):
        raise ValueError("an exact source platform manifest digest is required")

    try:
        with os.fdopen(os.open(archive, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK), "rb", buffering=0) as opened:
            initial = os.fstat(opened.fileno())
            if not stat.S_ISREG(initial.st_mode) or not 0 < initial.st_size <= _MAX_ARCHIVE:
                raise ValueError("expected a bounded regular OCI archive")
            source = _OpenedArchive(opened, initial.st_size)
            with tarfile.open(fileobj=source, mode="r:", tarinfo=_OciTarInfo) as tar:
                members = _members(tar)
                end_offset = tar.offset
                consumed = {"oci-layout", "index.json"}
                if not consumed <= members.keys():
                    raise ValueError("OCI archive is missing oci-layout or index.json")
                if _json_object(_read_metadata(tar, members["oci-layout"])) != {"imageLayoutVersion": "1.0.0"}:
                    raise ValueError("unsupported OCI image layout")
                index = _json_object(_read_metadata(tar, members["index.json"]))
                _schema(index, _INDEX)
                manifests = index.get("manifests")
                if not isinstance(manifests, list) or len(manifests) != 1 or not isinstance(manifests[0], dict):
                    raise ValueError("OCI index must identify exactly one image manifest")
                descriptor = manifests[0]
                _descriptor_field_spelling(descriptor)
                _matches_reference(descriptor, source_reference, reference["tag"])
                if "platform" in descriptor:
                    _platform(descriptor["platform"], descriptor=True)
                if descriptor.get("digest") != expected_platform_manifest_digest:
                    raise ValueError("OCI descriptor differs from the source platform manifest digest")
                manifest_digest, raw_manifest = _read_blob(
                    tar, members, consumed, descriptor, {_MANIFEST}, metadata=True
                )
                manifest = _json_object(raw_manifest)
                _schema(manifest, _MANIFEST)
                config_digest, raw_config = _read_blob(
                    tar, members, consumed, manifest.get("config"), {_CONFIG}, metadata=True
                )
                _config_platform(raw_config)
                layers = manifest.get("layers")
                if not isinstance(layers, list) or len(layers) > _MAX_MEMBERS:
                    raise ValueError("expected a bounded array of OCI layer descriptors")
                layer_digests = []
                for layer in layers:
                    layer_digest, _ = _read_blob(tar, members, consumed, layer, _LAYER_TYPES)
                    layer_digests.append(layer_digest)
                if "manifest.json" in members:
                    _docker_manifest(
                        _read_metadata(tar, members["manifest.json"]),
                        source_reference,
                        config_digest,
                        layer_digests,
                    )
                    consumed.add("manifest.json")
                if consumed != members.keys():
                    raise ValueError("OCI archive contains unreferenced blobs")

            # tarfile stops at the first zero header. Reject a second archive
            # or any other nonzero data after the last member.
            source.seek(end_offset)
            if initial.st_size - end_offset < 1024 or initial.st_size % 512:
                raise ValueError("missing OCI tar end markers")
            for chunk in iter(lambda: source.read(_CHUNK_SIZE), b""):
                if chunk.strip(b"\0"):
                    raise ValueError("unexpected data after the OCI tar members")
            source.seek(0)
            archive_digest = _stream_digest(source)
            final = os.fstat(opened.fileno())
            if (initial.st_size, initial.st_mtime_ns, initial.st_ctime_ns) != (
                final.st_size, final.st_mtime_ns, final.st_ctime_ns
            ):
                raise ValueError("OCI archive changed during verification")
    except TypeError as error:
        raise ValueError(str(error)) from error
    except (tarfile.TarError, OSError, EOFError, RecursionError) as error:
        raise ValueError("invalid OCI archive") from error

    return LocalOciImage(
        image_reference=f"{reference['repository']}@{manifest_digest}",
        config_digest=config_digest,
        archive_digest=f"sha256:{archive_digest}",
    )
