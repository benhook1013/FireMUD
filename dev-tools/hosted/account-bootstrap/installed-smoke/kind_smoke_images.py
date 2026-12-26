"""Import already built PR Smoke images into the owned Kind node and retain their pins."""

import hashlib
import json
import re
import subprocess
from uuid import uuid4

from native_catalog_support import _INDEX_TYPES, linux_amd64

_DIGEST = re.compile(r"sha256:[0-9a-f]{64}")
_REPOSITORY = re.compile(r"[a-z0-9][a-z0-9./:_-]*[a-z0-9]")
_TAG = re.compile(r"[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}")
_DOCKER = ("docker", "--host", "unix:///var/run/docker.sock")
_IMPORT_LABEL = "firemud_import"
_OCI_INDEX = "application/vnd.oci.image.index.v1+json"
_SELECTED_PLATFORM = ("linux", "amd64")


class _NativeImageRouteError(ValueError):
    pass


def _docker_image(reference):
    raw = subprocess.check_output((*_DOCKER, "image", "inspect", reference), timeout=12)
    (image,) = json.loads(raw)
    if not _DIGEST.fullmatch(image["Id"]) or (image["Os"], image["Architecture"]) != _SELECTED_PLATFORM:
        raise ValueError("PR Smoke image is not the expected local Linux platform")
    return image["Id"]


def _content(ctr, digest):
    if not _DIGEST.fullmatch(digest):
        raise ValueError("Native container image reference has no exact digest")
    raw = subprocess.check_output((*ctr, "content", "get", digest), timeout=12)
    if hashlib.sha256(raw).hexdigest() != digest.removeprefix("sha256:"):
        raise ValueError("Native image digest content changed")
    manifest = json.loads(raw)
    if manifest.get("schemaVersion") != 2:
        raise ValueError("Native image has unsupported OCI content")
    return manifest


def image_chain(ctr, root):
    """Return the digest path, platform manifest and immutable image configuration."""
    chain = []
    digest = root
    for _ in range(5):
        if digest in chain:
            raise ValueError("Native image digest chain is cyclic")
        chain.append(digest)
        content = _content(ctr, digest)
        if "manifests" not in content:
            config = content["config"]["digest"]
            if not _DIGEST.fullmatch(config):
                raise ValueError("Native image config does not have an exact digest")
            return tuple(chain), digest, config
        descriptors = content["manifests"]
        matches = [
            item
            for item in descriptors
            if linux_amd64(item.get("platform", {}))
            or ("platform" not in item and item.get("mediaType") in _INDEX_TYPES)
        ]
        # Do not accept a platformless manifest leaf or expand the old
        # singleton fallback beyond a nested index the runtime can verify.
        if len(matches) != 1 or ("platform" not in matches[0] and len(descriptors) != 1):
            kind = content.get("mediaType")
            if kind == _OCI_INDEX:
                media = "oci-index"
            elif kind == "application/vnd.docker.distribution.manifest.list.v2+json":
                media = "docker-list"
            else:
                media = "other-or-absent"
            raise _NativeImageRouteError(
                f"Native image index has no unique Linux/amd64 route "
                f"(digest={digest}, media={media}, descriptors={len(descriptors)}, candidates={len(matches)})"
            )
        digest = matches[0]["digest"]
    raise ValueError("Native image digest chain exceeded its bound")


def _native_references(ctr, selector, *, limit, required_label=None, required_type=None):
    output = subprocess.check_output((*ctr, "images", "ls", selector), text=True, timeout=15)
    if not output or len(output) > 64 * 1024:
        raise ValueError("Native image reference inventory is invalid")
    header, *rows = output.splitlines()
    if header.split()[:3] != ["REF", "TYPE", "DIGEST"] or len(rows) > limit:
        raise ValueError("Native image reference inventory is invalid")
    references = {}
    for row in rows:
        fields = row.split()
        if len(fields) < 3 or not _DIGEST.fullmatch(fields[2]) or fields[0] in references:
            raise ValueError("Native image reference inventory is invalid")
        if required_label is not None and (len(fields) < 6 or required_label not in fields[-1].split(",")):
            raise ValueError("Native image reference lacks its import label")
        if required_type is not None and fields[1] != required_type:
            raise ValueError("Native image reference has an unexpected media type")
        references[fields[0]] = fields[2]
    return references


def _native_reference(ctr, reference, *, required_label=None, required_type=None):
    references = _native_references(
        ctr, f'name=="{reference}"', limit=1, required_label=required_label, required_type=required_type,
    )
    if references and reference not in references:
        raise ValueError("Native image reference differs from its exact lookup")
    return references.get(reference)


def _qualify_node(scope):
    raw = subprocess.check_output((*_DOCKER, "inspect", "--type", "container", scope.container_id), timeout=12)
    (actual,) = json.loads(raw)
    if (
        actual["Id"] != scope.container_id
        or actual["Name"] != f"/{scope.node}"
        or actual["State"]["Running"] is not True
        or actual["Config"]["Labels"].get("io.x-k8s.kind.cluster") != scope.name
    ):
        raise RuntimeError("PR Smoke native image import lost its private Kind node")


def _valid_local_tagged_reference(reference):
    repository, separator, tag = reference.rpartition(":")
    return bool(separator and _REPOSITORY.fullmatch(repository) and _TAG.fullmatch(tag))


def _import_owned_archive(export, command, *, import_timeout, export_timeout, error, **run_options):
    # A Popen context would wait without a deadline when its body raises.
    try:
        try:
            imported = subprocess.run(  # noqa: PLW1510 - caller supplies check in run_options
                command, stdin=export.stdout, stdout=subprocess.DEVNULL,
                timeout=import_timeout, **run_options,
            )
        finally:
            export.stdout.close()
        if imported.returncode != 0 or export.wait(timeout=export_timeout) != 0:
            raise RuntimeError(error)
    except BaseException as failure:
        try:
            if export.poll() is None:
                export.kill()
        except OSError as cleanup_error:
            failure.add_note(f"Could not stop the owned export process: {cleanup_error}")
        try:
            export.wait(timeout=export_timeout)
        except (OSError, subprocess.TimeoutExpired) as cleanup_error:
            failure.add_note(f"Could not reap the owned export process: {cleanup_error}")
        raise


def install_smoke_image(scope, reference, source_commit, *, repository="docker.io/library/firemud-run-owned-smoke"):
    """Resolve an image built by the existing runtime build, with no implicit registry pull."""
    if not _valid_local_tagged_reference(reference) or not re.fullmatch(r"[0-9a-f]{40}", source_commit):
        raise ValueError("A local Smoke image and exact source commit are required")
    _qualify_node(scope)
    original = _docker_image(reference)
    ctr = (*_DOCKER, "exec", "-i", scope.container_id, "ctr", "-n", "k8s.io")
    invocation = uuid4().hex
    import_label = f"{_IMPORT_LABEL}={invocation}"
    envelope = f"docker.io/library/firemud-smoke-import-envelope:{invocation}"
    if envelope in (reference, f"docker.io/library/{reference}") or _native_reference(ctr, envelope) is not None:
        raise ValueError("The owned native import envelope name is not fresh")
    archive = subprocess.Popen((*_DOCKER, "image", "save", reference), stdout=subprocess.PIPE)
    _import_owned_archive(
        archive, (*ctr, "images", "import", "--platform", "linux/amd64", "--digests",
                  "--label", import_label, "--index-name", envelope, "-"),
        import_timeout=150, export_timeout=12, check=True,
        error="The locally built Smoke archive could not be exported",
    )
    _qualify_node(scope)
    if _docker_image(reference) != original:
        raise RuntimeError("Local Smoke image changed during import")
    tag = reference
    source = _native_reference(ctr, tag)
    if source is None:
        tag = f"docker.io/library/{reference}"
        source = _native_reference(ctr, tag)
    if source is None:
        raise ValueError("The installed image tag is missing from the exact fixture node")
    chain, manifest, config = image_chain(ctr, source)
    if original not in (*chain, config):
        raise ValueError("The installed image does not match the locally built source")
    # Transfer binds --index-name to the outer archive index, not to the
    # selected named image. Verify that separate record before classifying any
    # alias; the outer index is not a runtime platform selection.
    envelope_digest = _native_reference(ctr, envelope, required_label=import_label, required_type=_OCI_INDEX)
    if envelope_digest is None or envelope_digest in (*chain, config):
        raise ValueError("The owned native import envelope is missing or overlaps the selected image")
    envelope_content = _content(ctr, envelope_digest)
    descriptors = envelope_content.get("manifests")
    if (
        envelope_content.get("mediaType", _OCI_INDEX) != _OCI_INDEX
        or not isinstance(descriptors, list)
        or not descriptors
        or any(
            not isinstance(item, dict) or not isinstance(item.get("digest"), str) or not _DIGEST.fullmatch(item["digest"])
            for item in descriptors
        )
    ):
        raise ValueError("The owned native import envelope is not an OCI index")
    if not any(item["digest"] == source for item in descriptors):
        raise ValueError("The owned native import envelope does not contain the selected image")
    # A label or an index media type alone cannot distinguish outer aliases
    # from runtime images. Only the read-back envelope digest is excluded.
    aliases = _native_references(
        ctr, f"labels.{_IMPORT_LABEL}=={invocation}", limit=32,
        required_label=import_label,
    )
    for alias, digest in aliases.items():
        if alias == envelope:
            if digest != envelope_digest:
                raise ValueError("Labeled native import envelope differs from its exact lookup")
            continue
        if alias == tag:
            if digest != source:
                raise ValueError("Labeled native source differs from the selected image")
            continue
        prefix, _, alias_digest = alias.partition("@")
        if not re.fullmatch(r"import-[0-9]{4}-[0-9]{2}-[0-9]{2}", prefix) or alias_digest != digest:
            raise ValueError("Labeled native import alias is invalid")
        if digest == envelope_digest:
            continue
        normalized = f"docker.io/library/{alias}"
        if digest not in chain:
            try:
                _, alias_manifest, alias_config = image_chain(ctr, digest)
            except _NativeImageRouteError as failure:
                raise ValueError(f"Out-of-chain native import alias route refused: {failure}") from None
            if (alias_manifest, alias_config) != (manifest, config):
                continue
        existing = _native_reference(ctr, normalized)
        if existing is not None:
            if existing != digest:
                raise ValueError("Normalized native import alias differs from its source")
            continue
        subprocess.run(
            (*ctr, "images", "tag", alias, normalized),
            stdout=subprocess.DEVNULL,
            check=True,
            timeout=15,
        )
    pinned = f"{repository}@{source}"
    if _native_reference(ctr, pinned) is None:
        subprocess.run((*ctr, "images", "tag", tag, pinned), stdout=subprocess.DEVNULL, check=True, timeout=15)
    if _native_reference(ctr, pinned) != source:
        raise ValueError("The fixture runtime reference is not pinned to its native OCI image")
    return {
        "head": source_commit,
        "runtimeRef": pinned,
        "platformDigest": manifest,
        "indexDigest": source,
        "configDigest": config,
    }
