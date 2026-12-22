"""Ordinary local state transitions for the smoke-only signer fixture."""

import importlib.util
import json
import os
import stat
import sys
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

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
        NOT_FOUND="NOT_FOUND",
    ),
)


def acknowledge_generation(report):
    return SimpleNamespace(
        **vars(report), generation_receipt_digest="recorded-generation"
    )


class MaterializerStateTest(unittest.TestCase):
    def test_generated_stubs_survive_runtime_and_clean_up_on_exit_or_load_failure(self):
        for load_fails in (False, True):
            with self.subTest(load_fails=load_fails):
                output = []

                def load(_protos, path, output=output, load_fails=load_fails):
                    output.append(path)
                    Path(path, "generated.py").touch()
                    sys.path.insert(0, path)
                    if load_fails:
                        raise RuntimeError("inert generated import failure")
                    return None, None

                def run(*_args, output=output):
                    self.assertTrue(Path(output[0], "generated.py").is_file())
                    self.assertIn(output[0], sys.path)
                    materializer.stop_materializer(15, None)

                argv = ["materializer", "--protos=p", "--cert=c", "--key=k", "--ca=a", "--secret-dir=s"]
                with (
                    mock.patch.dict(sys.modules, {"grpc": SimpleNamespace()}),
                    mock.patch.object(sys, "argv", argv),
                    mock.patch.dict(os.environ, {"FIREMUD_PRE_V1_SIGNER_READER_GID": "27002"}),
                    mock.patch.object(materializer, "SecretDir") as secret_dir,
                    mock.patch.object(materializer, "load_stubs", side_effect=load),
                    mock.patch.object(materializer, "run_materializer", side_effect=run) as runtime,
                    self.assertRaises(RuntimeError if load_fails else SystemExit),
                ):
                    materializer.main()
                secret_dir.assert_called_once_with("s", reader_gid=27002)
                self.assertEqual(runtime.call_count, int(not load_fails))
                self.assertFalse(Path(output[0]).exists())
                self.assertNotIn(output[0], sys.path)

    def test_restart_cleans_only_owned_staging_artifacts_before_journal_replay(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            secret = materializer.SecretDir(root)
            current = root / "current.key"
            current.write_bytes(b"inert published slot")
            report = Report(expected_prior_resource_version="1", observed_resource_version="2")
            secret.stage("RecordPrivatePromotionResult", report, {"pending": b"inert pending"})
            journal = (root / ".standin-state.json").read_bytes()
            stage_dir = root / materializer.STAGING_DIRECTORY
            self.assertEqual(stat.S_IMODE(stage_dir.stat().st_mode), 0o700)
            for index, mode in ((1, 0o440), (2, 0o600)):
                abandoned = stage_dir / f"write-{index:032x}"
                abandoned.write_bytes(b"inert abandoned")
                abandoned.chmod(mode)
            unrelated = root / "unrelated"
            unrelated.touch()
            reopened = materializer.SecretDir(root)
            self.assertEqual(list(stage_dir.iterdir()), [])
            self.assertEqual(current.read_bytes(), b"inert published slot")
            self.assertEqual((root / ".standin-state.json").read_bytes(), journal)
            self.assertTrue(unrelated.exists())
            reopened.apply_staged_slots(reopened.state["pending_report"])
            self.assertEqual(reopened.read_slot("pending"), b"inert pending")

    def test_restart_refuses_ambiguous_staging_without_removing_any_entry(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            materializer.SecretDir(root)
            stage_dir = root / materializer.STAGING_DIRECTORY
            retained = stage_dir / ("write-" + "1" * 32)
            retained.touch()
            outside = root / "outside"
            outside.touch()
            ambiguous = stage_dir / ("write-" + "2" * 32)
            for make in (lambda: ambiguous.symlink_to(outside), lambda: os.link(outside, ambiguous)):
                make()
                with self.assertRaisesRegex(ValueError, "unrecognized signer staging artifact"):
                    materializer.SecretDir(root)
                self.assertTrue(retained.exists())
                self.assertTrue(outside.exists())
                ambiguous.unlink()

    def test_private_signer_slots_stay_group_read_only_after_restart_and_publish(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            current = root / "current.key"
            current.write_bytes(b"inert retained fixture")
            current.chmod(0o444)
            reader_gid = os.getgid()
            secret = materializer.SecretDir(root, reader_gid=reader_gid)
            self.assertEqual(stat.S_IMODE(root.stat().st_mode), 0o750)
            self.assertEqual(root.stat().st_gid, reader_gid)
            self.assertEqual(stat.S_IMODE(current.stat().st_mode), 0o440)
            self.assertEqual(secret.read_slot("current"), b"inert retained fixture")

            report = Report(expected_prior_resource_version="1", observed_resource_version="2")
            secret.stage("RecordPrivatePromotionResult", report, {"pending": b"inert pending"})
            secret.apply_staged_slots(secret.state["pending_report"])
            pending = root / "pending.key"
            self.assertEqual(stat.S_IMODE(pending.stat().st_mode), 0o440)
            self.assertEqual(pending.stat().st_gid, reader_gid)
            self.assertEqual(secret.read_slot("pending"), b"inert pending")
            self.assertEqual(stat.S_IMODE((root / ".standin-state.json").stat().st_mode), 0o600)

    def test_promotion_checks_exact_pending_and_previous_slot_identity_before_staging(self):
        pb = SimpleNamespace(
            GetCurrentGenerationRequestRequest=Report,
            GetCurrentPromotionRequestRequest=Report,
            PromotionPublicKeyIdentity=dict,
            RecordPrivatePromotionResultRequest=Report,
        )
        # Inert bytes and independently supplied public-number fixtures keep
        # this test independent of runtime key-generation dependencies.
        new_bytes, prior_bytes, other_bytes = b"new fixture", b"prior fixture", b"other fixture"
        numbers = {
            new_bytes: SimpleNamespace(n=123457, e=65537),
            prior_bytes: SimpleNamespace(n=234569, e=65537),
            other_bytes: SimpleNamespace(n=345679, e=65537),
        }
        fingerprints = {
            key: materializer.rsa_jwk_components(value)[2]
            for key, value in numbers.items()
        }

        scope = ("fixture", "fixture-cluster", "dev")
        target_operation = "00000000-0000-4000-8000-000000000002"
        previous_operation = "00000000-0000-4000-8000-000000000001"

        def bundle(key, generation, kid, declared_fingerprint=None):
            return json.dumps({
                "version": 1,
                "environmentId": scope[0],
                "clusterId": scope[1],
                "namespace": scope[2],
                "operationId": previous_operation if generation == "1" else target_operation,
                "generation": generation,
                "kid": kid,
                "algorithm": "RS256",
                "privateKeyPkcs8": materializer.b64url(key),
                "publicKeyFingerprint": declared_fingerprint or fingerprints[key],
            }).encode("utf-8")

        expected_pending = bundle(new_bytes, "2", "new-fixture")
        expected_current = bundle(prior_bytes, "1", "prior-fixture")
        def remove_version(raw):
            value = json.loads(raw)
            del value["version"]
            return json.dumps(value).encode("utf-8")

        def add_metadata(raw):
            value = json.loads(raw)
            value["unexpected"] = "fixture"
            return json.dumps(value).encode("utf-8")

        cases = (
            ("matching slots", expected_pending, expected_current, True),
            ("first promotion", expected_pending, None, True),
            ("first promotion stray current", expected_pending, expected_current, False),
            ("pending missing version", remove_version(expected_pending), expected_current, False),
            ("prior unknown field", expected_pending, add_metadata(expected_current), False),
            ("resumes prepared", expected_pending, expected_current, True),
            ("stale Secret version", expected_pending, expected_current, False),
            ("pending different key bytes", bundle(
                other_bytes, "2", "new-fixture", fingerprints[new_bytes]
            ), expected_current, False),
            ("pending matches manifest only", bundle(
                other_bytes, "2", "new-fixture"
            ), expected_current, False),
            ("pending wrong generation", bundle(new_bytes, "3", "new-fixture"), expected_current, False),
            ("pending wrong key ID", bundle(new_bytes, "2", "wrong-fixture"), expected_current, False),
            ("prior different key bytes", expected_pending, bundle(
                other_bytes, "1", "prior-fixture", fingerprints[prior_bytes]
            ), False),
            ("prior slot absent", expected_pending, None, False),
        )
        for name, pending, current, allowed in cases:
            with (
                self.subTest(name=name),
                tempfile.TemporaryDirectory() as tmp,
                mock.patch.object(
                    materializer, "load_rsa_public_numbers", side_effect=numbers.__getitem__
                ) as decoded,
            ):
                root = Path(tmp)
                marker = root / "healthy"
                secret = materializer.SecretDir(root)
                (root / "pending.key").write_bytes(pending)
                if current is not None:
                    (root / "current.key").write_bytes(current)
                first_promotion = name.startswith("first promotion")
                promotion = Report(
                    promotion_operation_id="fixture-promotion",
                    promotion_request_digest="fixture-promotion-digest",
                    generation_operation_id=target_operation,
                    environment_id=scope[0],
                    cluster_id=scope[1],
                    namespace=scope[2],
                    generation_operation_digest="fixture-generation-digest",
                    target_generation="2",
                    target_kid="new-fixture",
                    target_public_key_fingerprint=fingerprints[new_bytes],
                    expected_secret_uid=secret.uid,
                    expected_secret_resource_version=(
                        "9" if name == "stale Secret version" else secret.resource_version
                    ),
                    expected_previous_generation="" if first_promotion else "1",
                    expected_previous_kid="" if first_promotion else "prior-fixture",
                    expected_previous_public_key_fingerprint=(
                        "" if first_promotion else fingerprints[prior_bytes]
                    ),
                )

                def acknowledge(report, first_promotion=first_promotion):
                    self.assertEqual(report.current, {
                        "generation": "2",
                        "kid": "new-fixture",
                        "public_key_fingerprint": fingerprints[new_bytes],
                    })
                    if first_promotion:
                        self.assertIsNone(report.previous)
                        self.assertEqual(report.resulting_slots, ["current"])
                    else:
                        self.assertEqual(report.previous, {
                            "generation": "1",
                            "kid": "prior-fixture",
                            "public_key_fingerprint": fingerprints[prior_bytes],
                        })
                    return SimpleNamespace(**vars(report), public_receipt_digest="fixture-receipt")

                stub = SimpleNamespace(
                    GetCurrentGenerationRequest=mock.Mock(
                        return_value=Report(phase=materializer.PHASE_RECORDED)
                    ),
                    GetCurrentPromotionRequest=mock.Mock(return_value=promotion),
                    RecordPrivatePromotionResult=mock.Mock(side_effect=acknowledge),
                )
                if name == "resumes prepared":
                    stub.GetCurrentGenerationRequest.side_effect = (
                        materializer.GenerationPhaseUnavailable()
                    )
                before = (root / ".standin-state.json").read_bytes()
                self.assertEqual(allowed, materializer.reconcile(pb, stub, secret, marker))
                if not allowed:
                    stub.RecordPrivatePromotionResult.assert_not_called()
                    self.assertEqual(before, (root / ".standin-state.json").read_bytes())
                    self.assertEqual(pending, secret.read_slot("pending"))
                    self.assertEqual(current, secret.read_slot("current"))
                    self.assertIsNone(secret.read_slot("previous"))
                    self.assertFalse(marker.exists())
                    continue
                stub.RecordPrivatePromotionResult.assert_called_once()
                expected_reads = [mock.call(new_bytes)]
                if not first_promotion:
                    expected_reads.append(mock.call(prior_bytes))
                self.assertEqual(decoded.call_args_list, expected_reads)
                self.assertEqual(secret.read_slot("current"), expected_pending)
                self.assertEqual(secret.read_slot("previous"), None if first_promotion else expected_current)
                self.assertIsNone(secret.read_slot("pending"))
                self.assertEqual(marker.read_text(), "new-fixture")

    def test_prepared_generation_read_only_polls_promotion_for_exact_phase_unavailable(self):
        pb = SimpleNamespace(
            GetCurrentGenerationRequestRequest=Report,
            GetCurrentPromotionRequestRequest=Report,
        )
        cases = (
            ("No exact current Account JWT signer generation phase is available", True),
            ("Unrelated generation precondition", False),
        )
        for detail, can_poll in cases:
            with self.subTest(detail=detail):
                failure = RpcError(GRPC.StatusCode.FAILED_PRECONDITION, detail)
                generation = mock.Mock(side_effect=failure)
                promotion = mock.Mock(side_effect=RpcError(
                    GRPC.StatusCode.NOT_FOUND,
                    "No Account-authorized signer promotion is pending",
                ))
                stub = materializer.TimedStub(
                    SimpleNamespace(
                        GetCurrentGenerationRequest=generation,
                        GetCurrentPromotionRequest=promotion,
                    ),
                    1.0,
                    GRPC,
                )
                secret = SimpleNamespace(state={}, resource_version="1")
                if can_poll:
                    self.assertFalse(materializer.reconcile(pb, stub, secret))
                    promotion.assert_called_once()
                else:
                    with self.assertRaises(RpcError) as caught:
                        materializer.reconcile(pb, stub, secret)
                    self.assertIs(caught.exception, failure)
                    promotion.assert_not_called()
                generation.assert_called_once()
                self.assertEqual(secret.state, {})
                self.assertEqual(secret.resource_version, "1")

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
                transient_codes = (
                    "VALIDATOR_INVENTORY_UNAVAILABLE",
                    "PROTECTED_API_BINDING_UNAVAILABLE",
                    "PROTECTED_BINDING_UNAVAILABLE",
                )
                if 2 <= len(received) < 2 + len(transient_codes):
                    raise RpcError(
                        GRPC.StatusCode.FAILED_PRECONDITION,
                        "Account JWT signer bootstrap enrollment is quarantined: "
                        + transient_codes[len(received) - 2],
                    )
                return SimpleNamespace(
                    **vars(report), public_receipt_digest="recorded-promotion"
                )

            stub = materializer.TimedStub(
                SimpleNamespace(RecordPrivatePromotionResult=promotion_ack), 1.0, GRPC
            )
            retained = secret.state["pending_report"]
            for _ in range(3):
                with self.assertRaises(RpcError):
                    materializer.reconcile(pb, stub, secret, marker)
                secret = materializer.SecretDir(root)
                self.assertEqual(secret.state["pending_report"], retained)
                self.assertNotIn("report_held", secret.state)
                self.assertNotIn("acknowledged_signer", secret.state)
                self.assertFalse(marker.exists())
            self.assertTrue(materializer.reconcile(pb, stub, secret, marker))
            self.assertEqual(received, [generation] + [promotion] * 4)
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
