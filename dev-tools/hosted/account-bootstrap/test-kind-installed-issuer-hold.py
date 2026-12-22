"""Exercise the installed issuer hold's exact capability and current storage checks."""

import hashlib
import json
import socket
import sys
import tempfile
import unittest
from dataclasses import replace
from pathlib import Path
from threading import Thread
from uuid import UUID

sys.path.insert(0, str(Path(__file__).resolve().parent / "installed-smoke"))

from kind_installed_issuer_hold import IssuerDeploymentObservation, IssuerStorageMember, seal_issuer_hold
from kind_installed_issuer_layout import installed_issuer_layout
from kind_login_coordination_hold import private_coordination_socket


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

    def test_refuses_layout_from_a_different_capability(self):
        layout = installed_issuer_layout("proof", "dev", b"first capability")
        with self.assertRaisesRegex(ValueError, "differs"):
            _observation().exact_bytes("proof", "dev", b"second capability", layout)


if __name__ == "__main__":
    unittest.main()
