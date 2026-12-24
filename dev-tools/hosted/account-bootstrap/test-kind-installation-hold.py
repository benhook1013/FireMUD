#!/usr/bin/env python3
"""Test the bounded private exchange using controlled installation evidence."""

import hashlib
import socket
import tempfile
import unittest
from pathlib import Path
from threading import Thread
from unittest.mock import MagicMock, patch

from kind_installation_hold import KindInstallationHold, _scoped_command, private_hold_socket

ARTIFACT = b'{"controlledFixture":true}\n'
PIN = f"sha256:{hashlib.sha256(ARTIFACT).hexdigest()}"


class ScopedCommandTest(unittest.TestCase):
    def test_current_and_close_parse_canonical_tokens(self):
        token = b"0123456789abcdef" * 2
        for command in (b"CURRENT", b"CLOSE"):
            self.assertEqual(_scoped_command(command + b" " + token + b"\n"), (command, token))

    def test_invalid_command_format_is_not_accepted(self):
        for line in (
            b"", b"CURRENT\n", b"CLOSE\n", b"CURRENT invalid\n", b"STATUS 0123456789abcdef0123456789abcdef\n",
        ):
            self.assertIsNone(_scoped_command(line))


class KindInstallationHoldTest(unittest.TestCase):
    def start_exchange(self, hold, *, queue_acquire=False):
        client, owner = socket.socketpair()
        client.settimeout(2)
        if queue_acquire:
            client.sendall(b"ACQUIRE\n")
        worker = Thread(target=hold.serve, args=(owner,), kwargs={"idle_seconds": 2}, daemon=True)
        worker.start()
        self.addCleanup(worker.join, 3)
        self.addCleanup(client.close)
        return client, worker

    def test_each_normal_scope_verifies_current_and_preserves_exact_bytes(self):
        observations = []
        held = KindInstallationHold(ARTIFACT, PIN, lambda: observations.append("verified"))
        for _ in range(2):
            client, worker = self.start_exchange(held)
            with client, client.makefile("rb") as response:
                client.sendall(b"ACQUIRE\n")
                self.assertEqual(response.readline(), f"OK {len(ARTIFACT)}\n".encode())
                self.assertEqual(response.read(len(ARTIFACT)), ARTIFACT)
                client.sendall(b"CURRENT 00000000000000000000000000000001\n")
                self.assertEqual(response.readline(), b"OK CURRENT 00000000000000000000000000000001\n")
                client.sendall(b"CLOSE 00000000000000000000000000000002\n")
                self.assertEqual(response.readline(), b"OK CLOSE 00000000000000000000000000000002\n")
            worker.join(3)
            self.assertFalse(worker.is_alive())
        self.assertEqual(len(observations), 6)

    def test_disconnect_after_acquire_keeps_the_installation_unavailable(self):
        held = KindInstallationHold(ARTIFACT, PIN, lambda: None)
        client, worker = self.start_exchange(held)
        with client, client.makefile("rb") as response:
            client.sendall(b"ACQUIRE\n")
            self.assertEqual(response.readline(), f"OK {len(ARTIFACT)}\n".encode())
            self.assertEqual(response.read(len(ARTIFACT)), ARTIFACT)
        worker.join(3)
        self.assertFalse(worker.is_alive())
        client, _ = self.start_exchange(held, queue_acquire=True)
        with client, client.makefile("rb") as response:
            self.assertEqual(response.readline(), b"UNAVAILABLE\n")

    def test_currentness_loss_prevents_reusing_the_issued_scope(self):
        ready = True

        def require_current():
            if not ready:
                raise KeyError("sealed workload observation disappeared")

        hold = KindInstallationHold(ARTIFACT, PIN, require_current)
        client, worker = self.start_exchange(hold)
        with client, client.makefile("rb") as response:
            client.sendall(b"ACQUIRE\n")
            self.assertEqual(response.readline(), f"OK {len(ARTIFACT)}\n".encode())
            self.assertEqual(response.read(len(ARTIFACT)), ARTIFACT)
            ready = False
            client.sendall(b"CURRENT 00000000000000000000000000000001\n")
            self.assertEqual(response.readline(), b"UNAVAILABLE\n")
        worker.join(3)
        ready = True
        client, _ = self.start_exchange(hold, queue_acquire=True)
        with client, client.makefile("rb") as response:
            self.assertEqual(response.readline(), b"UNAVAILABLE\n")

    def test_refusal_write_failure_does_not_escape_the_owner_loop(self):
        held = KindInstallationHold(ARTIFACT, PIN, lambda: None)
        held._uncertain = True
        connection = MagicMock()
        connection.sendall.side_effect = BrokenPipeError
        held.serve(connection)
        connection.sendall.assert_called_once_with(b"UNAVAILABLE\n")

    def test_diagnostic_identifies_the_failed_phase_without_exposing_owner_data(self):
        def unavailable():
            raise RuntimeError("private fixture data")

        hold = KindInstallationHold(ARTIFACT, PIN, unavailable, diagnostic_scope="initial-login")
        with self.assertLogs("kind_installation_hold", level="WARNING") as output:
            client, worker = self.start_exchange(hold, queue_acquire=True)
            with client, client.makefile("rb") as response:
                self.assertEqual(response.readline(), b"UNAVAILABLE\n")
            worker.join(3)
        self.assertIn("scope=initial-login phase=verify-acquire error=RuntimeError issued=False", output.output[0])
        self.assertNotIn("private fixture data", "\n".join(output.output))
        self.assertFalse(hold.uncertain)

    def test_cleanup_preserves_an_unrelated_replacement_entry(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory).resolve() / "hold"
            socket_context = MagicMock()
            listener = socket_context.__enter__.return_value
            listener.bind.side_effect = lambda _path: path.write_text("bound fixture")
            with patch("kind_installation_hold.socket.socket", return_value=socket_context), private_hold_socket(path):
                path.rename(path.with_name("old"))
                path.write_text("replacement fixture")
            self.assertEqual(path.read_text(), "replacement fixture")

    def test_listener_is_owner_only_and_removed_at_end_of_local_scope(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory).resolve() / "hold"
            with private_hold_socket(path):
                self.assertTrue(path.is_socket())
                self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            self.assertFalse(path.exists())


if __name__ == "__main__":
    unittest.main()
