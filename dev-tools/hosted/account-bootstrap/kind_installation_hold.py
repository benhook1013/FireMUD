"""Private local transport for a run owner's already-sealed installation."""

import hashlib
import logging
import os
import re
import socket
import stat
import time
from contextlib import contextmanager
from pathlib import Path
from tempfile import NamedTemporaryFile
from threading import Lock

MAX_ARTIFACT_BYTES = 4 * 1024 * 1024
_MAX_ACQUIRE_BYTES = 16
_MAX_COMMAND_BYTES = len(b"CURRENT ") + 32 + 1
_SCOPED_COMMAND = re.compile(rb"(CURRENT|CLOSE) ([0-9a-f]{32})\n")
_LOG = logging.getLogger(__name__)


def _scoped_command(line):
    match = _SCOPED_COMMAND.fullmatch(line)
    return match.groups() if match else None


@contextmanager
def private_hold_socket(path: Path):
    """Create an owner-only endpoint inside an existing private run directory."""
    directory = path.parent
    identity = directory.lstat()
    if (
        not path.is_absolute()
        or directory.resolve() != directory
        or not stat.S_ISDIR(identity.st_mode)
        or identity.st_uid != os.getuid()
        or stat.S_IMODE(identity.st_mode) != 0o700
    ):
        raise ValueError("installation hold requires a private run directory")
    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as listener:
        listener.bind(str(path))
        bound = path.lstat()
        try:
            path.chmod(0o600)
            listener.listen(1)
            yield listener
        finally:
            try:
                if os.path.samestat(identity, directory.lstat()) and os.path.samestat(bound, path.lstat()):
                    path.unlink()
            except FileNotFoundError:
                pass


def publish_hold_digest(path, digest):
    # World must see the complete record at once, and an existing pin is never replaced.
    with NamedTemporaryFile(dir=path.parent) as pending:
        pending.write((digest + "\n").encode("ascii"))
        pending.flush()
        os.fchmod(pending.fileno(), 0o400)
        os.fsync(pending.fileno())
        os.link(pending.name, path, follow_symlinks=False)
    return hold_digest_identity(path)


def hold_digest_identity(path):
    pin = path.lstat()
    return pin.st_dev, pin.st_ino, pin.st_uid, pin.st_mode, pin.st_size, pin.st_mtime_ns


class KindInstallationHold:
    """Serve serial handles while the independent run owner retains the seal.

    A normal CLOSE completes only the receiving scope. Physical teardown
    remains a separate owner decision based on exact terminal evidence.
    """

    def __init__(self, artifact: bytes, expected_digest: str, require_sealed_current, *, diagnostic_scope=None,
                 window=None, require_local_current=None):
        if not 0 < len(artifact) <= MAX_ARTIFACT_BYTES:
            raise ValueError("installation artifact is outside the bounded size")
        if f"sha256:{hashlib.sha256(artifact).hexdigest()}" != expected_digest:
            raise ValueError("installation artifact differs from its owner pin")
        if (window is None) != (require_local_current is None):
            raise ValueError("a check window needs its local currentness check")
        self._artifact = bytes(artifact)
        self._require_sealed_current = require_sealed_current
        self._diagnostic_scope = diagnostic_scope
        # With a window, complete checks bracket the scope and CURRENT is a local check.
        self._window = window
        self._require_local_current = require_local_current
        self._lock = Lock()
        self._uncertain = False

    @property
    def uncertain(self) -> bool:
        """Report an issued exchange that ended without confirmed release."""
        with self._lock:
            return self._uncertain

    def _verify_held_command(self, command):
        if self._window is None:
            self._require_sealed_current()
        elif command == b"CLOSE":
            self._window.close(self._require_sealed_current)
        else:
            self._require_local_current()
            self._window.require_open()

    def serve(self, connection: socket.socket, *, idle_seconds: float = 120, stop_admission=None, on_close=None) -> None:
        """Handle one exchange. Interrupted issued scopes quarantine this owner."""
        connection.settimeout(idle_seconds)
        with self._lock, connection, connection.makefile("rb") as requests:
            if self._uncertain:
                try:
                    connection.sendall(b"UNAVAILABLE\n")
                except OSError:
                    pass
                return
            issued = False
            closed = False
            phase = "read-acquire"
            started = time.monotonic()
            try:
                if requests.readline(_MAX_ACQUIRE_BYTES) != b"ACQUIRE\n":
                    connection.sendall(b"UNAVAILABLE\n")
                    return
                phase = "verify-acquire"
                self._require_sealed_current()
                # This read is the admission decision for a fresh scope, not
                # for CURRENT/CLOSE on one that the receiver already holds.
                if stop_admission is not None and stop_admission.is_set():
                    connection.sendall(b"UNAVAILABLE\n")
                    return
                issued = True
                if self._window is not None:
                    self._window.open()
                phase = "reply-acquire"
                connection.sendall(f"OK {len(self._artifact)}\n".encode("ascii") + self._artifact)
                while True:
                    phase = "read-held-command"
                    scoped = _scoped_command(requests.readline(_MAX_COMMAND_BYTES + 1))
                    if scoped is None:
                        return
                    command, exchange_id = scoped
                    phase = f"verify-{command.decode('ascii').lower()}"
                    self._verify_held_command(command)
                    phase = f"reply-{command.decode('ascii').lower()}"
                    connection.sendall(b"OK " + command + b" " + exchange_id + b"\n")
                    if command == b"CLOSE":
                        closed = True
                        if on_close is not None:
                            on_close(exchange_id.decode("ascii"))
                        return
            except Exception as failure:  # noqa: BLE001 -- verifier failure denies the handle without leaking its inputs
                if self._diagnostic_scope is not None:
                    _LOG.warning(
                        "Installed owner hold scope=%s phase=%s error=%s issued=%s elapsed_ms=%d",
                        self._diagnostic_scope, phase, type(failure).__name__, issued,
                        int((time.monotonic() - started) * 1000),
                    )
                try:
                    connection.sendall(b"UNAVAILABLE\n")
                except OSError:
                    pass
            finally:
                if issued and not closed:
                    self._uncertain = True
                    if self._window is not None:
                        self._window.abandon()
