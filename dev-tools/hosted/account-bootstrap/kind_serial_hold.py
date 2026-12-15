"""Serve serial fixture holds and stop only on independently verified terminal evidence."""

import socket
import time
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


def _require_bounds(operation_id, digest, total, idle):
    if not 0 < idle <= total <= 900 or not operation_id or not digest:
        raise ValueError("bounded hold and an exact operation identity are required")


def _serve_serial(listener, hold, operation_id, digest, verify_terminal, total, idle):
    deadline = time.monotonic() + total
    while time.monotonic() < deadline:
        terminal = verify_terminal()
        remaining = deadline - time.monotonic()
        if remaining <= 0:
            break
        if terminal is not None:
            if (
                not isinstance(terminal, tuple)
                or len(terminal) != 3
                or terminal[:2]
                != (
                    operation_id,
                    digest,
                )
                or terminal[2] not in ("committed", "aborted")
            ):
                raise TerminalHoldUnavailable("terminal evidence does not match the held operation")
            return terminal
        listener.settimeout(min(idle, remaining))
        try:
            connection, _ = listener.accept()
        except TimeoutError:
            continue
        with connection:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                break
            # A chatty connection must not renew the overall hold deadline.
            timer = Timer(remaining, _interrupt, args=(connection,))
            timer.daemon = True
            timer.start()
            try:
                hold.serve(connection, idle_seconds=min(idle, remaining))
            finally:
                timer.cancel()
    raise TerminalHoldUnavailable("no exact terminal evidence before the fixture hold deadline")
