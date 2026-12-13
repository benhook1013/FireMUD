"""Ordinary local state transitions for the smoke-only signer fixture."""

import importlib.util
import json
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace

MODULE = Path(__file__).resolve().parents[1] / "smoke/pre-v1-jwt-materializer-standin.py"
SPEC = importlib.util.spec_from_file_location("materializer", MODULE)
materializer = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(materializer)


class Report(SimpleNamespace):
    def SerializeToString(self, deterministic):
        assert deterministic
        return json.dumps(vars(self), sort_keys=True).encode("utf-8")

    @classmethod
    def FromString(cls, data):
        return cls(**json.loads(data))


def acknowledge_generation(report):
    return SimpleNamespace(
        **vars(report), generation_receipt_digest="recorded-generation"
    )


class MaterializerStateTest(unittest.TestCase):
    def test_staged_generation_and_promotion_keep_exact_reports_and_restore_health(self):
        pb = SimpleNamespace(
            RecordGenerationResultRequest=Report,
            RecordPrivatePromotionResultRequest=Report,
        )
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            marker = root / "healthy"
            secret = materializer.SecretDir(root)
            generation = Report(
                secret_uid=secret.uid,
                expected_prior_resource_version="1",
                observed_resource_version="2",
                operation_id="generation",
                generation_request_digest="request",
                public_jwk_json="public-fixture",
            )
            key = b"inert fixture, not key material"
            secret.stage("RecordGenerationResult", generation, {"pending": key})
            self.assertIsNone(secret.read_slot("pending"))
            received = []

            def generation_ack(report):
                received.append(report)
                return acknowledge_generation(report)

            stub = SimpleNamespace(RecordGenerationResult=generation_ack)
            secret = materializer.SecretDir(root)
            self.assertTrue(materializer.reconcile(pb, stub, secret, marker))
            self.assertEqual(received, [generation])
            self.assertEqual(secret.resource_version, "2")
            self.assertEqual(secret.read_slot("pending"), key)
            self.assertFalse(marker.exists())

            promotion = Report(
                secret_uid=secret.uid,
                expected_prior_resource_version="2",
                observed_resource_version="3",
                promotion_operation_id="promotion",
                generation_operation_id="generation",
                resulting_slots=["current"],
            )
            secret.stage(
                "RecordPrivatePromotionResult", promotion,
                {"current": key, "previous": None, "pending": None}, "fixture-kid",
            )
            secret.apply_staged_slots(secret.state["pending_report"])
            secret = materializer.SecretDir(root)
            self.assertEqual(secret.resource_version, "3")
            self.assertIsNone(secret.read_slot("pending"))
            secret.refresh_health(marker)
            self.assertFalse(marker.exists())

            def promotion_ack(report):
                received.append(report)
                return SimpleNamespace(
                    **vars(report), public_receipt_digest="recorded-promotion"
                )

            stub = SimpleNamespace(RecordPrivatePromotionResult=promotion_ack)
            self.assertTrue(materializer.reconcile(pb, stub, secret, marker))
            self.assertEqual(received, [generation, promotion])
            self.assertEqual(secret.resource_version, "3")
            self.assertEqual(secret.read_slot("current"), key)
            self.assertEqual(marker.read_text(), "fixture-kid")
            marker.unlink()
            materializer.SecretDir(root).refresh_health(marker)
            self.assertEqual(marker.read_text(), "fixture-kid")


    def test_retained_hold_does_not_replay_or_publish_health(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            marker = root / "healthy"
            secret = materializer.SecretDir(root)
            report = Report(
                secret_uid=secret.uid,
                expected_prior_resource_version="1",
                observed_resource_version="2",
            )
            secret.stage("RecordGenerationResult", report, {"pending": b"inert"})
            retained = secret.state["pending_report"]
            secret.hold_report()
            restarted = materializer.SecretDir(root)
            self.assertFalse(materializer.reconcile(None, None, restarted, marker))
            restarted.refresh_health(marker)
            self.assertFalse(marker.exists())
            self.assertEqual(restarted.state["pending_report"], retained)
            self.assertEqual(restarted.resource_version, "1")
            self.assertIsNone(restarted.read_slot("pending"))


if __name__ == "__main__":
    unittest.main()
