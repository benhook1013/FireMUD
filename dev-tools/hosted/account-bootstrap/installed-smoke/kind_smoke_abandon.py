"""Explicitly abandon one failed local play run whose owner outcome can no longer be confirmed.

This saves what can still be read, records the outcome as unknown and only then deletes that
run's own cluster and volume. It never records verification or termination.
"""

import hashlib
import json
import os
import re
import shutil
import subprocess
import tarfile
import tempfile
from pathlib import Path

from kind_smoke_scope import (
    DOCKER_ARGV_PREFIX,
    _cleanup_node,
    capture_cleanup_volume,
    delete_completed_smoke_scope,
    verify_smoke_scope_disposed,
)

ABANDONED_INTENT = "abandoned-run-intent.json"
ABANDONED_RECEIPT = "abandoned-run-receipt.json"
_FIXTURE = "/var/lib/firemud-fixture/dev/"
_DUMP_END = b"-- PostgreSQL database cluster dump complete"
_OWNER_RECORDS = (
    "first-open-terminal-receipt.json", "first-open-termination-dispatch.json",
    "first-open-termination-receipt.json", "first-open-placement-cleanup-receipt.json",
    "entity-actor-state-intent.json", "entity-actor-cleanup-proof.json", "entity-actor-proof-unavailable.json",
    "actor-owner/capability.json",
)


def _digest(path):
    digest = hashlib.sha256()
    with path.open("rb") as source:
        while chunk := source.read(1 << 20):
            digest.update(chunk)
    return {"sha256": digest.hexdigest(), "bytes": path.stat().st_size}


def _save(command, path, *, may_be_absent=False):
    """Stream one read into a private file. Command output is never printed: it can hold credentials."""
    with os.fdopen(os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY | os.O_NOFOLLOW, 0o600), "wb") as output:
        result = subprocess.run(
            (*DOCKER_ARGV_PREFIX, *command), stdout=output, stderr=subprocess.PIPE, timeout=600, check=False,
        )
        output.flush()
        os.fsync(output.fileno())
    if result.returncode != 0:
        if may_be_absent and b"Could not find the file" in result.stderr:
            path.unlink()
            return False
        raise RuntimeError(f"Could not save {path.name}; nothing was deleted")
    return True


def _save_tree(container_id, source, path, *, may_be_absent=False):
    if not _save(("cp", f"{container_id}:{source}", "-"), path, may_be_absent=may_be_absent):
        return
    with tarfile.open(path) as archive:
        for _ in archive:
            pass


def _running_postgres(container_id):
    listed = json.loads(subprocess.check_output(
        (*DOCKER_ARGV_PREFIX, "exec", container_id, "crictl", "ps", "--state", "Running", "-o", "json"), timeout=30,
    ))
    matches = [
        entry["id"] for entry in listed["containers"]
        if entry["labels"].get("io.kubernetes.pod.namespace") == "dev"
        and entry["labels"].get("io.kubernetes.pod.name") == "postgres"
        and entry["labels"].get("io.kubernetes.container.name") == "postgres"
    ]
    if len(matches) > 1:
        raise RuntimeError("Found more than one PostgreSQL process; nothing was deleted")
    return matches[0] if matches else None


def save_evidence(scope, directory, *, installed):
    """Read the exact original node. Any failure leaves the cluster in place.

    An installed run must have every store. Before that, a store may not exist yet.
    """
    node = _cleanup_node(scope)
    if node is None:
        raise RuntimeError("The run's cluster node is absent, so its evidence cannot be saved")
    container_id = scope["containerId"]
    running = node["State"]["Running"] is True
    postgres = _running_postgres(container_id) if running else None
    if postgres is not None:
        dump = directory / "postgres.sql"
        _save(("exec", container_id, "crictl", "exec", postgres, "pg_dumpall", "-U", "postgres"), dump)
        with dump.open("rb") as saved:
            saved.seek(max(0, dump.stat().st_size - 4096))
            if _DUMP_END not in saved.read():
                raise RuntimeError("The database dump is incomplete; nothing was deleted")
    # Files copied from a live node can change size mid-read, so hold it still.
    paused = False
    try:
        if running:
            subprocess.run((*DOCKER_ARGV_PREFIX, "pause", container_id), check=True, timeout=60,
                           stdout=subprocess.DEVNULL)
            paused = True
        _save_tree(container_id, "/var/log/pods", directory / "pod-logs.tar")
        for name in ("redis-coord-data", "redis-coord-replica-data"):
            _save_tree(container_id, _FIXTURE + name, directory / f"{name}.tar", may_be_absent=not installed)
        # The dump was read while owners could still commit, so also keep the files behind it.
        _save_tree(container_id, _FIXTURE + "postgres", directory / "postgres-data.tar", may_be_absent=not installed)
    finally:
        if running:
            # A pause that timed out may still have taken effect, so try to undo it and keep the first error.
            subprocess.run((*DOCKER_ARGV_PREFIX, "unpause", container_id), check=paused, timeout=60,
                           stdout=subprocess.DEVNULL)
    return {path.name: _digest(path) for path in sorted(directory.iterdir())}


def retain_evidence(root, owner):
    """Save one complete evidence folder inside the run directory, or leave no folder at all."""
    directory = Path(tempfile.mkdtemp(prefix="abandoned-evidence-", dir=root))
    try:
        files = save_evidence(owner, directory, installed=any(
            os.path.lexists(root / name) for name in _OWNER_RECORDS))
    except BaseException:
        shutil.rmtree(directory)
        raise
    saved = os.open(directory, os.O_RDONLY | os.O_DIRECTORY)
    try:
        os.fsync(saved)
    finally:
        os.close(saved)
    return directory, files


def _read_intent(root, scope):
    from run_installed_smoke import read_cleanup_record

    intent = read_cleanup_record(root / ABANDONED_INTENT)
    if (
        not isinstance(intent, dict)
        or set(intent) != {"scope", "volume", "disposition", "outcome", "ownerRecords", "evidence"}
        or intent["scope"] != scope or intent["disposition"] != "ABANDONED" or intent["outcome"] != "UNKNOWN"
        or set(intent["evidence"]) != {"directory", "files"}
        or not re.fullmatch(r"abandoned-evidence-[A-Za-z0-9_]+", intent["evidence"]["directory"])
    ):
        raise ValueError("Abandoned run record is not an exact retained decision")
    return intent


def abandon_run(root, run_id):
    from run_installed_smoke import (
        PRE_OPEN_CLEANUP_INTENT,
        publish_cleanup_record,
        read_cleanup_record,
        require_unfinished_cleanup_scope,
    )

    if any(os.environ.get(name, "").lower() in {"1", "true"} for name in ("CI", "GITHUB_ACTIONS")):
        raise ValueError("Abandoning a run is only for local test runs")
    if not re.fullmatch(r"firemud-play-[0-9a-f]{8}", run_id):
        raise ValueError("Abandoning a run needs its exact run ID")
    recorded = read_cleanup_record(root / "scope.json")
    if recorded.get("cluster") != run_id:
        raise ValueError("The run ID differs from the one recorded in this run directory")
    owner = {key: recorded[key] for key in ("cluster", "node", "containerId")}
    scope = require_unfinished_cleanup_scope(root, owner)
    if any(os.path.lexists(root / name) for name in (
        PRE_OPEN_CLEANUP_INTENT, "smoke-cleanup-intent.json", "smoke-cleanup-receipt.json",
        "stopped-cleanup-receipt.json",
    )):
        raise ValueError("This run has an ordinary disposal; use --resume-cleanup or --verify-cleanup")
    if not os.path.lexists(root / ABANDONED_INTENT):
        volume = capture_cleanup_volume(owner)
        directory, files = retain_evidence(root, owner)
        publish_cleanup_record(root / ABANDONED_INTENT, {
            "scope": scope, "volume": volume, "disposition": "ABANDONED", "outcome": "UNKNOWN",
            "ownerRecords": {name: _digest(root / name) for name in _OWNER_RECORDS if (root / name).is_file()},
            "evidence": {"directory": directory.name, "files": files},
        })
    intent = _read_intent(root, scope)
    evidence = root / intent["evidence"]["directory"]
    if any(_digest(root / name) != pin for name, pin in intent["ownerRecords"].items()) or {
        path.name: _digest(path) for path in evidence.iterdir()
    } != intent["evidence"]["files"]:
        raise ValueError("The saved evidence changed; nothing was deleted")
    delete_completed_smoke_scope(owner, intent["volume"])
    verify_smoke_scope_disposed(owner, intent["volume"])
    publish_cleanup_record(root / ABANDONED_RECEIPT, {"intent": intent, "disposed": True})
    print(f"Run {run_id} was abandoned with an unknown outcome. Its evidence is in {evidence}.")


def verify_abandoned(root):
    """Confirm only that an abandoned run left nothing running. Its outcome stays unknown."""
    from run_installed_smoke import read_cleanup_record

    intent = _read_intent(root, read_cleanup_record(root / "scope.json"))
    if read_cleanup_record(root / ABANDONED_RECEIPT) != {"intent": intent, "disposed": True}:
        raise ValueError("Abandoned run receipt differs from its exact record")
    verify_smoke_scope_disposed(intent["scope"], intent["volume"])
    return intent
