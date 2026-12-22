"""Run the installed Smoke migration driver with independently observed backing."""

import concurrent.futures
import hashlib
import json
import os
import selectors
import subprocess
import time
import uuid
from threading import Event

_SCHEMA = "firemud.gs.migration-driver/v1"
_MAX_FRAME_BYTES = 32 * 1024
_MAX_OBSERVATIONS = 128
_STORAGE_IDENTITY_FIELDS = (
    "kubernetesClusterUid",
    "kubernetesNamespaceUid",
    "producerPodUid",
    "producerContainerId",
    "producerNodeUid",
    "postgresSystemIdentifier",
    "postgresDatabaseOid",
    "postgresStorageUid",
    "redisRunId",
    "redisStorageUid",
)
_DRIVER = "/opt/firemud/game-session-migration-driver/bin/game-session-migration-driver"


def _storage_identity_digest(storage):
    if set(storage) != set(_STORAGE_IDENTITY_FIELDS):
        raise ValueError("Unexpected migration storage identity fields")
    digest = hashlib.sha256(b"canonical-gameplay-storage-identity/v1|")
    for field in _STORAGE_IDENTITY_FIELDS:
        value = str(storage[field]).encode("utf-8")
        digest.update(str(len(value)).encode("ascii") + b":" + value)
    return "sha256:" + digest.hexdigest()


def _unique_object(pairs):
    result = dict(pairs)
    if len(result) != len(pairs):
        raise ValueError("Duplicate migration driver frame field")
    return result


def _read_challenges(pipe, remaining):
    with selectors.DefaultSelector() as selector:
        selector.register(pipe, selectors.EVENT_READ)
        buffer = b""
        while selector.select(min(remaining(), 90)):
            block = os.read(pipe.fileno(), 8192)
            if not block:
                if buffer:
                    raise ValueError("Incomplete migration driver frame")
                return
            frames = (buffer + block).split(b"\n")
            buffer = frames.pop()
            for frame in frames:
                if not 0 < len(frame) <= _MAX_FRAME_BYTES:
                    raise ValueError("Invalid migration driver frame size")
                yield json.loads(frame.decode("utf-8"), object_pairs_hook=_unique_object)
            if len(buffer) > _MAX_FRAME_BYTES:
                raise ValueError("Oversized migration driver frame")
        raise TimeoutError("Migration driver stopped issuing fresh challenges")


def _send_frame(pipe, frame):
    payload = json.dumps(frame, sort_keys=True, separators=(",", ":"), allow_nan=False).encode("utf-8")
    if len(payload) > _MAX_FRAME_BYTES:
        raise ValueError("Oversized migration runner frame")
    pipe.write(payload + b"\n")
    pipe.flush()


def run_fenced_migration(scope, target, initialization, *, require_fence, observe_postgres, observe_redis):
    """Answer each nonce from fresh fence and storage reads. Caller retains the fence."""
    storage = initialization["storageIdentity"]
    common = {
        "schema": _SCHEMA,
        "cohortId": initialization["cohortId"],
        "legacyWriterFence": initialization["legacyWriterFence"],
        "fenceDigest": initialization["fenceDigest"],
    }
    storage_digest = _storage_identity_digest(storage)
    deadline = time.monotonic() + 390

    cancelled = Event()

    def remaining(cap=None):
        budget = deadline - time.monotonic()
        if cancelled.is_set():
            raise TimeoutError("Installed migration driver observation was cancelled")
        if budget <= 0:
            raise TimeoutError("Installed migration driver exceeded its time limit")
        return budget if cap is None else min(cap, budget)

    command = scope.kubectl("exec", "-i", target, "-c", "driver", "--", _DRIVER)
    accepted = set()
    with (
        (scope.root / "migration-driver.stderr").open("xb") as stderr,
        subprocess.Popen(command, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=stderr) as child,
    ):
        stopped = False

        def stop_child():
            nonlocal stopped
            if stopped:
                return
            child.stdin.close()
            if child.poll() is None:
                child.terminate()
                try:
                    child.wait(timeout=10)
                except subprocess.TimeoutExpired:
                    child.kill()
                    child.wait(timeout=10)
            stopped = True

        try:
            _send_frame(child.stdin, initialization)
            with concurrent.futures.ThreadPoolExecutor(max_workers=3) as reads:
                try:
                    for frame in _read_challenges(child.stdout, remaining):
                        sequence = len(accepted) + 1
                        if sequence > _MAX_OBSERVATIONS or not isinstance(frame, dict):
                            raise ValueError("Invalid migration driver challenge")
                        fields = {
                            **common,
                            "kind": "reobserve",
                            "sequence": sequence,
                            "storageIdentityDigest": storage_digest,
                        }
                        if (
                            set(frame) != {*fields, "nonce", "postgres", "redis"}
                            or type(frame["sequence"]) is not int
                            or any(frame[key] != value for key, value in fields.items())
                        ):
                            raise ValueError("Migration driver challenge differs from the retained cohort")
                        nonce = uuid.UUID(frame["nonce"])
                        if nonce.version != 4 or str(nonce) != frame["nonce"] or nonce in accepted:
                            raise ValueError("Invalid or repeated migration driver nonce")
                        fence, postgres, redis = (
                            reads.submit(read, remaining) for read in (require_fence, observe_postgres, observe_redis)
                        )
                        fence.result(timeout=min(30, remaining()))
                        if (
                            postgres.result(timeout=min(30, remaining())) != frame["postgres"]
                            or redis.result(timeout=min(30, remaining())) != frame["redis"]
                        ):
                            raise ValueError("Migration driver disagrees with observed backing")
                        remaining()
                        _send_frame(
                            child.stdin,
                            {
                                **common,
                                "kind": "observed",
                                "sequence": sequence,
                                "nonce": str(nonce),
                                "storageIdentity": storage,
                            },
                        )
                        accepted.add(nonce)
                except BaseException:
                    # Stop the exact driver before the executor joins its active reads.
                    cancelled.set()
                    stop_child()
                    raise
            status = child.wait(timeout=min(15, remaining()))
            if status or not accepted:
                raise RuntimeError(f"Migration driver exited {status} after {len(accepted)} observations")
        finally:
            stop_child()
    require_fence(remaining)
    remaining()
    return len(accepted)
