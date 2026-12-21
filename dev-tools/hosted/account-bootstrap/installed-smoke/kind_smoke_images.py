"""Import already built PR Smoke images into the owned Kind node and retain their pins."""

import hashlib
import json
import re
import subprocess

from native_catalog_support import _INDEX_TYPES, linux_amd64

_DIGEST = re.compile(r"sha256:[0-9a-f]{64}")
_REPOSITORY = re.compile(r"[a-z0-9][a-z0-9./:_-]*[a-z0-9]")
_TAG = re.compile(r"[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}")
_DOCKER = ("docker", "--host", "unix:///var/run/docker.sock")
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
            if kind == "application/vnd.oci.image.index.v1+json":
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


def _native_references(ctr):
    output = subprocess.check_output((*ctr, "images", "ls"), text=True, timeout=15)
    return {fields[0]: fields[2] for line in output.splitlines()[1:] if (fields := line.split())}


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


def install_smoke_image(scope, reference, source_commit):
    """Resolve an image built by the existing runtime build, with no implicit registry pull."""
    if not _valid_local_tagged_reference(reference) or not re.fullmatch(r"[0-9a-f]{40}", source_commit):
        raise ValueError("A local Smoke image and exact source commit are required")
    _qualify_node(scope)
    original = _docker_image(reference)
    ctr = (*_DOCKER, "exec", "-i", scope.container_id, "ctr", "-n", "k8s.io")
    archive = subprocess.Popen((*_DOCKER, "image", "save", reference), stdout=subprocess.PIPE)
    _import_owned_archive(
        archive, (*ctr, "images", "import", "--platform", "linux/amd64", "--digests", "-"),
        import_timeout=150, export_timeout=12, check=True,
        error="The locally built Smoke archive could not be exported",
    )
    _qualify_node(scope)
    if _docker_image(reference) != original:
        raise RuntimeError("Local Smoke image changed during import")
    references = _native_references(ctr)
    source = references.get(reference, references.get(f"docker.io/library/{reference}"))
    if source is None:
        raise ValueError("The installed image tag is missing from the exact fixture node")
    chain, manifest, config = image_chain(ctr, source)
    if original not in (*chain, config):
        raise ValueError("The installed image does not match the locally built source")
    for alias, digest in references.items():
        normalized = f"docker.io/library/{alias}"
        if not alias.startswith("import-") or "@" not in alias or normalized in references:
            continue
        if digest not in chain:
            try:
                _, alias_manifest, alias_config = image_chain(ctr, digest)
            except _NativeImageRouteError as failure:
                raise ValueError(f"Out-of-chain native import alias route refused: {failure}") from None
            if (alias_manifest, alias_config) != (manifest, config):
                continue
        subprocess.run(
            (*ctr, "images", "tag", alias, normalized),
            stdout=subprocess.DEVNULL,
            check=True,
            timeout=15,
        )
    pinned = f"docker.io/library/firemud-run-owned-smoke@{source}"
    if pinned not in references:
        tag = reference if reference in references else f"docker.io/library/{reference}"
        subprocess.run((*ctr, "images", "tag", tag, pinned), stdout=subprocess.DEVNULL, check=True, timeout=15)
    if _native_references(ctr).get(pinned) != source:
        raise ValueError("The fixture runtime reference is not pinned to its native OCI image")
    return {
        "head": source_commit,
        "runtimeRef": pinned,
        "platformDigest": manifest,
        "indexDigest": source,
        "configDigest": config,
    }
