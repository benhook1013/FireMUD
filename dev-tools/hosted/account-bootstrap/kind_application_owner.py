"""Offline terminal contract for one modeled kind application installation."""

from threading import Lock


class KindApplicationOwnerUnavailable(RuntimeError):
    """The requested transition lacks exact evidence or is unavailable."""


def is_exact_terminal_evidence(terminal: object, operation_id: str, digest: str) -> bool:
    return (
        isinstance(terminal, tuple)
        and len(terminal) == 3
        and all(type(value) is str for value in terminal)
        and terminal[:2] == (operation_id, digest)
        and terminal[2] in ("committed", "aborted")
    )


class KindApplicationOwner:
    """Hold one generation for one operation until exact terminal evidence arrives."""

    def __init__(self, run_id: str, installation_digest: str):
        self._require_identity(run_id)
        self._require_identity(installation_digest)
        self._run_id = run_id
        self._installation_digest = installation_digest
        self._operation_id: str | None = None
        self._outcome: str | None = None
        self._cleaned = False
        self._lock = Lock()

    def acquire(self, operation_id: str) -> None:
        self._require_identity(operation_id)
        with self._lock:
            if self._operation_id is not None:
                raise KindApplicationOwnerUnavailable("installation is already bound to an operation")
            self._operation_id = operation_id

    def disconnect(self, operation_id: str) -> None:
        """Check the disconnected operation and keep its hold intact."""
        with self._lock:
            self._require_operation(operation_id)
            if self._outcome is not None:
                raise KindApplicationOwnerUnavailable("operation is already terminal")

    def record_terminal(self, operation_id: str, installation_digest: str, outcome: str) -> None:
        with self._lock:
            self._require_operation(operation_id)
            self._require_installation(installation_digest)
            if not is_exact_terminal_evidence(
                (operation_id, installation_digest, outcome), self._operation_id, self._installation_digest
            ):
                raise KindApplicationOwnerUnavailable("positive terminal outcome is required")
            if self._outcome is not None and self._outcome != outcome:
                raise KindApplicationOwnerUnavailable("terminal outcome conflicts with retained evidence")
            self._outcome = outcome

    def cleanup(self, installation_digest: str) -> dict[str, str]:
        """Consume one cleanup instruction as data for the bound terminal operation."""
        with self._lock:
            self._require_installation(installation_digest)
            if self._operation_id is None or self._outcome is None:
                raise KindApplicationOwnerUnavailable("exact terminal evidence is required for cleanup")
            if self._cleaned:
                raise KindApplicationOwnerUnavailable("cleanup instruction has already been issued")
            self._cleaned = True
            return {
                "action": "cleanup",
                "runId": self._run_id,
                "installationDigest": self._installation_digest,
                "operationId": self._operation_id,
                "outcome": self._outcome,
            }

    def _require_operation(self, operation_id: str) -> None:
        self._require_identity(operation_id)
        if self._operation_id != operation_id:
            raise KindApplicationOwnerUnavailable("operation does not match the bound installation")

    def _require_installation(self, installation_digest: str) -> None:
        self._require_identity(installation_digest)
        if self._installation_digest != installation_digest:
            raise KindApplicationOwnerUnavailable("installation digest does not match")

    @staticmethod
    def _require_identity(value: str) -> None:
        if type(value) is not str or not value.strip():
            raise KindApplicationOwnerUnavailable("a nonblank string identity is required")
