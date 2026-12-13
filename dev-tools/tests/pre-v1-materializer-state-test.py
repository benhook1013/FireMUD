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


class RpcError(Exception):
    def __init__(self, status, detail):
        self.status = status
        self.detail = detail

    def code(self):
        return self.status

    def details(self):
        return self.detail


GRPC = SimpleNamespace(
    RpcError=RpcError,
    StatusCode=SimpleNamespace(
        ALREADY_EXISTS="ALREADY_EXISTS",
        FAILED_PRECONDITION="FAILED_PRECONDITION",
    ),
)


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

            def promotion_ack(report, timeout):
                self.assertEqual(timeout, 1.0)
                received.append(report)
                if len(received) == 2:
                    raise RpcError(
                        GRPC.StatusCode.FAILED_PRECONDITION,
                        "Account JWT signer bootstrap enrollment is quarantined: "
                        "VALIDATOR_INVENTORY_UNAVAILABLE",
                    )
                return SimpleNamespace(
                    **vars(report), public_receipt_digest="recorded-promotion"
                )

            stub = materializer.TimedStub(
                SimpleNamespace(RecordPrivatePromotionResult=promotion_ack), 1.0, GRPC
            )
            retained = secret.state["pending_report"]
            with self.assertRaises(RpcError):
                materializer.reconcile(pb, stub, secret, marker)
            secret = materializer.SecretDir(root)
            self.assertEqual(secret.state["pending_report"], retained)
            self.assertNotIn("report_held", secret.state)
            self.assertNotIn("acknowledged_signer", secret.state)
            self.assertFalse(marker.exists())
            self.assertTrue(materializer.reconcile(pb, stub, secret, marker))
            self.assertEqual(received, [generation, promotion, promotion])
            self.assertEqual(secret.resource_version, "3")
            self.assertEqual(secret.read_slot("current"), key)
            self.assertEqual(marker.read_text(), "fixture-kid")
            marker.unlink()
            materializer.SecretDir(root).refresh_health(marker)
            self.assertEqual(marker.read_text(), "fixture-kid")


    def test_promotion_conflict_and_other_precondition_stay_held(self):
        pb = SimpleNamespace(RecordPrivatePromotionResultRequest=Report)
        for status, detail in (
            (GRPC.StatusCode.ALREADY_EXISTS,
             "JWT materialization operation or public result conflicts with retained Account evidence"),
            (GRPC.StatusCode.FAILED_PRECONDITION,
             "No exact current Account JWT signer generation phase is available"),
            (GRPC.StatusCode.FAILED_PRECONDITION,
             "Account JWT signer bootstrap enrollment is quarantined: PUBLIC_CONFIG_MAP_UNAVAILABLE"),
        ):
            with self.subTest(status=status, detail=detail), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp)
                marker = root / "healthy"
                secret = materializer.SecretDir(root)
                promotion = Report(
                    secret_uid=secret.uid,
                    expected_prior_resource_version="1",
                    observed_resource_version="2",
                )
                secret.stage(
                    "RecordPrivatePromotionResult", promotion, {"current": b"inert"}, "fixture-kid"
                )
                retained = secret.state["pending_report"]

                def refuse(report, timeout, *, promotion=promotion, status=status, detail=detail):
                    self.assertEqual(report, promotion)
                    self.assertEqual(timeout, 1.0)
                    raise RpcError(status, detail)

                stub = materializer.TimedStub(
                    SimpleNamespace(RecordPrivatePromotionResult=refuse), 1.0, GRPC
                )
                self.assertFalse(materializer.reconcile(pb, stub, secret, marker))
                restarted = materializer.SecretDir(root)
                self.assertTrue(restarted.state["report_held"])
                self.assertEqual(restarted.state["pending_report"], retained)
                self.assertFalse(materializer.reconcile(pb, None, restarted, marker))
                self.assertFalse(marker.exists())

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
