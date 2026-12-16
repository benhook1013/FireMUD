"""Owner inputs and private socket for the disposable Kind initial LOGIN hold."""

import json
import re
import socket
from collections.abc import Callable, Iterator
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path
from uuid import UUID

from kind_coordination_tls import RunScope
from kind_installation_hold import hold_digest_identity, private_hold_socket, publish_hold_digest

SCHEMA = "firemud-kind-initial-login-coordination-hold/v1"
FAMILY_SCOPE = "session:game:initial-context:v1:"
_IDENTITY = re.compile(r"[a-zA-Z0-9][a-zA-Z0-9_.:-]{0,127}\Z")
_DIGEST = re.compile(r"sha256:[0-9a-f]{64}\Z")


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
