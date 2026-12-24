"""Serve serial fixture holds and stop only on independently verified terminal evidence."""

import os
import socket
import time
from concurrent.futures import ThreadPoolExecutor, wait
from contextlib import contextmanager
from contextvars import ContextVar, copy_context
from threading import Event, Timer

from kind_application_owner import is_exact_terminal_evidence
from kind_installation_hold import hold_digest_identity, private_hold_socket, publish_hold_digest

_CURRENT_DEADLINE = ContextVar("fixture_current_owner_deadline", default=None)
_POST_OPEN_RECEIVER = ContextVar("fixture_post_open_receiver", default=None)


def post_open_read_deadline():
    context = _POST_OPEN_RECEIVER.get()
    return context[0] if context is not None else None


def current_read_deadline():
    deadlines = [value for value in (_CURRENT_DEADLINE.get(), post_open_read_deadline()) if value is not None]
    return min(deadlines) if deadlines else None


def current_read_seconds(cap):
    cap = post_open_read_seconds(cap)
    deadline = current_read_deadline()
    if deadline is None:
        return cap
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise TerminalHoldUnavailable("native CURRENT read exceeded the fixture hold deadline")
    return min(cap, remaining)


def parallel_current_reads(**reads):
    """Collect independent owner facts under the caller's existing observation deadlines."""
    with ThreadPoolExecutor(max_workers=4, thread_name_prefix="fixture-owner-read") as workers:
        pending = {
            name: workers.submit(copy_context().run, read)
            for name, read in reads.items()
        }
        try:
            return {name: future.result() for name, future in pending.items()}
        finally:
            for future in pending.values():
                future.cancel()


def _serve_current(hold, connection, idle_seconds, deadline, **admission):
    token = _CURRENT_DEADLINE.set(deadline)
    try:
        hold.serve(connection, idle_seconds=idle_seconds, **admission)
    finally:
        _CURRENT_DEADLINE.reset(token)


class TerminalHoldUnavailable(RuntimeError):
    """No exact independently verified terminal outcome was obtained."""


def terminal_read_seconds(deadline, cap):
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise TerminalHoldUnavailable("native terminal read exceeded the fixture hold deadline")
    return min(cap, remaining)


def post_open_read_seconds(cap):
    """Keep installed read phases inside their ordinary post-OPEN receiver lifetime."""
    context = _POST_OPEN_RECEIVER.get()
    if context is None:
        return cap
    deadline, receiver = context
    if receiver.done():
        receiver.result()
        raise TerminalHoldUnavailable("World receiver stopped before held-client checks completed")
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise TerminalHoldUnavailable("World receiver deadline elapsed before held-client check")
    return min(cap, remaining)


def bind_post_open_owner_read(read):
    """Carry the exact receiver lifetime into subsequent owner-reader threads."""
    context = _POST_OPEN_RECEIVER.get()
    if context is None:
        return read

    def bounded_read(*args, **kwargs):
        token = _POST_OPEN_RECEIVER.set(context)
        try:
            post_open_read_seconds(float("inf"))
            result = read(*args, **kwargs)
            post_open_read_seconds(float("inf"))
            return result
        finally:
            _POST_OPEN_RECEIVER.reset(token)

    return bounded_read


def _check_post_open_clients(callback, terminal, deadline, receiver, finished):
    token = _POST_OPEN_RECEIVER.set((deadline, receiver))
    try:
        callback(terminal)
    finally:
        finished.set()
        _POST_OPEN_RECEIVER.reset(token)


def _interrupt(connection):
    try:
        connection.shutdown(socket.SHUT_RDWR)
    except OSError:
        pass


@contextmanager
def bound_post_open_socket(connection):
    """Interrupt only this owned socket at the absolute post-OPEN deadline."""
    if post_open_read_deadline() is None:
        yield
        return
    if connection is None:
        raise TerminalHoldUnavailable("no owned socket for post-OPEN deadline")
    remaining = post_open_read_seconds(float("inf"))
    timer = Timer(remaining, _interrupt, args=(connection,))
    timer.daemon = True
    timer.start()
    try:
        yield
    finally:
        # Cancellation alone can race an already-started callback. Join before
        # the caller releases this exact socket so no late callback escapes.
        timer.cancel()
        timer.join()


def serve_until_terminal(path, hold, *, operation_id, digest, verify_terminal, total_seconds=120, idle_seconds=5):
    """Return exact terminal evidence, without authorizing or performing teardown.

    verify_terminal is a trusted owner-side bounded read, never a client report.
    A clean CLOSE ends only one receiver scope and not this listener.
    """
    _require_bounds(operation_id, digest, total_seconds, idle_seconds)
    with private_hold_socket(path) as listener:
        return _serve_serial(listener, hold, operation_id, digest, verify_terminal, total_seconds, idle_seconds)


def serve_bound_until_terminal(
    listener, hold, *, operation_id, digest, verify_terminal, total_seconds=120, idle_seconds=5,
    terminal_deadline=False, current_deadline=False, stop_admission=None, _end_by=None,
):
    """Serve the same private listener that the run owner verified before sealing.

    The caller holds the private listener context and verifies its exact inode
    with the rest of the installed bindings before supplying the sealed hold.
    """
    _require_bounds(operation_id, digest, total_seconds, idle_seconds)
    return _serve_serial(listener, hold, operation_id, digest, verify_terminal, total_seconds, idle_seconds,
                         terminal_deadline=terminal_deadline, current_deadline=current_deadline,
                         stop_admission=stop_admission, end_by=_end_by)


def serve_late_pinned_installation(
    path, custody, artifact, *, operation_id, digest, verify_installation, verify_terminal,
    total_seconds=120, idle_seconds=5, after_terminal=None, after_receiver=None, terminal_deadline=False,
    post_open_seconds=None, before_publication=None,
):
    """Release World only after the independent installer seals the bound listener."""
    _require_bounds(operation_id, digest, total_seconds, idle_seconds)
    post_open_seconds = total_seconds if post_open_seconds is None else post_open_seconds
    _require_bounds(operation_id, digest, post_open_seconds, idle_seconds)
    if after_receiver is not None and after_terminal is None:
        raise ValueError("Post-receiver work requires a bounded post-OPEN continuation")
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
            if pin_identity is not None and hold_digest_identity(pin) != pin_identity:
                raise TerminalHoldUnavailable("World installation pin changed")

        def verify_current():
            require_bound_listener()
            verify_installation(artifact, path)
            require_bound_listener()

        hold = custody.seal(operation_id, artifact, verify_current, installation_digest=digest)
        # The bound listener and the exclusive installation are verified, but World
        # has not received the late pin. Transfer cleanup custody before publishing,
        # even if publication subsequently fails with an unknown outcome.
        if before_publication is not None:
            before_publication()
        pin_identity = publish_hold_digest(pin, digest)

        # An independently authenticated terminal result may end quarantine.
        # Offering another protected World operation still requires current custody.
        terminal = serve_bound_until_terminal(
            listener, hold, operation_id=operation_id, digest=digest, verify_terminal=verify_terminal,
            total_seconds=total_seconds, idle_seconds=idle_seconds, terminal_deadline=terminal_deadline,
            current_deadline=terminal_deadline,
        )
        if after_terminal is not None:
            custody.require_current()
            # First OPEN is not the end of the owner's protected World operations.
            with custody.track_post_open_world_hold(hold):
                finished = Event()
                post_open_deadline = time.monotonic() + post_open_seconds
                with ThreadPoolExecutor(max_workers=1, thread_name_prefix="kind-world-hold") as executor:
                    receiver = executor.submit(
                        serve_bound_until_terminal,
                        listener, hold, operation_id=operation_id, digest=digest,
                        verify_terminal=lambda: terminal if finished.is_set() else None,
                        current_deadline=True, stop_admission=finished,
                        total_seconds=post_open_seconds, idle_seconds=idle_seconds, _end_by=post_open_deadline,
                    )
                    try:
                        _check_post_open_clients(after_terminal, terminal, post_open_deadline, receiver, finished)
                    finally:
                        # Receiver settlement remains authoritative even when the client callback fails.
                        receiver.result()
                        if hold.uncertain:
                            raise TerminalHoldUnavailable("World did not release an issued installation hold")
            custody.require_current()
            # Keep the same installation sealed through the separate owner stage.
            if after_receiver is not None:
                after_receiver(terminal)
                custody.require_current()
        return terminal


def _require_bounds(operation_id, digest, total, idle):
    if not 0 < idle <= total <= 900 or not operation_id or not digest:
        raise ValueError("bounded hold and an exact operation identity are required")


def _observe_terminal(verify_terminal, operation_id, digest, deadline, *, terminal_deadline=False):
    if time.monotonic() >= deadline:
        return None
    terminal = verify_terminal(deadline) if terminal_deadline else verify_terminal()
    if time.monotonic() >= deadline or terminal is None:
        return None
    if not is_exact_terminal_evidence(terminal, operation_id, digest):
        raise TerminalHoldUnavailable("terminal evidence does not match the held operation")
    return terminal


def _serve_serial(
    listener, hold, operation_id, digest, verify_terminal, total, idle, *,
    terminal_deadline=False, current_deadline=False, stop_admission=None, end_by=None,
):
    deadline = end_by if end_by is not None else time.monotonic() + total
    # Join the sole receiver worker before its socket or custody goes out of scope.
    # Socket interruption bounds exchanges, not a verifier doing external I/O.
    with ThreadPoolExecutor(max_workers=1, thread_name_prefix="kind-hold-receiver") as executor:
        while time.monotonic() < deadline:
            terminal = _observe_terminal(verify_terminal, operation_id, digest, deadline, terminal_deadline=terminal_deadline)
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
                if stop_admission is not None and stop_admission.is_set():
                    continue
                remaining = deadline - time.monotonic()
                if remaining <= 0:
                    break
                timer = Timer(remaining, _interrupt, args=(connection,))
                timer.daemon = True
                timer.start()
                admission = {} if stop_admission is None else {'stop_admission': stop_admission}
                if terminal_deadline or current_deadline:
                    receiver = executor.submit(_serve_current, hold, connection, min(idle, remaining), deadline, **admission)
                else:
                    receiver = executor.submit(hold.serve, connection, idle_seconds=min(idle, remaining), **admission)
                try:
                    while terminal is None:
                        remaining = deadline - time.monotonic()
                        if remaining <= 0 or wait((receiver,), timeout=min(0.025, remaining)).done:
                            break
                        terminal = _observe_terminal(verify_terminal, operation_id, digest, deadline, terminal_deadline=terminal_deadline)
                finally:
                    try:
                        # Terminal evidence does not cancel an active scope.
                        receiver.result()
                    finally:
                        timer.cancel()
                if terminal is not None:
                    return terminal
    raise TerminalHoldUnavailable("no exact terminal evidence before the fixture hold deadline")
