"""Exercise the installed issuer hold's exact capability and current storage checks."""

import hashlib
import io
import json
import os
import socket
import struct
import sys
import tempfile
import unittest
from dataclasses import replace
from pathlib import Path
from threading import Thread
from unittest.mock import Mock, patch
from uuid import UUID

sys.path.insert(0, str(Path(__file__).resolve().parent / "installed-smoke"))

import kind_coordination_native
import kind_installed_issuer_storage
import kind_live_coordination_owner
import kind_native_backing
import kind_serial_hold
from kind_installed_issuer_hold import (
    IssuerCompletionHold,
    IssuerDeploymentObservation,
    IssuerStorageMember,
    issuer_completion_digest,
    read_issuer_completion,
    seal_issuer_hold,
)
from kind_installed_issuer_layout import installed_issuer_layout
from kind_login_coordination_hold import private_coordination_socket
from kind_play_check_window import PlayCheckWindow


def _uid(number):
    return str(UUID(int=number))


def _member(identity):
    return IssuerStorageMember(
        _uid(identity), "containerd://" + f"{identity:064x}", f"{identity:040x}",
        _uid(identity + 2), _uid(identity + 4), 42, identity, 42, identity + 10,
    )


def _observation():
    digest = "sha256:" + "a" * 64
    return IssuerDeploymentObservation(
        "proof-coordination", 1, _uid(7), "redis:8.12.0@" + digest,
        (_member(1), _member(2)), digest, digest, digest, digest,
    )


class InstalledIssuerHoldTest(unittest.TestCase):
    def test_real_socket_refuses_currentness_if_aof_generation_changes(self):
        capability = b"exact installed capability"
        run = "proof"
        layout = installed_issuer_layout(run, "dev", capability)
        current = _observation()
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory).resolve() / "issuer.sock"
            with private_coordination_socket(path) as owner:
                hold = seal_issuer_hold(
                    owner, read_current=lambda: current, run=run, namespace="dev",
                    capability=capability, layout=layout,
                )

                def serve():
                    remote, _ = owner.listener.accept()
                    hold.serve(remote, idle_seconds=2)

                thread = Thread(target=serve, daemon=True)
                thread.start()
                with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as client:
                    client.settimeout(2)
                    client.connect(str(path))
                    client.sendall(b"ACQUIRE\n")
                    with client.makefile("rb") as response:
                        outcome, length = response.readline().split()
                        self.assertEqual(outcome, b"OK")
                        record = response.read(int(length))
                        pin = (path.parent / "expected-digest").read_text().strip()
                        self.assertEqual(pin, "sha256:" + hashlib.sha256(record).hexdigest())
                        evidence = json.loads(record)
                        self.assertEqual(evidence["authorizedLayoutSha256"], hashlib.sha256(layout).hexdigest())
                        self.assertEqual(evidence["targetDeploymentEvidence"]["canonicalNodeSet"], [_uid(1), _uid(2)])
                        current = replace(current, members=(replace(current.members[0], aof_inode=999), current.members[1]))
                        client.sendall(b"CURRENT " + b"0" * 32 + b"\n")
                        self.assertNotIn(b"OK CURRENT", response.readline())
                thread.join(3)
                self.assertFalse(thread.is_alive())
                self.assertTrue(hold.uncertain)

    def test_sealing_stops_before_further_owner_reads_when_post_open_expires(self):
        capability = b"exact installed capability"
        layout = installed_issuer_layout("proof", "dev", capability)
        receiver = Mock()
        receiver.done.return_value = False
        finished = Mock()
        for expire_on in (1, 2, 3):
            with self.subTest(expire_on=expire_on):
                clock = [0]
                endpoint = Mock()
                calls = []

                def read(calls=calls, expire_on=expire_on, clock=clock):
                    calls.append(kind_serial_hold.current_read_seconds(50))
                    if len(calls) == expire_on:
                        clock[0] = 10
                    return _observation()

                def seal(_terminal, endpoint=endpoint, read=read):
                    return seal_issuer_hold(endpoint, read_current=read, run="proof", namespace="dev",
                                           capability=capability, layout=layout)

                with (
                    patch.object(kind_serial_hold.time, "monotonic", side_effect=lambda clock=clock: clock[0]),
                    self.assertRaises(kind_serial_hold.TerminalHoldUnavailable),
                ):
                    kind_serial_hold._check_post_open_clients(seal, None, 10, receiver, finished)
                self.assertEqual(calls, [10] * expire_on)
                self.assertEqual(endpoint.publish_digest.call_count, int(expire_on == 3))

    def test_sealed_owner_read_retains_deadline_and_receiver_in_new_thread(self):
        capability = b"exact installed capability"
        layout = installed_issuer_layout("proof", "dev", capability)
        receiver = Mock()
        receiver.done.return_value = False
        clock = [0]
        calls, holds, failures = [], [], []

        def read():
            calls.append(kind_serial_hold.current_read_seconds(50))
            return _observation()

        def seal(_terminal):
            holds.append(seal_issuer_hold(Mock(), read_current=read, run="proof", namespace="dev",
                                          capability=capability, layout=layout))

        def worker():
            try:
                holds[0]._require_sealed_current()
            except kind_serial_hold.TerminalHoldUnavailable as error:
                failures.append(error)

        with patch.object(kind_serial_hold.time, "monotonic", side_effect=lambda: clock[0]):
            kind_serial_hold._check_post_open_clients(seal, None, 10, receiver, Mock())
            self.assertIsNone(kind_serial_hold.post_open_read_deadline())
            clock[0] = 7
            thread = Thread(target=worker)
            thread.start()
            thread.join(2)
            self.assertFalse(thread.is_alive())
            self.assertEqual(calls, [10, 10, 10, 3])
            receiver.done.return_value = True
            thread = Thread(target=worker)
            thread.start()
            thread.join(2)
            self.assertFalse(thread.is_alive())
            self.assertEqual(len(failures), 1)
            self.assertEqual(calls, [10, 10, 10, 3])

    def test_windowed_current_keeps_original_post_open_receiver_lifetime(self):
        capability = b"exact installed capability"
        layout = installed_issuer_layout("proof", "dev", capability)
        for stopped in ("deadline", "receiver"):
            with self.subTest(stopped=stopped), tempfile.TemporaryDirectory() as directory:
                window = PlayCheckWindow(Path(directory))
                endpoint = Mock()
                read = Mock(return_value=_observation())
                receiver = Mock(done=Mock(return_value=False))
                clock = [0]
                holds = []

                def seal(_terminal, endpoint=endpoint, read=read, window=window, holds=holds):
                    holds.append(seal_issuer_hold(
                        endpoint, read_current=read, run="proof", namespace="dev",
                        capability=capability, layout=layout, window=window,
                    ))

                with patch.object(kind_serial_hold.time, "monotonic", side_effect=lambda clock=clock: clock[0]):
                    kind_serial_hold._check_post_open_clients(seal, None, 10, receiver, Mock())
                    self.assertIsNone(kind_serial_hold.post_open_read_deadline())
                    hold = holds[0]
                    # A new receiver thread has no ambient context. Use the real
                    # acquisition verifier and the held CURRENT command path.
                    clock[0] = 7
                    hold._require_sealed_current()
                    window.open()
                    reads, local = read.call_count, endpoint.require_current.call_count
                    hold._verify_held_command(b"CURRENT")
                    self.assertEqual(read.call_count, reads)
                    self.assertEqual(endpoint.require_current.call_count, local + 1)

                    if stopped == "deadline":
                        clock[0] = 10
                    else:
                        receiver.done.return_value = True
                    with self.assertRaises(kind_serial_hold.TerminalHoldUnavailable):
                        hold._verify_held_command(b"CURRENT")
                    self.assertEqual(read.call_count, reads)
                    self.assertEqual(endpoint.require_current.call_count, local + 1)

    def test_external_owner_reads_use_remaining_time_and_stop_when_expired(self):
        receiver = Mock()
        receiver.done.return_value = False
        clock = [0]

        def read(_terminal):
            clock[0] = 6
            with patch.object(kind_native_backing.subprocess, "run", return_value=Mock(returncode=0, stdout="inert")) as run:
                self.assertEqual(kind_native_backing.run(["fake-owner"], timeout=50), "inert")
                self.assertEqual(run.call_args.kwargs["timeout"], 4)
                clock[0] = 10
                with self.assertRaises(kind_serial_hold.TerminalHoldUnavailable):
                    kind_native_backing.run(["fake-owner"], timeout=50)
                self.assertEqual(run.call_count, 1)
            clock[0] = 7
            connection = Mock()
            connection.request.side_effect = lambda *args, **kwargs: clock.__setitem__(0, 10)
            with patch.object(kind_live_coordination_owner.http.client, "HTTPSConnection", return_value=connection) as https:
                with self.assertRaises(kind_serial_hold.TerminalHoldUnavailable):
                    kind_live_coordination_owner._dry_run((1234, object()), {})
                self.assertEqual(https.call_args.kwargs["timeout"], 3)
                connection.getresponse.assert_not_called()
            clock[0] = 8
            connection, stream = Mock(), Mock()
            connection.sendall.side_effect = lambda *_: clock.__setitem__(0, 10)
            with self.assertRaises(kind_serial_hold.TerminalHoldUnavailable):
                kind_coordination_native._request(connection, stream, "INFO", "server")
            connection.settimeout.assert_called_once_with(2)
            stream.readline.assert_not_called()

        with patch.object(kind_serial_hold.time, "monotonic", side_effect=lambda: clock[0]):
            kind_serial_hold._check_post_open_clients(read, None, 10, receiver, Mock())

    def test_completion_requires_exact_successful_close_and_current_owner(self):
        capability = b"exact installed capability"
        layout = installed_issuer_layout("proof", "dev", capability)
        current = _observation()
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory).resolve() / "issuer.sock"
            witness = path.parent / "qualified-completion-digest"
            with private_coordination_socket(path) as owner:
                hold = seal_issuer_hold(owner, read_current=lambda: current, run="proof",
                    namespace="dev", capability=capability, layout=layout, witness_path=witness)
                digest = "sha256:" + "b" * 64
                fields = [hold.request, _uid(50), "1", digest, hold.layout_digest, digest, digest, digest, "-"]

                def exchange(challenge, command=None, *, drop_reply=False):
                    def serve():
                        with owner.listener.accept()[0] as remote:
                            hold.serve(remote, idle_seconds=2)
                    thread = Thread(target=serve, daemon=True)
                    thread.start()
                    with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as client:
                        client.settimeout(2)
                        client.connect(str(path))
                        with client.makefile("rb") as response:
                            if command is None:
                                client.sendall(b"ACQUIRE\n")
                                outcome, length = response.readline().split()
                                self.assertEqual(outcome, b"OK")
                                response.read(int(length))
                                client.sendall(("CLOSE " + challenge + "\n").encode("ascii"))
                                result = response.readline()
                            else:
                                client.sendall(("ISSUER-COMPLETE " + challenge + " "
                                                + " ".join(command) + "\n").encode("ascii"))
                                result = None if drop_reply else response.readline()
                    thread.join(3)
                    self.assertFalse(thread.is_alive())
                    return result

                self.assertEqual(exchange("1" * 32, fields), b"UNAVAILABLE\n")
                self.assertEqual(exchange("1" * 32), b"OK CLOSE " + b"1" * 32 + b"\n")
                self.assertIsNone(read_issuer_completion(witness))
                self.assertEqual(exchange("2" * 32, fields), b"UNAVAILABLE\n")
                self.assertIsNone(read_issuer_completion(witness))
                with self.assertRaises(ValueError):
                    hold.complete(("ISSUER-COMPLETE " + "1" * 32 + " "
                                   + " ".join([_uid(51), *fields[1:]]) + "\n").encode("ascii"))
                self.assertEqual(exchange("1" * 32, fields), b"UNAVAILABLE\n")
                self.assertEqual(exchange("4" * 32), b"OK CLOSE " + b"4" * 32 + b"\n")
                current = replace(current, members=(replace(current.members[0], aof_inode=999), current.members[1]))
                self.assertEqual(exchange("4" * 32, fields), b"UNAVAILABLE\n")
                self.assertIsNone(read_issuer_completion(witness))
                current = _observation()
                self.assertEqual(exchange("4" * 32, fields), b"UNAVAILABLE\n")
                self.assertEqual(exchange("5" * 32), b"OK CLOSE " + b"5" * 32 + b"\n")
                self.assertIsNone(exchange("5" * 32, fields, drop_reply=True))
                expected = issuer_completion_digest(hashlib.sha256(capability).hexdigest(), fields)
                self.assertEqual(read_issuer_completion(witness), expected)
                self.assertEqual(exchange("5" * 32, fields), b"OK ISSUER-COMPLETE\n")
                self.assertEqual(exchange("3" * 32), b"OK CLOSE " + b"3" * 32 + b"\n")
                different = [*fields]
                different[3] = "sha256:" + "c" * 64
                self.assertEqual(exchange("5" * 32, different), b"UNAVAILABLE\n")
                self.assertEqual(exchange("5" * 32, fields), b"OK ISSUER-COMPLETE\n")
                self.assertEqual(exchange("3" * 32, different), b"UNAVAILABLE\n")
                self.assertEqual(read_issuer_completion(witness), expected)
                self.assertEqual(exchange("3" * 32, fields), b"UNAVAILABLE\n")
                self.assertEqual(exchange("6" * 32), b"OK CLOSE " + b"6" * 32 + b"\n")
                self.assertEqual(exchange("6" * 32, fields), b"OK ISSUER-COMPLETE\n")
                self.assertEqual(read_issuer_completion(witness), expected)

    def test_lost_completion_reply_replays_exact_immutable_witness(self):
        digest = "sha256:" + "b" * 64
        require_current = Mock()
        with tempfile.TemporaryDirectory() as directory:
            witness = Path(directory) / "qualified-completion-digest"
            hold = IssuerCompletionHold(Mock(uncertain=False), require_current, "a" * 64,
                                        _uid(49), digest, witness)
            fields = [hold.request, _uid(50), "1", digest, digest, digest, digest, digest, "-"]

            def exchange(challenge, *, lose_response=False, tuple_fields=fields):
                connection = Mock()
                connection.recv.return_value = b"I"
                connection.getsockopt.return_value = struct.pack("3i", 1, os.getuid(), os.getgid())
                connection.makefile.return_value = io.BytesIO(
                    ("ISSUER-COMPLETE " + challenge + " " + " ".join(tuple_fields) + "\n").encode("ascii"))
                if lose_response:
                    connection.sendall.side_effect = OSError("response lost")
                hold.serve(connection, idle_seconds=2)
                return connection

            hold.confirmed_close("1" * 32)
            lost = exchange("1" * 32, lose_response=True)
            lost.sendall.assert_any_call(b"OK ISSUER-COMPLETE\n")
            expected = issuer_completion_digest("a" * 64, fields)
            self.assertEqual(read_issuer_completion(witness), expected)
            original = witness.stat()
            different = [*fields]
            different[3] = "sha256:" + "c" * 64
            refused = exchange("1" * 32, tuple_fields=different)
            refused.sendall.assert_called_once_with(b"UNAVAILABLE\n")
            recovered = exchange("1" * 32)
            recovered.sendall.assert_called_once_with(b"OK ISSUER-COMPLETE\n")
            self.assertEqual(read_issuer_completion(witness), expected)
            self.assertTrue(os.path.samestat(original, witness.stat()))
            self.assertEqual(require_current.call_count, 2)

    def test_observer_requires_owner_completion_before_sql_and_matching_readback(self):
        capability = b"exact installed capability"
        layout = installed_issuer_layout("proof", "dev", capability)
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "capability.json").write_bytes(capability)
            hold_dir = root / "coordination-hold"
            hold_dir.mkdir()
            (hold_dir / "issuer-layout.json").write_bytes(layout)
            scope = Mock(root=root)
            scope.kubectl.return_value = ["inert-postgres"]
            digest = "sha256:" + "b" * 64
            with patch.object(kind_installed_issuer_storage, "run") as run:
                self.assertIsNone(kind_installed_issuer_storage.read_committed_issuer(scope, 1))
                run.assert_not_called()
                proof = {"bootstrap_request_id": _uid(50), "bootstrap_operation_id": _uid(51),
                         "live_barrier_epoch": 1, "exact_anchor_digest": digest,
                         "layout_descriptor_digest": "sha256:" + hashlib.sha256(layout).hexdigest(),
                         "incarnation_digest": digest, "partition_proof_root_digest": digest,
                         "account_checkpoint_digest": digest, "account_source_event_digest": None}
                run.return_value = json.dumps(proof)
                fields = [proof["bootstrap_request_id"], proof["bootstrap_operation_id"], "1",
                          digest, proof["layout_descriptor_digest"], digest, digest, digest, "-"]
                witness = issuer_completion_digest(hashlib.sha256(capability).hexdigest(), fields)
                with patch("kind_installed_issuer_hold.read_issuer_completion", return_value=witness):
                    result = kind_installed_issuer_storage.read_committed_issuer(scope, 1)
                    self.assertEqual(result["owner_completion_digest"], witness)
                with (
                    patch("kind_installed_issuer_hold.read_issuer_completion", return_value="sha256:" + "c" * 64),
                    self.assertRaises(RuntimeError),
                ):
                    kind_installed_issuer_storage.read_committed_issuer(scope, 1)

    def test_post_open_socket_watchdog_is_scoped_and_joins_a_racing_callback(self):
        receiver = Mock()
        receiver.done.return_value = False
        owned, foreign, timer = Mock(), Mock(), Mock()
        clock = [7]
        events = []
        callback = None

        def timer_factory(seconds, interrupt, *, args):
            nonlocal callback
            self.assertEqual(seconds, 3)
            self.assertEqual(args, (owned,))
            callback = lambda: interrupt(*args)
            return timer

        def cancel():
            events.append("cancel")
            # Model an already-started callback racing cancellation.
            callback()

        timer.start.side_effect = lambda: events.append("start")
        timer.cancel.side_effect = cancel
        timer.join.side_effect = lambda: events.append("join")
        owned.shutdown.side_effect = lambda *_: events.append("interrupt")

        def read(_terminal):
            with self.assertRaisesRegex(RuntimeError, "synthetic"), kind_serial_hold.bound_post_open_socket(owned):
                events.append("read")
                raise RuntimeError("synthetic")
            events.append("released")

        with (
            patch.object(kind_serial_hold.time, "monotonic", side_effect=lambda: clock[0]),
            patch.object(kind_serial_hold, "Timer", side_effect=timer_factory) as create,
        ):
            with kind_serial_hold.bound_post_open_socket(foreign):
                pass
            create.assert_not_called()
            kind_serial_hold._check_post_open_clients(read, None, 10, receiver, Mock())
            create.assert_called_once()
        self.assertEqual(events, ["start", "read", "cancel", "interrupt", "join", "released"])
        owned.shutdown.assert_called_once_with(socket.SHUT_RDWR)
        foreign.shutdown.assert_not_called()

    def test_watchdog_interrupts_owned_socket_even_without_another_read_boundary(self):
        receiver = Mock()
        receiver.done.return_value = False
        owned, timer = Mock(), Mock()
        clock = [0]

        def timer_factory(seconds, interrupt, *, args):
            self.assertEqual(seconds, 10)
            self.assertEqual(args, (owned,))
            timer.fire = lambda: interrupt(*args)
            return timer

        def read(_terminal):
            with kind_serial_hold.bound_post_open_socket(owned):
                # Model a body/header/RESP frame that has not returned to
                # Python's next read boundary at the receiver deadline.
                clock[0] = 10
                timer.fire()
                owned.shutdown.assert_called_once_with(socket.SHUT_RDWR)
                with self.assertRaises(kind_serial_hold.TerminalHoldUnavailable):
                    kind_serial_hold.post_open_read_seconds(5)
            timer.cancel.assert_called_once()
            timer.join.assert_called_once()

        with (
            patch.object(kind_serial_hold.time, "monotonic", side_effect=lambda: clock[0]),
            patch.object(kind_serial_hold, "Timer", side_effect=timer_factory),
        ):
            kind_serial_hold._check_post_open_clients(read, None, 10, receiver, Mock())

    def test_refuses_layout_from_a_different_capability(self):
        layout = installed_issuer_layout("proof", "dev", b"first capability")
        with self.assertRaisesRegex(ValueError, "differs"):
            _observation().exact_bytes("proof", "dev", b"second capability", layout)


if __name__ == "__main__":
    unittest.main()
