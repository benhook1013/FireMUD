import hashlib
import json
import os
import socket
import unittest
from collections import namedtuple
from contextlib import nullcontext
from hashlib import sha256
from io import BytesIO
from itertools import chain, repeat
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Event
from unittest.mock import Mock, patch
from uuid import UUID

from kind_application_custody import FixtureCustodyUnavailable, FixtureInstallationCustody
from kind_first_open_lifecycle import read_committed_first_open
from kind_installation_hold import KindInstallationHold, private_hold_socket
from kind_serial_hold import (
    TerminalHoldUnavailable,
    _observe_terminal,
    _serve_serial,
    current_read_seconds,
    serve_bound_until_terminal,
    serve_late_pinned_installation,
    terminal_read_seconds,
)


def _socket_test_directory():
    # Keep the AF_UNIX path short without sharing a socket directory.
    return TemporaryDirectory(prefix="fm-", dir="/tmp" if os.name == "posix" else None)


class Listener:
    def __init__(self, *connections):
        self.connections = iter(connections)

    def settimeout(self, value):
        self.timeout = value

    def accept(self):
        try:
            return next(self.connections), None
        except StopIteration:
            raise TimeoutError from None


class Hold:
    def __init__(self):
        self.scopes = []

    def serve(self, connection, *, idle_seconds):
        self.scopes.append(connection.enter_result)


class SerialHoldTest(unittest.TestCase):
    def test_observes_terminal_during_live_scope_before_return(self):
        entered = Event()
        observed = Event()
        ended = Event()
        exact = ("op", "digest", "committed")

        class LiveHold:
            def serve(self, connection, *, idle_seconds):
                entered.set()
                if not observed.wait(1):
                    raise AssertionError("owner stopped observing while receiver was active")
                ended.set()

        def observe():
            if not entered.is_set():
                return None
            self.assertFalse(ended.is_set())
            observed.set()
            return exact

        self.assertEqual(
            _serve_serial(Listener(nullcontext()), LiveHold(), "op", "digest", observe, 2, 0.25),
            exact,
        )
        self.assertTrue(ended.is_set())

    def test_terminal_evidence_requires_plain_strings_for_every_field(self):
        class StringValue(str):
            pass

        exact = ("op", "digest", "committed")
        for index in range(len(exact)):
            terminal = tuple(StringValue(value) if index == i else value for i, value in enumerate(exact))
            with (
                self.subTest(index=index),
                self.assertRaisesRegex(TerminalHoldUnavailable, "terminal evidence does not match"),
            ):
                _serve_serial(Listener(), Hold(), "op", "digest", lambda value=terminal: value, 1, 0.25)
        self.assertEqual(
            _serve_serial(Listener(), Hold(), "op", "digest", lambda: exact, 1, 0.25),
            exact,
        )

    def test_terminal_evidence_distinguishes_plain_tuple_from_named_tuple(self):
        Terminal = namedtuple("Terminal", "operation_id digest outcome")
        exact = ("op", "digest", "committed")
        with self.assertRaisesRegex(TerminalHoldUnavailable, "terminal evidence does not match"):
            _serve_serial(Listener(), Hold(), "op", "digest", lambda: Terminal(*exact), 1, 0.25)
        self.assertEqual(
            _serve_serial(Listener(), Hold(), "op", "digest", lambda: exact, 1, 0.25),
            exact,
        )

    def test_completion_while_accepting_does_not_dispatch_a_new_scope(self):
        finished = Event()
        exact = ("op", "digest", "committed")

        class CompletingListener(Listener):
            def accept(self):
                finished.set()
                return super().accept()

        hold = Hold()
        self.assertEqual(
            _serve_serial(
                CompletingListener(nullcontext()), hold, "op", "digest",
                lambda: exact if finished.is_set() else None, 2, 0.25,
                stop_admission=finished,
            ),
            exact,
        )
        self.assertEqual(hold.scopes, [])

    def test_completion_stops_fresh_scope_but_drains_issued_scope(self):
        artifact = b"ordinary inert fixture bytes"
        digest = "sha256:" + sha256(artifact).hexdigest()
        challenge = b"0" * 31 + b"1"

        def run_case(finish_during_verification):
            finished = Event()
            replies = []

            class ScriptedConnection(nullcontext):
                def settimeout(self, value):
                    pass

                def makefile(self, mode):
                    return BytesIO(b"ACQUIRE\nCURRENT " + challenge + b"\nCLOSE " + challenge + b"\n")

                def sendall(self, reply):
                    replies.append(reply)
                    if not finish_during_verification and reply.startswith(b"OK "):
                        finished.set()

            def require_current():
                if finish_during_verification:
                    finished.set()

            hold = KindInstallationHold(artifact, digest, require_current)
            hold.serve(ScriptedConnection(), stop_admission=finished)
            self.assertTrue(finished.is_set())
            self.assertFalse(hold.uncertain)
            expected = [b"UNAVAILABLE\n"] if finish_during_verification else [
                f"OK {len(artifact)}\n".encode() + artifact,
                b"OK CURRENT " + challenge + b"\n",
                b"OK CLOSE " + challenge + b"\n",
            ]
            self.assertEqual(replies, expected)

        for finish_during_verification in (True, False):
            with self.subTest(finish_during_verification=finish_during_verification):
                run_case(finish_during_verification)

    def test_two_clean_scopes_on_one_listener_then_exact_terminal(self):
        artifact = b"exact inert fixture bytes"
        digest = "sha256:" + hashlib.sha256(artifact).hexdigest()
        exact = ("op", digest, "committed")
        committed = Event()

        class ScriptedConnection:
            def __init__(self, challenge, on_close=None):
                self.challenge = challenge
                self.on_close = on_close
                self.replies = []

            def __enter__(self):
                return self

            def __exit__(self, *_):
                return False

            def settimeout(self, value):
                pass

            def makefile(self, mode):
                return BytesIO(b"ACQUIRE\nCURRENT " + self.challenge + b"\nCLOSE " + self.challenge + b"\n")

            def sendall(self, reply):
                self.replies.append(reply)
                if reply.startswith(b"OK CLOSE ") and self.on_close is not None:
                    self.on_close()

        register = ScriptedConnection(b"0" * 31 + b"1")
        launch = ScriptedConnection(b"0" * 31 + b"2", committed.set)
        hold = KindInstallationHold(artifact, digest, lambda: None)
        self.assertEqual(
            _serve_serial(
                Listener(register, launch),
                hold,
                "op",
                digest,
                lambda: exact if committed.is_set() else None,
                3,
                1,
            ),
            exact,
        )
        for scope in (register, launch):
            self.assertEqual(
                scope.replies,
                [
                    f"OK {len(artifact)}\n".encode() + artifact,
                    b"OK CURRENT " + scope.challenge + b"\n",
                    b"OK CLOSE " + scope.challenge + b"\n",
                ],
            )

    def test_uses_the_open_listener_after_the_owner_seals_its_inode(self):
        exact = ("op", "digest", "committed")
        with _socket_test_directory() as directory:
            path = Path(directory).resolve() / "installation.sock"
            with private_hold_socket(path) as listener:
                sealed_inode = path.lstat().st_ino

                outcomes = iter((None, exact))

                def verify_terminal():
                    self.assertEqual(path.lstat().st_ino, sealed_inode)
                    return next(outcomes)

                with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as receiver:
                    receiver.connect(str(path))
                    hold = Hold()
                    with patch.object(hold, "serve") as served:
                        self.assertEqual(
                            serve_bound_until_terminal(
                                listener,
                                hold,
                                operation_id="op",
                                digest="digest",
                                verify_terminal=verify_terminal,
                            ),
                            exact,
                        )
                        served.assert_called_once()
                self.assertEqual(path.lstat().st_ino, sealed_inode)
            self.assertFalse(path.exists())

    def test_quarantine_still_returns_only_exact_independent_terminal_proof(self):
        artifact = b"fixture evidence"
        digest = "sha256:" + hashlib.sha256(artifact).hexdigest()
        exact = ("operation", digest, "aborted")
        for proof in (exact, ("different-operation", digest, "aborted")):
            with self.subTest(proof=proof):
                self._assert_quarantine_terminal(artifact, digest, exact, proof)

    def _assert_quarantine_terminal(self, artifact, digest, exact, proof):
        with TemporaryDirectory() as directory:
            path = Path(directory) / "installation.sock"
            custody = FixtureInstallationCustody("run", digest)
            reads = iter((True, False))
            cleanups = []

            def verify_installation(_artifact, _path):
                if not next(reads):
                    raise FixtureCustodyUnavailable("fixture no longer current")

            def read_terminal():
                with self.assertRaisesRegex(FixtureCustodyUnavailable, "fixture no longer current"):
                    custody.require_current()
                self.assertEqual(path.with_name("expected-digest").read_bytes(), (digest + "\n").encode("ascii"))
                return proof

            def serve():
                # Only the socket transport is substituted. The seal, pin,
                # terminal validation, and cleanup custody are the real ones.
                path.touch()
                with patch("kind_serial_hold.private_hold_socket", return_value=nullcontext(Listener())):
                    return serve_late_pinned_installation(
                        path, custody, artifact, operation_id=exact[0], digest=digest,
                        verify_installation=verify_installation, verify_terminal=read_terminal,
                    )

            if proof == exact:
                self.assertEqual(serve(), exact)
            else:
                with self.assertRaisesRegex(TerminalHoldUnavailable, "does not match"):
                    serve()

            with self.assertRaisesRegex(FixtureCustodyUnavailable, "not held"):
                custody.require_current()
            self.assertFalse(cleanups)
            with self.assertRaisesRegex(FixtureCustodyUnavailable, "exact terminal evidence"):
                custody.cleanup(lambda: ("different-operation", digest, "aborted"), lambda: cleanups.append(True))
            self.assertFalse(cleanups)
            if proof == exact:
                custody.cleanup(lambda: exact, lambda: cleanups.append(True))
                self.assertEqual(cleanups, [True])

    def test_terminal_is_observed_without_another_receiver_before_deadline(self):
        now = 0.0
        exact = ("op", "digest", "committed")

        class IdleListener(Listener):
            def accept(self):
                nonlocal now
                now += self.timeout
                raise TimeoutError

        def read_terminal():
            return exact if now >= 4.1 else None

        with patch("kind_serial_hold.time.monotonic", side_effect=lambda: now):
            self.assertEqual(_serve_serial(IdleListener(), Hold(), "op", "digest", read_terminal, 5, 5), exact)
        self.assertLess(now, 5)

    def test_no_or_wrong_terminal_never_returns_cleanup_evidence(self):
        for invalid in (False, ("other", "digest", "committed"), ("op", "digest", "open")):
            with self.subTest(invalid=invalid), self.assertRaises(TerminalHoldUnavailable):
                _serve_serial(Listener(), Hold(), "op", "digest", lambda value=invalid: value, 3, 1)
        with (
            patch("kind_serial_hold.time") as clock,
            self.assertRaises(TerminalHoldUnavailable),
        ):
            clock.monotonic.side_effect = chain((0, 0, 0, 0), repeat(4))
            _serve_serial(Listener(), Hold(), "op", "digest", lambda: None, 3, 1)

    def test_preserves_the_verified_world_socket_through_the_post_open_continuation(self):
        artifact = b"exact installed fixture bytes"
        digest = "sha256:" + sha256(artifact).hexdigest()
        exact = ("op", digest, "committed")
        custody = FixtureInstallationCustody("run")
        with _socket_test_directory() as directory:
            path = Path(directory).resolve() / "installation.sock"
            seen = []

            def verify_installation(observed, socket_path):
                self.assertEqual(observed, artifact)
                self.assertEqual(socket_path, path)
                seen.append(path.lstat().st_ino)

            def continue_after_open(outcome):
                self.assertEqual(outcome, exact)
                custody.require_current()
                self.assertEqual(path.lstat().st_ino, seen[0])
                with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as receiver:
                    receiver.settimeout(2)
                    receiver.connect(str(path))
                    with receiver.makefile("rb") as stream:
                        receiver.sendall(b"ACQUIRE\n")
                        self.assertEqual(stream.readline(), f"OK {len(artifact)}\n".encode())
                        self.assertEqual(stream.read(len(artifact)), artifact)
                        current = b"0" * 31 + b"1"
                        close = b"0" * 31 + b"2"
                        receiver.sendall(b"CURRENT " + current + b"\n")
                        self.assertEqual(stream.readline(), b"OK CURRENT " + current + b"\n")
                        receiver.sendall(b"CLOSE " + close + b"\n")
                        self.assertEqual(stream.readline(), b"OK CLOSE " + close + b"\n")

            self.assertEqual(serve_late_pinned_installation(
                path, custody, artifact, operation_id="op", digest=digest,
                verify_installation=verify_installation, verify_terminal=lambda: exact,
                after_terminal=continue_after_open,
            ), exact)
            self.assertGreaterEqual(len(seen), 3)
            self.assertFalse(path.exists())


    def test_handoff_stays_before_publication_and_after_seal(self):
        artifact = b"exact installed fixture"
        digest = "sha256:" + sha256(artifact).hexdigest()
        for phase in ("seal", "publish", "serve"):
            with self.subTest(phase=phase), _socket_test_directory() as directory:
                path = Path(directory).resolve() / "installation.sock"
                pin = path.with_name("expected-digest")
                path.touch()  # Inert listener backing; no socket or owner dispatch.
                custody = FixtureInstallationCustody("run")
                failure = ValueError("controlled " + phase + " failure")
                seen = []

                def verify_installation(*_args, pin=pin, seen=seen, phase=phase, failure=failure):
                    self.assertFalse(pin.exists())
                    seen.append("seal")
                    if phase == "seal":
                        raise failure

                def handoff(pin=pin, seen=seen):
                    self.assertFalse(pin.exists())
                    seen.append("handoff")

                def publish(*_args, seen=seen, phase=phase, failure=failure):
                    self.assertEqual(seen, ["seal", "handoff"])
                    seen.append("publish")
                    if phase == "publish":
                        raise failure

                def serve(*_args, seen=seen, failure=failure, **_kwargs):
                    seen.append("serve")
                    raise failure

                with (
                    patch("kind_serial_hold.private_hold_socket", return_value=nullcontext(Mock())),
                    patch("kind_serial_hold.publish_hold_digest", side_effect=publish),
                    patch("kind_serial_hold.serve_bound_until_terminal", side_effect=serve),
                    self.assertRaises(ValueError) as raised,
                ):
                    serve_late_pinned_installation(
                        path, custody, artifact, operation_id="op", digest=digest,
                        verify_installation=verify_installation, verify_terminal=Mock(),
                        before_publication=handoff,
                    )
                if phase == "seal":
                    self.assertEqual(seen, ["seal"])
                    self.assertIs(raised.exception, failure)
                else:
                    self.assertEqual(seen, ["seal", "handoff", "publish"]
                                     + (["serve"] if phase == "serve" else []))
                    self.assertIs(raised.exception, failure)

    def test_post_receiver_owner_stage_stays_in_sealed_custody(self):
        artifact = b"exact installed fixture"
        digest = "sha256:" + sha256(artifact).hexdigest()
        first_open = ("op", digest, "committed")
        custody = FixtureInstallationCustody("run")
        with _socket_test_directory() as directory:
            path = Path(directory).resolve() / "installation.sock"
            seen = []
            current = True

            def verify_installation(_, observed_path):
                self.assertEqual(observed_path, path)
                self.assertTrue(path.exists())
                self.assertTrue(current, "owner changed")

            def players(terminal):
                seen.append(("players", terminal))

            def finish(terminal):
                self.assertEqual(seen, [("players", first_open)])
                self.assertEqual(terminal, first_open)
                custody.require_current()
                self.assertTrue(path.exists())
                seen.append(("owner", terminal))

            def native_terminal(deadline):
                self.assertGreater(terminal_read_seconds(deadline, 120), 0)
                return first_open

            with patch("kind_serial_hold.serve_bound_until_terminal",
                       wraps=serve_bound_until_terminal) as stages:
                self.assertEqual(serve_late_pinned_installation(
                    path, custody, artifact, operation_id="op", digest=digest,
                    verify_installation=verify_installation, verify_terminal=native_terminal,
                    after_terminal=players, after_receiver=finish, terminal_deadline=True,
                ), first_open)
            initial, continuation = (call.kwargs for call in stages.call_args_list)
            self.assertTrue(initial["terminal_deadline"])
            self.assertTrue(continuation["current_deadline"])
            self.assertFalse(continuation.get("terminal_deadline", False))
            self.assertEqual(seen, [("players", first_open), ("owner", first_open)])
            self.assertFalse(path.exists())

    def test_failed_post_open_receiver_never_starts_owner_stage(self):
        owner_stage = Mock()
        artifact = b"exact installed fixture"
        digest = "sha256:" + sha256(artifact).hexdigest()
        first_open = ("op", digest, "committed")
        custody = FixtureInstallationCustody("run")
        with _socket_test_directory() as directory:
            path = Path(directory).resolve() / "installation.sock"
            with (
                patch("kind_serial_hold.serve_bound_until_terminal",
                      side_effect=[first_open, TerminalHoldUnavailable("receiver did not finish")]),
                self.assertRaisesRegex(TerminalHoldUnavailable, "receiver did not finish"),
            ):
                serve_late_pinned_installation(
                    path, custody, artifact, operation_id="op", digest=digest,
                    verify_installation=lambda *_: None, verify_terminal=lambda: first_open,
                    after_terminal=lambda _: None,
                    after_receiver=owner_stage,
                )
            owner_stage.assert_not_called()

    def test_owner_failure_or_currentness_loss_never_returns_terminal_success(self):
        artifact = b"exact installed fixture"
        digest = "sha256:" + sha256(artifact).hexdigest()
        first_open = ("op", digest, "committed")
        def check_case(case):
            with _socket_test_directory() as directory:
                path = Path(directory).resolve() / "installation.sock"
                custody = FixtureInstallationCustody("run")
                current = True
                owner_started = False

                def verify_installation(*_):
                    if not current:
                        raise ValueError("owner changed")

                def players(_):
                    nonlocal current
                    if case == "before owner":
                        current = False

                def finish(_):
                    nonlocal current, owner_started
                    owner_started = True
                    if case == "missing terminal":
                        raise ValueError("no authoritative terminal readback")
                    current = False

                with self.assertRaisesRegex(ValueError, "owner changed|terminal readback"):
                    serve_late_pinned_installation(
                        path, custody, artifact, operation_id="op", digest=digest,
                        verify_installation=verify_installation, verify_terminal=lambda: first_open,
                        after_terminal=players, after_receiver=finish,
                    )
                self.assertEqual(owner_started, case != "before owner")
                self.assertFalse(path.exists())

        for case in ("before owner", "during owner", "missing terminal"):
            with self.subTest(case=case):
                check_case(case)


class NativeTerminalDeadlineTest(unittest.TestCase):
    def test_continuation_binds_current_without_changing_completion_signature(self):
        exact = ("op", "digest", "committed")
        reads = []

        class ContinuingHold:
            def serve(self, connection, *, idle_seconds):
                reads.append(current_read_seconds(15))

        def finished():
            return exact if reads else None

        self.assertEqual(serve_bound_until_terminal(
            Listener(nullcontext()), ContinuingHold(), operation_id="op", digest="digest",
            verify_terminal=finished, total_seconds=2, idle_seconds=0.25,
            current_deadline=True,
        ), exact)
        self.assertEqual(len(reads), 1)
        self.assertGreater(reads[0], 0)
        self.assertLessEqual(reads[0], 2)
        self.assertEqual(current_read_seconds(15), 15)

    def test_exact_two_owner_reads_share_one_budget(self):
        self.qualify((2, 3, 18, 19), [15, 2], expired=False)

    def test_expiry_refuses_before_launching_second_owner_read(self):
        self.qualify((2, 3, 20), [15], expired=True)

    def qualify(self, ticks, budgets, *, expired):
        op = UUID("11111111-1111-4111-8111-111111111111")
        digest = "sha256:" + "1" * 64
        calls = []

        def verify(deadline):
            def read(owner, _statement, _bindings):
                seconds = terminal_read_seconds(deadline, 15)
                calls.append((owner, seconds))
                return json.dumps([str(op)] * 5 + [1, 1, 2, digest])

            return read_committed_first_open(read, op, digest)

        with patch("kind_serial_hold.time.monotonic", side_effect=ticks):
            if expired:
                with self.assertRaises(TerminalHoldUnavailable):
                    _observe_terminal(verify, str(op), digest, 20, terminal_deadline=True)
            else:
                self.assertEqual(
                    _observe_terminal(verify, str(op), digest, 20, terminal_deadline=True),
                    (str(op), digest, "committed"),
                )
        self.assertEqual(calls, list(zip(("world-management-service", "game-session-service"), budgets,
                                         strict=False)))


if __name__ == "__main__":
    unittest.main()
