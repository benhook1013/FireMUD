"""Owner inputs and private socket for the disposable Kind initial LOGIN hold."""

import json
import re
import socket
import sys
from collections.abc import Callable, Iterator
from contextlib import contextmanager
from contextvars import copy_context
from dataclasses import dataclass
from pathlib import Path, PurePosixPath
from threading import Event, Thread, Timer
from uuid import UUID

from kind_coordination_tls import RunScope
from kind_installation_hold import hold_digest_identity, private_hold_socket, publish_hold_digest
from kind_shared_backing import COORDINATION_HOLD_CLAIM

SCHEMA = "firemud-kind-initial-login-coordination-hold/v1"
FAMILY_SCOPE = "session:game:initial-context:v1:"
SOCKET_DIRECTORY = "/run/firemud-kind-coordination"
SOCKET_PATH = SOCKET_DIRECTORY + "/coordination.sock"
HOLD_ENABLED = "FIREMUD_SMOKE_COORDINATION_OWNER_HOLD_ENABLED"
HOLD_SOCKET = "FIREMUD_SMOKE_COORDINATION_OWNER_HOLD_SOCKET"
_IDENTITY = re.compile(r"[a-zA-Z0-9][a-zA-Z0-9_.:-]{0,127}\Z")
_DIGEST = re.compile(r"sha256:[0-9a-f]{64}\Z")


def mount_coordination_owner(deployment: dict, owner_uid: int) -> None:
    """Expose just the verified socket directory to the selected Game Session Deployment."""
    spec = deployment["spec"]["template"]["spec"]
    (container,) = spec["containers"]
    if (
        deployment["metadata"]["name"] != "game-session-service"
        or deployment["metadata"]["namespace"] != "dev"
        or container["name"] != "game-session-service"
        or type(owner_uid) is not int or not 0 < owner_uid < 2**31
        or spec.get("initContainers") or spec.get("ephemeralContainers")
    ):
        raise ValueError("Coordination hold requires the exact run-owned Game Session workload")
    environment = {entry["name"]: entry.get("value") for entry in container["env"]}
    if environment.get(HOLD_ENABLED) != "true" or environment.get(HOLD_SOCKET) != SOCKET_PATH:
        raise ValueError("Coordination hold requires its fixed, explicitly enabled owner socket")
    security = container.setdefault("securityContext", {})
    pod_security = spec.get("securityContext", {})
    if security.get("runAsUser", pod_security.get("runAsUser", owner_uid)) != owner_uid:
        raise ValueError("Game Session runtime UID differs from the held socket owner")
    volumes = spec.setdefault("volumes", [])
    mounts = container.setdefault("volumeMounts", [])
    target = PurePosixPath(SOCKET_DIRECTORY)
    if any(
        volume.get("name") == COORDINATION_HOLD_CLAIM or "hostPath" in volume
        or volume.get("persistentVolumeClaim", {}).get("claimName") == COORDINATION_HOLD_CLAIM
        for volume in volumes
    ) or any(
        mount.get("name") == COORDINATION_HOLD_CLAIM
        or target.is_relative_to(PurePosixPath(mount["mountPath"]))
        or PurePosixPath(mount["mountPath"]).is_relative_to(target)
        for mount in mounts
    ):
        raise ValueError("Coordination socket requires one read-only mount and no alternate alias")
    security.update(runAsUser=owner_uid, runAsNonRoot=True)
    volumes.append({
        "name": COORDINATION_HOLD_CLAIM,
        "persistentVolumeClaim": {"claimName": COORDINATION_HOLD_CLAIM, "readOnly": True},
    })
    mounts.append({"name": COORDINATION_HOLD_CLAIM, "mountPath": SOCKET_DIRECTORY, "readOnly": True})


@dataclass(frozen=True)
class CoordinationProtection:
    """Exact owner pin or verified readback of a physically protected Redis installation.

    The generation must come from the owner's retained installation evidence,
    such as a verified installation mutation-fence generation pinned to its UID.
    The binding ID must be the unique ID of this installation's TLS Redis pair.
    """

    scope: RunScope
    installation_digest: str
    generation: int

    def __post_init__(self) -> None:
        scope = self.scope
        if (
            type(scope) is not RunScope or scope.namespace != "dev"
            or type(scope.cluster_uid) is not UUID or scope.cluster_uid.int == 0
            or type(scope.namespace_uid) is not UUID or scope.namespace_uid.int == 0
            or scope.cluster_uid == scope.namespace_uid
            or any(type(value) is not str or not _IDENTITY.fullmatch(value)
                   for value in (scope.run_id, scope.protected_binding_id))
            or type(self.installation_digest) is not str or not _DIGEST.fullmatch(self.installation_digest)
            or type(self.generation) is not int or not 0 < self.generation <= 2**63 - 1
        ):
            raise ValueError("exact protected Coordination installation pins are required")

    def artifact(self) -> bytes:
        return json.dumps({
            "schema": SCHEMA,
            "runId": self.scope.run_id,
            "protectedBindingId": self.scope.protected_binding_id,
            "familyScope": FAMILY_SCOPE,
            "fence": self.generation,
        }, separators=(",", ":")).encode("ascii")


@dataclass(frozen=True)
class PrivateCoordinationSocket:
    listener: socket.socket
    require_current: Callable[[], None]
    publish_digest: Callable[[str], None]


@contextmanager
def private_coordination_socket(path: Path) -> Iterator[PrivateCoordinationSocket]:
    """Keep the installed endpoint bound even while the owner seals World."""
    def identity(entry: Path) -> tuple[int, int, int, int]:
        stat = entry.lstat()
        return stat.st_dev, stat.st_ino, stat.st_uid, stat.st_mode

    with private_hold_socket(path) as listener:
        directory = identity(path.parent)
        inode = identity(path)
        pin_path = path.with_name("expected-digest")
        pin_identity = None

        def require_current() -> None:
            if listener.fileno() < 0 or identity(path.parent) != directory or identity(path) != inode:
                raise RuntimeError("private Coordination socket backing changed")
            if pin_identity is not None and hold_digest_identity(pin_path) != pin_identity:
                raise RuntimeError("private Coordination digest pin changed")

        def publish_digest(digest: str) -> None:
            nonlocal pin_identity
            require_current()
            if pin_identity is not None or not _DIGEST.fullmatch(digest):
                raise RuntimeError("a single exact Coordination digest is required")
            pin_identity = publish_hold_digest(pin_path, digest)

        require_current()
        yield PrivateCoordinationSocket(listener, require_current, publish_digest)


@contextmanager
def serve_coordination_during_play(endpoint, hold, *, exchange_seconds=20, wait_for_owner_completion=False):
    """Keep the sealed Coordination receiver available while the run owner drives PLAY."""
    if type(exchange_seconds) is not int or not 1 <= exchange_seconds <= 240:
        raise ValueError("Coordination exchange requires a bounded lifetime")
    if wait_for_owner_completion:
        from kind_serial_hold import post_open_read_deadline

        if post_open_read_deadline() is None:
            raise ValueError("Waiting for owner completion requires the bounded post-OPEN receiver")
    stop = Event()
    errors = []

    def interrupt(connection):
        try:
            connection.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass

    def serve():
        listener = endpoint.listener
        listener.settimeout(0.25)
        try:
            while not stop.is_set():
                try:
                    connection, _ = listener.accept()
                except TimeoutError:
                    continue
                with connection:
                    if stop.is_set():
                        break
                    timer = Timer(exchange_seconds, interrupt, args=(connection,))
                    timer.daemon = True
                    timer.start()
                    try:
                        hold.serve(connection, idle_seconds=exchange_seconds, stop_admission=stop)
                    finally:
                        timer.cancel()
                        if wait_for_owner_completion:
                            timer.join()
        except (OSError, RuntimeError, ValueError):
            errors.append("Coordination receiver stopped during the player checks")

    endpoint.require_current()
    # The bounded caller's post-OPEN receiver and any tighter current-read
    # deadline must reach every owner read (including nested worker reads).
    # Thread context defaults differ across Python builds; never rely on them
    # for the non-abandoning join's absolute bound.
    context = copy_context() if wait_for_owner_completion else None
    target = (lambda: context.run(serve)) if context is not None else serve
    server = Thread(target=target, name="kind-protected-coordination-hold", daemon=True)
    server.start()
    try:
        yield
    finally:
        stop.set()
        server.join(exchange_seconds + 1)
        if server.is_alive():
            message = "Coordination receiver did not finish its held exchange"
            if wait_for_owner_completion:
                # The timer bounds transport, not an in-progress owner read.
                # That read has the original receiver's absolute deadline.
                # Keep the socket/custody alive until the reader actually exits.
                failure = sys.exc_info()[1]
                server.join()
                if failure is not None:
                    failure.add_note(message)
                else:
                    raise RuntimeError(message)
            else:
                raise RuntimeError(message)
    if errors:
        raise RuntimeError(errors[0])
    if hold.uncertain:
        raise RuntimeError("Coordination receiver did not confirm release of an issued scope")
    endpoint.require_current()
