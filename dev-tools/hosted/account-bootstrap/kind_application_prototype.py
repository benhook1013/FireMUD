"""In-process, offline preparation for a disposable Kind application plan."""

import hashlib
import json
import re

from kind_application_mapping import map_workloads

SOURCE_COMMIT = re.compile(r"[0-9a-f]{40}")
IMAGE_REFERENCE = re.compile(r"[a-z0-9][a-z0-9./:_-]*@sha256:[0-9a-f]{64}")


def _digest(raw: bytes) -> str:
    return f"sha256:{hashlib.sha256(raw).hexdigest()}"


def _unique_fields(pairs: list[tuple[str, object]]) -> dict:
    fields = dict(pairs)
    if len(fields) != len(pairs):
        raise ValueError("duplicate field in offline input")
    return fields


def _read_pinned_object(raw: bytes, digest: str, label: str) -> dict:
    if _digest(raw) != digest:
        raise ValueError(f"{label} bytes differ from the local pin")
    value = json.loads(raw, object_pairs_hook=_unique_fields)
    if not isinstance(value, dict):
        raise TypeError(f"{label} must be an object")
    return value


def prepare_application_plan(
    *,
    run_id: str,
    source_commit: str,
    inventory: bytes,
    inventory_digest: str,
    image_receipt: bytes,
    image_receipt_digest: str,
) -> tuple[dict, str]:
    """Bind locally supplied, inert evidence to the modeled installation digest.

    The caller supplies pins separately from the bytes under test. The result is
    a plan and a stable identity for offline hold/cleanup exercises. A future
    executor must establish actual build provenance and installed currentness.
    """
    if not run_id or run_id != run_id.strip():
        raise ValueError("a distinct local run identity is required")
    if not SOURCE_COMMIT.fullmatch(source_commit) or source_commit == "0" * 40:
        raise ValueError("an exact source commit is required")
    image_manifest = _read_pinned_object(image_receipt, image_receipt_digest, "local image receipt")
    if (
        set(image_manifest) != {"kind", "runId", "sourceCommit", "images"}
        or image_manifest["kind"] != "offline-local-image-receipt"
        or image_manifest["runId"] != run_id
        or image_manifest["sourceCommit"] != source_commit
        or not isinstance(image_manifest["images"], dict)
    ):
        raise ValueError("local image receipt must match the run and source commit")
    images = image_manifest["images"]
    if any(not isinstance(value, str) or not IMAGE_REFERENCE.fullmatch(value) for value in images.values()):
        raise ValueError("each workload requires an immutable image reference")
    declaration = _read_pinned_object(inventory, inventory_digest, "authored inventory")
    plan = {
        "kind": "offline-kind-application-plan",
        "runId": run_id,
        "sourceCommit": source_commit,
        "inventoryDigest": inventory_digest,
        "imageReceiptDigest": image_receipt_digest,
        "mapping": map_workloads(declaration, images),
    }
    return plan, _digest(json.dumps(plan, sort_keys=True, ensure_ascii=False, separators=(",", ":")).encode("utf-8"))
