#!/usr/bin/env python3
"""Test the bounded private exchange using controlled installation evidence."""

import hashlib
import socket
import tempfile
import unittest
from pathlib import Path
from threading import Thread

from kind_installation_hold import KindInstallationHold, private_hold_socket

ARTIFACT = b'{"controlledFixture":true}\n'
PIN = f"sha256:{hashlib.sha256(ARTIFACT).hexdigest()}"


class KindInstallationHoldTest(unittest.TestCase):
    def start_exchange(self, hold):
        client, owner = socket.socketpair()
        client.settimeout(2)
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
                client.sendall(b"CURRENT\n")
                self.assertEqual(response.readline(), b"OK\n")
                client.sendall(b"CLOSE\n")
                self.assertEqual(response.readline(), b"OK\n")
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
        client, _ = self.start_exchange(held)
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
            client.sendall(b"CURRENT\n")
            self.assertEqual(response.readline(), b"UNAVAILABLE\n")
        worker.join(3)
        client, _ = self.start_exchange(hold)
        with client, client.makefile("rb") as response:
            self.assertEqual(response.readline(), b"UNAVAILABLE\n")

    def test_listener_is_owner_only_and_removed_at_end_of_local_scope(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "hold"
            with private_hold_socket(path):
                self.assertTrue(path.is_socket())
                self.assertEqual(path.stat().st_mode & 0o777, 0o600)
            self.assertFalse(path.exists())


if __name__ == "__main__":
    unittest.main()
