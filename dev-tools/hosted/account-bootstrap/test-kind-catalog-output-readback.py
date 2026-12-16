import base64
import hashlib
import json
import os
import tempfile
import unittest
from pathlib import Path
from uuid import UUID

from kind_catalog_output_readback import read_catalog_output
from kind_receiver_lineage import VerifiedGameSessionPod


class CatalogOutputReadbackTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.path = Path(temporary.name, "catalogs.json")
        self.directory = os.open(temporary.name, os.O_RDONLY | os.O_DIRECTORY)
        self.addCleanup(os.close, self.directory)
        self.writer = VerifiedGameSessionPod(
            "dev", "game-session-service", "pod-uid", "10.1.1.1",
            "containerd://incarnation", "game-session-replica-set", "replica-set-uid",
        )
        self.request = UUID("1cc58b54-3d53-46bb-8ac2-9b7f618bb224")
        self.document = {
            "schema": "firemud-run-owned-runtime-catalog-capture/v1",
            "targetNamespace": "dev",
            "readRequestId": str(self.request),
            "sources": {
                owner: {
                    "catalogEpoch": 1,
                    "catalogDigest": "sha256:" + "1" * 64,
                    "exactFrame": base64.b64encode(owner.encode()).decode(),
                } for owner in ("automation-scripting-service", "entity-management-service",
                                "game-session-service", "social-groups-service", "world-management-service")
            },
        }

    def publish(self):
        raw = json.dumps(self.document).encode()
        self.path.write_bytes(raw)
        self.path.chmod(0o600)
        return raw

    def read(self, current=None):
        return read_catalog_output(
            self.directory, request_id=self.request, writer=self.writer, writer_uid=os.geteuid(),
            verify_current_writer=current or (lambda: self.writer),
        )

    def test_exact_bytes_are_retained_as_the_owner_evidence_input(self):
        raw = self.publish()
        observed = self.read()
        self.assertEqual(observed.exact_bytes, raw)
        self.assertEqual(observed.digest, "sha256:" + hashlib.sha256(raw).hexdigest())
        self.assertEqual(observed.request_id, self.request)

    def test_missing_owner_and_wrong_request_refuse(self):
        self.document["readRequestId"] = str(UUID(int=1))
        self.publish()
        with self.assertRaisesRegex(ValueError, "exact request"):
            self.read()
        self.document["readRequestId"] = str(self.request)
        del self.document["sources"]["social-groups-service"]
        self.publish()
        with self.assertRaisesRegex(ValueError, "source set"):
            self.read()

    def test_foreign_mode_and_symlink_never_supply_an_observation(self):
        self.publish()
        self.path.chmod(0o644)
        with self.assertRaisesRegex(ValueError, "bounded private"):
            self.read()
        self.path.rename(self.path.with_name("foreign"))
        self.path.symlink_to("foreign")
        with self.assertRaises(OSError):
            self.read()

    def test_replacement_after_open_never_supplies_an_observation(self):
        raw = self.publish()
        calls = []

        def current():
            calls.append(self.writer)
            if len(calls) == 2:
                replacement = self.path.with_name("replacement")
                replacement.write_bytes(raw)
                replacement.chmod(0o600)
                replacement.replace(self.path)
            return self.writer

        with self.assertRaisesRegex(ValueError, "changed during readback"):
            self.read(current)


if __name__ == "__main__":
    unittest.main()
