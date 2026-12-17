#!/usr/bin/env python3
"""Exercise the offline application plan and owner together with inert local input."""

import hashlib
import json
import unittest
from pathlib import Path

from kind_application_owner import KindApplicationOwner, KindApplicationOwnerUnavailable
from kind_application_prototype import prepare_application_plan

SOURCE = "ca59474d8d216e8d4e101e6b1576207e73d1eda1"
RUN = "inert-kind-owner-test"
INVENTORY = Path(__file__).resolve().parents[2] / "deploy" / "held-login-compose-inventory.json"


def digest(raw):
    return f"sha256:{hashlib.sha256(raw).hexdigest()}"


class KindApplicationPrototypeTest(unittest.TestCase):
    def setUp(self):
        self.inventory = INVENTORY.read_bytes()
        self.workloads = json.loads(self.inventory)["workloadDeclarations"]
        self.receipt = {
            "kind": "offline-local-image-receipt",
            "runId": RUN,
            "sourceCommit": SOURCE,
            "images": {name: f"example.invalid/inert/{name}@{digest(name.encode())}" for name in self.workloads},
        }
        self.image_bytes = json.dumps(self.receipt).encode()
        self.pins = {
            "run_id": RUN,
            "source_commit": SOURCE,
            "inventory": self.inventory,
            "inventory_digest": digest(self.inventory),
            "image_receipt": self.image_bytes,
            "image_receipt_digest": digest(self.image_bytes),
        }

    def current_receipt(self):
        raw = json.dumps(self.receipt).encode()
        return {**self.pins, "image_receipt": raw, "image_receipt_digest": digest(raw)}

    def test_plan_binds_both_exact_inputs_and_all_authored_workloads(self):
        plan, installation_digest = prepare_application_plan(**self.pins)
        self.assertEqual(prepare_application_plan(**self.pins), (plan, installation_digest))
        self.assertEqual(len(plan["mapping"]["workloads"]), 21)
        self.assertEqual(set(plan["mapping"]["workloads"]), set(self.workloads))
        self.assertEqual(plan["sourceCommit"], SOURCE)
        self.assertEqual(plan["inventoryDigest"], self.pins["inventory_digest"])
        self.assertEqual(plan["imageReceiptDigest"], self.pins["image_receipt_digest"])
        for field in ("inventory", "image_receipt"):
            with self.subTest(field=field), self.assertRaisesRegex(ValueError, "differ from the local pin"):
                prepare_application_plan(**{**self.pins, field: self.pins[field] + b"\n"})
        self.receipt["images"]["world-management-service"] = f"example.invalid/inert/world@{digest(b'other build')}"
        _, other_installation = prepare_application_plan(**self.current_receipt())
        self.assertNotEqual(other_installation, installation_digest)

    def test_receipt_stays_bound_to_run_source_and_digest_pinned_images(self):
        with self.assertRaisesRegex(ValueError, "match the run and source commit"):
            prepare_application_plan(**{**self.pins, "run_id": "another-run"})
        with self.assertRaisesRegex(ValueError, "match the run and source commit"):
            prepare_application_plan(**{**self.pins, "source_commit": "e" * 40})
        self.receipt["images"]["world-management-service"] = "example.invalid/inert/world-management-service:local"
        with self.assertRaisesRegex(ValueError, "immutable image reference"):
            prepare_application_plan(**self.current_receipt())

    def test_modeled_owner_holds_plan_through_disconnect_until_exact_terminal(self):
        _, installation_digest = prepare_application_plan(**self.pins)
        for outcome in ("committed", "aborted"):
            with self.subTest(outcome=outcome):
                owner = KindApplicationOwner(RUN, installation_digest)
                owner.acquire("world-first-open")
                owner.disconnect("world-first-open")
                with self.assertRaises(KindApplicationOwnerUnavailable):
                    owner.cleanup(installation_digest)
                with self.assertRaises(KindApplicationOwnerUnavailable):
                    owner.record_terminal("world-first-open", digest(b"another installation"), outcome)
                owner.record_terminal("world-first-open", installation_digest, outcome)
                cleanup = owner.cleanup(installation_digest)
                self.assertEqual(cleanup["installationDigest"], installation_digest)
                self.assertEqual(cleanup["operationId"], "world-first-open")
                self.assertEqual(cleanup["outcome"], outcome)
                with self.assertRaises(KindApplicationOwnerUnavailable):
                    owner.acquire("unrelated launch")


if __name__ == "__main__":
    unittest.main()
