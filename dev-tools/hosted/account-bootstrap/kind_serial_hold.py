"""Serve serial fixture holds and stop only on independently verified terminal evidence."""

import os
import socket
import time
from concurrent.futures import ThreadPoolExecutor, wait
from tempfile import NamedTemporaryFile
from threading import Timer

from kind_installation_hold import private_hold_socket


class TerminalHoldUnavailable(RuntimeError):
    """No exact independently verified terminal outcome was obtained."""


def _interrupt(connection):
    try:
        connection.shutdown(socket.SHUT_RDWR)
    except OSError:
        pass


def serve_until_terminal(path, hold, *, operation_id, digest, verify_terminal, total_seconds=120, idle_seconds=5):
    """Return exact terminal evidence, without authorizing or performing teardown.

    verify_terminal is a trusted owner-side bounded read, never a client report.
    A clean CLOSE ends only one receiver scope and not this listener.
    """
    _require_bounds(operation_id, digest, total_seconds, idle_seconds)
    with private_hold_socket(path) as listener:
        return _serve_serial(listener, hold, operation_id, digest, verify_terminal, total_seconds, idle_seconds)


def serve_bound_until_terminal(
    listener, hold, *, operation_id, digest, verify_terminal, total_seconds=120, idle_seconds=5
):
    """Serve the same private listener that the run owner verified before sealing.

    The caller holds the private listener context and verifies its exact inode
    with the rest of the installed bindings before supplying the sealed hold.
    """
    _require_bounds(operation_id, digest, total_seconds, idle_seconds)
    return _serve_serial(listener, hold, operation_id, digest, verify_terminal, total_seconds, idle_seconds)


def serve_late_pinned_installation(
    path, custody, artifact, *, operation_id, digest, verify_installation, verify_terminal,
    total_seconds=120, idle_seconds=5,
):
    """Release World only after the independent installer seals the bound listener."""
    _require_bounds(operation_id, digest, total_seconds, idle_seconds)
    pin = path.with_name("expected-digest")
    if os.path.lexists(pin):
        raise TerminalHoldUnavailable("World installation pin already exists")
    with private_hold_socket(path) as listener:
        directory = path.parent.lstat()
        entry = path.lstat()
        pin_identity = None

        def require_bound_listener():
            if not (
                os.path.samestat(directory, path.parent.lstat())
                and os.path.samestat(entry, path.lstat())
            ):
                raise TerminalHoldUnavailable("World installation socket backing changed")
            if pin_identity is not None and _pin_identity(pin) != pin_identity:
                raise TerminalHoldUnavailable("World installation pin changed")

        def verify_current():
            require_bound_listener()
            verify_installation(artifact, path)
            require_bound_listener()

        hold = custody.seal(operation_id, artifact, verify_current, installation_digest=digest)
        pin_identity = _publish_pin(pin, digest)

        # Currentness gates socket scopes, not the independently authenticated
        # terminal proof. The exact tuple can end a quarantined hold without
        # reviving it or granting teardown; custody checks cleanup separately.
        return serve_bound_until_terminal(
            listener, hold, operation_id=operation_id, digest=digest, verify_terminal=verify_terminal,
            total_seconds=total_seconds, idle_seconds=idle_seconds,
        )


def _publish_pin(path, digest):
    # World must see the complete record at once, and an existing pin is never replaced.
    with NamedTemporaryFile(dir=path.parent) as pending:
        pending.write((digest + "\n").encode("ascii"))
        pending.flush()
        os.fchmod(pending.fileno(), 0o400)
        os.fsync(pending.fileno())
        os.link(pending.name, path, follow_symlinks=False)
    return _pin_identity(path)


def _pin_identity(path):
    pin = path.lstat()
    return pin.st_dev, pin.st_ino, pin.st_uid, pin.st_mode, pin.st_size, pin.st_mtime_ns


def _require_bounds(operation_id, digest, total, idle):
    if not 0 < idle <= total <= 900 or not operation_id or not digest:
        raise ValueError("bounded hold and an exact operation identity are required")


def _observe_terminal(verify_terminal, operation_id, digest, deadline):
    if time.monotonic() >= deadline:
        return None
    terminal = verify_terminal()
    if time.monotonic() >= deadline or terminal is None:
        return None
    if (
        not isinstance(terminal, tuple)
        or len(terminal) != 3
        or terminal[:2] != (operation_id, digest)
        or terminal[2] not in ("committed", "aborted")
    ):
        raise TerminalHoldUnavailable("terminal evidence does not match the held operation")
    return terminal


def _serve_serial(listener, hold, operation_id, digest, verify_terminal, total, idle):
    deadline = time.monotonic() + total
    # Join the sole receiver worker before its socket or custody goes out of scope.
    # Socket interruption bounds exchanges, not a verifier doing external I/O.
    with ThreadPoolExecutor(max_workers=1, thread_name_prefix="kind-hold-receiver") as executor:
        while time.monotonic() < deadline:
            terminal = _observe_terminal(verify_terminal, operation_id, digest, deadline)
            if terminal is not None:
                return terminal
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                break
            listener.settimeout(min(idle, 0.25, remaining / 2))
            try:
                connection, _ = listener.accept()
            except TimeoutError:
                continue
            with connection:
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    break
                timer = Timer(remaining, _interrupt, args=(connection,))
                timer.daemon = True
                timer.start()
                receiver = executor.submit(hold.serve, connection, idle_seconds=min(idle, remaining))
                try:
                    while terminal is None:
                        remaining = deadline - time.monotonic()
                        if remaining <= 0 or wait((receiver,), timeout=min(0.025, remaining)).done:
                            break
                        terminal = _observe_terminal(verify_terminal, operation_id, digest, deadline)
                finally:
                    try:
                        # Terminal evidence does not cancel an active scope.
                        receiver.result()
                    finally:
                        timer.cancel()
                if terminal is not None:
                    return terminal
    raise TerminalHoldUnavailable("no exact terminal evidence before the fixture hold deadline")
