"""Sanitized catalog receipt tests driven by already-verified owner observations."""

import hashlib
import json
import shutil
import subprocess
import sys
import tempfile
import unittest
from dataclasses import replace
from pathlib import Path
from uuid import uuid4

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))

from kind_catalog_output_readback import CatalogOutputReadback
from kind_first_open_storage import FIRST_OPEN_READINESS_COMMAND
from kind_receiver_lineage import VerifiedGameSessionPod
from kind_smoke_catalog_provenance import PRIOR_ABSENCE_PROBE, RECEIPT_NAME, write_catalog_provenance
from kind_smoke_catalog_publication import Publication


class CatalogProvenanceTest(unittest.TestCase):
    def setUp(self):
        self.env = {"GITHUB_ACTIONS": "true", "GITHUB_RUN_ID": "123", "GITHUB_RUN_ATTEMPT": "2"}
        self.operation = uuid4()
        self.terminal = {
            "outcome": "committed", "operation": str(self.operation),
            "fixture": "isolated-test", "artifactDigest": "sha256:" + "1" * 64,
        }
        self.writer = VerifiedGameSessionPod(
            "dev", "test-pod", str(uuid4()), "192.0.2.10", "containerd://" + "a" * 64,
            "test-replica", str(uuid4()), readiness_command=FIRST_OPEN_READINESS_COMMAND,
        )
        self.container_digest = "sha256:" + hashlib.sha256(self.writer.container_id.encode("ascii")).hexdigest()
        self.mount = {
            "priorAbsenceObserved": True, "podUid": self.writer.uid,
            "fixture": "isolated-test", "runId": "123", "runAttempt": "2",
            "containerIdentityDigest": self.container_digest, "claimUid": str(uuid4()),
            "volumeUid": str(uuid4()), "device": "8", "inode": "9",
            "irrelevant": "/private/fixture/path",
        }
        self.ready = Publication(8, 10, 10001, 0o600, 1, 8, "modified", "changed", 0o100000)
        self.captured = CatalogOutputReadback(
            uuid4(), self.writer, (8, 10), b"catalog-secret", "sha256:" + "2" * 64,
        )

    def write(self, path):
        write_catalog_provenance(
            path, self.env, "b" * 40, self.operation, self.terminal, self.mount, self.ready, self.captured,
        )

    def test_publishes_exact_attempt_qualified_small_receipt_once(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.write(root)
            raw = (root / RECEIPT_NAME).read_text(encoding="ascii")
            for private in (self.writer.ip, self.writer.container_id, "catalog-secret", "/private/fixture/path"):
                self.assertNotIn(private, raw)
            receipt = json.loads(raw)
            self.assertEqual(("123", "2"), (receipt["runId"], receipt["runAttempt"]))
            self.assertEqual("b" * 40, receipt["checkoutSha"])
            self.assertNotIn("source", receipt)
            self.assertTrue(receipt["beforeRelease"]["finalNameAbsent"])
            self.assertEqual(self.mount["volumeUid"], receipt["beforeRelease"]["volumeUid"])
            self.assertEqual({
                "digest": self.captured.digest, "fileDevice": "8", "fileInode": "10", "linkCount": 1,
            }, receipt["completedReadback"])
            self.assertLess(len(raw), 2048)
            with self.assertRaises(FileExistsError):
                self.write(root)
            self.assertEqual(raw, (root / RECEIPT_NAME).read_text(encoding="ascii"))

    def test_mismatched_or_incomplete_observations_publish_nothing(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            self.mount["priorAbsenceObserved"] = False
            with self.assertRaises(ValueError):
                self.write(root)
            self.mount["priorAbsenceObserved"] = True
            self.mount["containerIdentityDigest"] = "sha256:" + "0" * 64
            with self.assertRaises(ValueError):
                self.write(root)
            self.mount["containerIdentityDigest"] = self.container_digest
            self.mount["runAttempt"] = "1"
            with self.assertRaises(ValueError):
                self.write(root)
            self.mount["runAttempt"] = "2"
            self.ready = replace(self.ready, links=2)
            with self.assertRaises(ValueError):
                self.write(root)
            self.assertEqual([], list(root.iterdir()))

    @unittest.skipUnless(shutil.which("sh"), "requires a POSIX shell")
    def test_ordinary_absent_entry_differs_from_unresolved_backing_and_existing_file(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)

            def probe(path):
                return subprocess.run(
                    ["sh", "-c", PRIOR_ABSENCE_PROBE, "catalog-absence", str(path)],
                    capture_output=True, text=True, check=False,
                )

            absent = probe(root)
            self.assertEqual((0, "absent-directory-entry\n"), (absent.returncode, absent.stdout))
            unresolved = probe(root / "not-created")
            self.assertEqual((0, ""), (unresolved.returncode, unresolved.stdout))
            (root / "catalogs.json").write_text("existing fixture file", encoding="ascii")
            existing = probe(root)
            self.assertNotEqual(0, existing.returncode)
            self.assertEqual("", existing.stdout)

    def test_no_standalone_run_claim(self):
        with tempfile.TemporaryDirectory() as directory:
            self.env = {}
            self.write(Path(directory))
            self.assertFalse((Path(directory) / RECEIPT_NAME).exists())


if __name__ == "__main__":
    unittest.main()
