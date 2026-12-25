"""In-memory tests for runner-owned cleanup before the World hold can publish."""

import os
import sys
import tempfile
import unittest
from contextlib import nullcontext
from pathlib import Path
from subprocess import TimeoutExpired
from types import ModuleType, SimpleNamespace
from unittest.mock import Mock, call, patch

import run_installed_smoke


class SyntheticRepo:
    def __truediv__(self, _path):
        return SimpleNamespace(read_text=lambda: "image: postgres:18@sha256:" + "a" * 64)


class PreOpenLogRetentionTest(unittest.TestCase):
    def test_private_file_keeps_current_and_previous_logs_without_printing(self):
        def run(command, **_options):
            if command[:4] == ("get", "pods", "-o", "name"):
                return SimpleNamespace(stdout=b"pod/world\npod/account\n")
            return SimpleNamespace(stdout=" ".join(command).encode())

        with tempfile.TemporaryDirectory() as directory:
            scope = SimpleNamespace(root=Path(directory), kubectl=lambda *command: command)
            with (
                patch.object(run_installed_smoke.subprocess, "run", side_effect=run),
                patch("builtins.print") as printed,
            ):
                run_installed_smoke.retain_pre_open_logs(scope)
            retained = scope.root / "pre-open-pod-logs.txt"
            self.assertEqual(0o600, retained.stat().st_mode & 0o777)
            text = retained.read_text()
        printed.assert_not_called()
        for pod in ("pod/world", "pod/account"):
            self.assertIn(f"logs {pod} --all-containers", text)
            self.assertIn(f"== {pod} --previous", text)


class PreOpenPostgresCleanupTest(unittest.TestCase):
    def setUp(self):
        root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        self.scope = SimpleNamespace(
            root=root,
            node_uid="00000000-0000-0000-0000-000000000001",
            namespace_uid="00000000-0000-0000-0000-000000000002",
            name="firemud-play-abcdef01",
            node="firemud-play-abcdef01-control-plane",
            container_id="b" * 64,
        )
        self.owner = {
            "cluster": self.scope.name,
            "node": self.scope.node,
            "containerId": self.scope.container_id,
        }
        run_installed_smoke.publish_cleanup_record(root / "scope.json", {
            **self.owner, "directory": str(root), "nodeUid": self.scope.node_uid,
            "namespaceUid": self.scope.namespace_uid,
        })
        self.steps = Mock()
        self.volume = {"Name": "volume"}
        self.steps.capture.return_value = self.volume
        self.backing = SimpleNamespace(
            check_scope=self.steps.check, artifacts=root, cluster=self.scope.name, node=self.scope.node,
            docker_node_id=self.scope.container_id, node_uid=self.scope.node_uid,
            namespace_uid=self.scope.namespace_uid, cluster_uid="00000000-0000-0000-0000-000000000003",
        )
        cleanup = ModuleType("kind_smoke_scope")
        cleanup.capture_cleanup_volume = self.steps.capture
        cleanup.delete_completed_smoke_scope = self.steps.remove
        cleanup.verify_smoke_scope_disposed = self.steps.verify
        self.enterContext(patch.dict(sys.modules, {cleanup.__name__: cleanup}))
        self.enterContext(patch.object(run_installed_smoke, "local_backing_image", return_value="synthetic-image"))
        self.retain_logs = self.enterContext(patch.object(run_installed_smoke, "retain_pre_open_logs"))
        self.expected_cleanup = [
            call.check(),
            call.capture(self.owner),
            call.remove(self.owner, self.volume),
            call.verify(self.owner, self.volume),
        ]

    def qualify_failure(self, phase, *, environment=None, expected_join=None):
        original = ValueError("synthetic pre-hold failure")
        self.scope.kubectl = Mock(return_value=("inert",))
        sys.modules["kind_smoke_scope"].create_installed_smoke_scope = Mock(return_value=self.scope)
        modules = {
            "kind_first_open_storage": ("provision_first_open_lifecycle_role",),
            "kind_native_backing": ("KindBacking", "enable_held_login_storage", "install_world_backing",
                                    "provision_restricted_first_open_role"),
            "kind_receiver_staging": ("InitialReceiverStage", "receiver_staging_pin"),
            "kind_smoke_images": ("install_smoke_image",),
            "kind_smoke_ingress": ("initial_receiver_observation", "install_held_ingress"),
            "native_owner_migrations": ("migrate_first_open_owners", "migrate_game_logic_owner",
                                        "migrate_observer_owners"),
            "stage_catalog_observers": ("stage_catalog_observers",),
            "stage_game_design": ("stage_game_design",),
            "stage_game_logic": ("stage_game_logic",),
            "stage_world": ("stage_world",),
        }
        mocks = {}
        for name, functions in modules.items():
            module = ModuleType(name)
            for function in functions:
                mock = Mock()
                mocks[function] = mock
                setattr(module, function, mock)
            modules[name] = module
        mocks["KindBacking"].return_value = self.backing
        if phase != "anchor":
            mocks[phase].side_effect = original
        with (
            patch.dict(sys.modules, modules),
            patch.dict(os.environ, environment or {}, clear=True),
            patch.object(run_installed_smoke.subprocess, "check_output",
                         side_effect=original if phase == "anchor" else None,
                         return_value=b'{"metadata":{"uid":"cluster"}}'),
            patch.object(run_installed_smoke, "stage_installed_postgres"),
            self.assertRaises(ValueError) as caught,
        ):
            run_installed_smoke.qualify_installed_smoke(
                Path("/inert-repo"), Path("/inert-root"), "kind", "node-image", "tag", "head",
            )
        self.assertIs(original, caught.exception)
        expected = self.expected_cleanup[1:] if phase in ("anchor", "KindBacking") else self.expected_cleanup
        self.assertEqual(expected, self.steps.mock_calls)
        self.assertIn("disposed", original.__notes__[0])
        if expected_join is not None:
            mocks["enable_held_login_storage"].assert_called_once_with(
                self.backing, positive_join=expected_join,
            )

    def test_unselected_actor_keeps_join_writes_denied(self):
        self.qualify_failure("enable_held_login_storage", expected_join=False)

    def test_intermediate_actor_placement_requires_the_same_join_writes(self):
        self.qualify_failure(
            "enable_held_login_storage",
            environment={"FIREMUD_SMOKE_INSTALLED_ACTOR_ASSIGNMENT": "true"},
            expected_join=True,
        )

    def test_final_admission_retains_join_writes(self):
        self.qualify_failure(
            "enable_held_login_storage",
            environment={
                "FIREMUD_SMOKE_INSTALLED_ACTOR_ASSIGNMENT": "true",
                "FIREMUD_SMOKE_INSTALLED_CANONICAL_LOOK": "true",
                "FIREMUD_SMOKE_INSTALLED_ORIGINAL_NEW_PROVISIONAL": "true",
                "FIREMUD_SMOKE_INSTALLED_ORIGINAL_NEW_FINAL": "true",
            },
            expected_join=True,
        )

    def test_anchor_failure_disposes_exact_scope(self):
        self.qualify_failure("anchor")

    def test_backing_construction_failure_disposes_exact_scope(self):
        self.qualify_failure("KindBacking")

    def test_world_backing_failure_disposes_exact_scope(self):
        self.qualify_failure("install_world_backing")

    def test_post_staging_migration_failure_disposes_exact_scope(self):
        self.qualify_failure("migrate_first_open_owners")

    def finish_failure(self, phase, *, include_actor_placement=False):
        original = ValueError("synthetic finish failure")
        modules = {}
        imports = {
            "kind_coordination_tls": {"REDIS_PORT": 6380},
            "kind_live_coordination_owner": {"build_coordination_owner": Mock()},
            "kind_login_coordination_hold": {"private_coordination_socket": Mock(return_value=nullcontext(Mock()))},
            "kind_serial_hold": {"parallel_current_reads": Mock(), "post_open_read_seconds": Mock()},
            "kind_smoke_ingress": {"selected_pod": Mock()},
            "kind_smoke_world_hold": {"hold_installed_world": Mock()},
        }
        for name, attributes in imports.items():
            module = ModuleType(name)
            for key, value in attributes.items():
                setattr(module, key, value)
            modules[name] = module
        held = modules["kind_smoke_world_hold"].hold_installed_world
        if phase in ("prepublication", "publication"):
            def fail_hold(*_args, **kwargs):
                if phase == "publication":
                    kwargs["before_publication"]()
                raise original

            held.side_effect = fail_hold
        scope_module = sys.modules["kind_smoke_scope"]
        scope_module.RetainedPod = SimpleNamespace(read=Mock())
        scope_module.port_forward = Mock(
            side_effect=original if phase == "transport" else None,
            return_value=nullcontext(Mock()),
        )
        with (
            patch.dict(sys.modules, modules),
            patch.dict(os.environ, {}, clear=True),
            patch.object(run_installed_smoke, "pods_ready", side_effect=original if phase == "pods" else None),
            patch.object(run_installed_smoke, "diagnose_before_first_open"),
            patch.object(run_installed_smoke, "complete_cleanup") as authenticated,
            self.assertRaises(ValueError) as caught,
            run_installed_smoke.PreOpenCleanup(self.scope) as cleanup,
        ):
            cleanup.backing = self.backing
            run_installed_smoke.finish_installed_smoke(
                Path("/inert-repo"), self.scope, self.backing, Mock(), cleanup=cleanup,
                include_actor_placement=include_actor_placement,
            )
        self.assertIs(original, caught.exception)
        authenticated.assert_not_called()
        if phase in ("prepublication", "publication"):
            held.assert_called_once()
            self.assertIs(held.call_args.kwargs["include_actor_placement"], include_actor_placement)
            if phase == "prepublication":
                self.assertEqual(self.expected_cleanup, self.steps.mock_calls)
            else:
                self.assertEqual([], self.steps.mock_calls)
                self.assertFalse(hasattr(original, "__notes__"))
                self.assertFalse((self.scope.root / run_installed_smoke.PRE_OPEN_CLEANUP_INTENT).exists())
                self.assertFalse((self.scope.root / run_installed_smoke.PRE_OPEN_CLEANUP_VOLUME).exists())
        else:
            held.assert_not_called()
            self.assertEqual(self.expected_cleanup, self.steps.mock_calls)

    def test_pre_hold_pod_failure_disposes_exact_scope(self):
        self.finish_failure("pods")

    def test_pre_hold_transport_failure_disposes_exact_scope(self):
        self.finish_failure("transport")

    def test_world_hold_prepublication_failure_disposes_exact_scope(self):
        self.finish_failure("prepublication")

    def test_uncertain_hold_publication_retains_custody(self):
        self.finish_failure("publication")

    def test_actor_join_grant_selection_reaches_the_world_hold(self):
        # The verifier uses this same retained selection, not a second environment lookup.
        self.finish_failure("publication", include_actor_placement=True)

    def stage(self, install):
        with run_installed_smoke.PreOpenCleanup(self.scope) as cleanup:
            cleanup.backing = self.backing
            run_installed_smoke.stage_installed_postgres(SyntheticRepo(), self.scope, self.backing, install)

    def test_unavailable_logs_do_not_prevent_disposal(self):
        original = ValueError("synthetic staging failure")
        self.retain_logs.side_effect = TimeoutError
        with self.assertRaises(ValueError) as caught:
            self.stage(Mock(side_effect=original))
        self.assertIs(original, caught.exception)
        self.retain_logs.assert_called_once_with(self.scope)
        self.assertEqual(self.expected_cleanup, self.steps.mock_calls)
        self.assertIn("logs could not be fully retained", original.__notes__[0])

    def test_successful_staging_does_not_touch_cleanup(self):
        install = Mock()
        self.stage(install)
        install.assert_called_once_with(
            self.backing, image_tag=f"{self.scope.name}-postgres:pinned", image_id="synthetic-image"
        )
        self.assertEqual([], self.steps.mock_calls)

    def test_failed_staging_disposes_exact_scope_without_passing_qualification(self):
        original = ValueError("synthetic staging failure")
        with self.assertRaises(ValueError) as caught:
            self.stage(Mock(side_effect=original))
        self.assertIs(original, caught.exception)
        self.assertEqual(self.expected_cleanup, self.steps.mock_calls)
        self.assertIn("disposed before World owner hold", original.__notes__[0])

    def test_backing_api_failure_retains_eligibility_and_resumes_same_backing(self):
        original = ValueError("synthetic staging failure")
        marker = self.scope.root / run_installed_smoke.PRE_OPEN_CLEANUP_INTENT
        volume = self.scope.root / run_installed_smoke.PRE_OPEN_CLEANUP_VOLUME
        scope = run_installed_smoke.read_cleanup_record(self.scope.root / "scope.json")
        expected = {"scope": scope, "eligible": True, "backingClusterUid": self.backing.cluster_uid}

        def unavailable():
            self.assertEqual(run_installed_smoke.read_cleanup_record(marker), expected)
            self.assertFalse(volume.exists())
            raise RuntimeError("synthetic Kubernetes API outage")

        self.steps.check.side_effect = unavailable
        with self.assertRaises(ValueError) as caught:
            self.stage(Mock(side_effect=original))
        self.assertIs(original, caught.exception)
        self.assertEqual(run_installed_smoke.read_cleanup_record(marker), expected)
        self.steps.capture.assert_not_called()
        self.steps.remove.assert_not_called()

        # Resume must reconstruct the same backing, not trust a missing pin.
        module = ModuleType("kind_native_backing")
        module.KindBacking = Mock(side_effect=RuntimeError("synthetic retained API still unavailable"))
        with patch.dict(sys.modules, {module.__name__: module}):
            with self.assertRaises(RuntimeError):
                run_installed_smoke.resume_cleanup(self.scope.root)
            self.steps.capture.assert_not_called()
            self.steps.remove.assert_not_called()
            self.assertFalse(volume.exists())
            with self.assertRaises(FileNotFoundError):
                run_installed_smoke.verify_cleanup(self.scope.root)
            module.KindBacking.assert_called_once_with(
                run_installed_smoke.HERE.parents[3], self.scope.root,
                cluster=self.scope.name, cluster_uid=self.backing.cluster_uid,
                namespace_uid=self.scope.namespace_uid, node_uid=self.scope.node_uid,
                docker_node_id=self.scope.container_id,
            )
            module.KindBacking.reset_mock()
            module.KindBacking.side_effect = RuntimeError("synthetic replacement cluster UID")
            with self.assertRaises(RuntimeError):
                run_installed_smoke.resume_cleanup(self.scope.root)
            self.steps.capture.assert_not_called()
            self.steps.remove.assert_not_called()
            module.KindBacking.side_effect = None
            module.KindBacking.return_value = self.backing
            module.KindBacking.reset_mock()
            run_installed_smoke.resume_cleanup(self.scope.root)
            module.KindBacking.assert_called_once_with(
                run_installed_smoke.HERE.parents[3], self.scope.root,
                cluster=self.scope.name, cluster_uid=self.backing.cluster_uid,
                namespace_uid=self.scope.namespace_uid, node_uid=self.scope.node_uid,
                docker_node_id=self.scope.container_id,
            )
            self.steps.capture.assert_called_once_with(self.owner)
            self.steps.remove.assert_called_once_with(self.owner, self.volume)
            self.assertEqual(run_installed_smoke.read_cleanup_record(volume),
                             {"intent": expected, "volume": self.volume})
            # Already-pinned disposal replay requires no new live API access.
            module.KindBacking.reset_mock()
            run_installed_smoke.resume_cleanup(self.scope.root)
            module.KindBacking.assert_not_called()

    def test_changed_backing_identity_never_records_eligibility(self):
        self.backing.cluster = "different-cluster"
        original = ValueError("synthetic staging failure")
        with self.assertRaises(ValueError) as caught:
            self.stage(Mock(side_effect=original))
        self.assertIs(original, caught.exception)
        self.assertFalse((self.scope.root / run_installed_smoke.PRE_OPEN_CLEANUP_INTENT).exists())
        self.steps.check.assert_not_called()
        self.steps.capture.assert_not_called()
        self.steps.remove.assert_not_called()

    def test_disposal_stops_on_each_refusal_and_retains_the_staging_error(self):
        for count, step in enumerate(("check", "capture", "remove", "verify"), 1):
            with self.subTest(step=step):
                self.steps.reset_mock()
                (self.scope.root / run_installed_smoke.PRE_OPEN_CLEANUP_INTENT).unlink(missing_ok=True)
                (self.scope.root / run_installed_smoke.PRE_OPEN_CLEANUP_VOLUME).unlink(missing_ok=True)
                original = ValueError("synthetic staging failure")
                target = getattr(self.steps, step)
                target.side_effect = RuntimeError("synthetic refusal")
                try:
                    with self.assertRaises(ValueError) as caught:
                        self.stage(Mock(side_effect=original))
                finally:
                    target.side_effect = None
                self.assertIs(original, caught.exception)
                self.assertEqual(self.expected_cleanup[:count], self.steps.mock_calls)
                self.assertIn("could not be confirmed", original.__notes__[0])


class PreOpenVerifyCleanupTest(unittest.TestCase):
    """--verify-cleanup after a run that stopped before first OPEN."""

    def setUp(self):
        self.verify = Mock()
        cleanup = ModuleType("kind_smoke_scope")
        cleanup.capture_cleanup_volume = Mock(return_value={"Name": "volume"})
        cleanup.delete_completed_smoke_scope = Mock()
        cleanup.verify_smoke_scope_disposed = self.verify
        self.enterContext(patch.dict(sys.modules, {cleanup.__name__: cleanup}))
        self.enterContext(patch.object(run_installed_smoke, "retain_pre_open_logs"))
        self.root = Path(self.enterContext(tempfile.TemporaryDirectory()))
        os.chmod(self.root, 0o700)
        self.owner = {"cluster": "firemud-play-abcdef01", "node": "firemud-play-abcdef01-control-plane",
                      "containerId": "b" * 64}
        run_installed_smoke.publish_cleanup_record(self.root / "scope.json", {
            **self.owner, "directory": str(self.root),
            "nodeUid": "00000000-0000-0000-0000-000000000001",
            "namespaceUid": "00000000-0000-0000-0000-000000000002",
        })

    def fail_before_open(self):
        retained = run_installed_smoke.read_cleanup_record(self.root / "scope.json")
        scope = SimpleNamespace(root=self.root, name=self.owner["cluster"], node=self.owner["node"],
                                container_id=self.owner["containerId"], node_uid=retained["nodeUid"],
                                namespace_uid=retained["namespaceUid"])
        original = ValueError("synthetic signer readiness failure")
        with self.assertRaises(ValueError) as caught, run_installed_smoke.PreOpenCleanup(scope):
            raise original
        self.assertIs(original, caught.exception)

    def test_disposal_before_open_is_recorded_and_verified_again(self):
        self.fail_before_open()
        record = self.root / run_installed_smoke.PRE_OPEN_CLEANUP_RECEIPT
        self.assertEqual(0o600, record.stat().st_mode & 0o777)
        self.verify.reset_mock()
        with patch("builtins.print") as printed:
            run_installed_smoke.verify_cleanup(self.root)
        self.verify.assert_called_once_with(self.owner, {"Name": "volume"})
        self.assertIn("failed before first OPEN", printed.call_args.args[0])

    def test_interrupted_pre_open_disposal_resumes_only_the_retained_pin(self):
        from kind_smoke_scope import capture_cleanup_volume, delete_completed_smoke_scope

        marker = self.root / "pre-open-cleanup-intent.json"
        receipt = self.root / run_installed_smoke.PRE_OPEN_CLEANUP_RECEIPT
        scope_record = run_installed_smoke.read_cleanup_record(self.root / "scope.json")
        volume = {"Name": "volume"}
        expected = {"scope": scope_record, "eligible": True}
        volume_path = self.root / run_installed_smoke.PRE_OPEN_CLEANUP_VOLUME

        def failed_delete(owner, pin):
            self.assertEqual((owner, pin), (self.owner, volume))
            self.assertEqual(run_installed_smoke.read_cleanup_record(marker), expected)
            self.assertEqual(run_installed_smoke.read_cleanup_record(volume_path),
                             {"intent": expected, "volume": volume})
            raise RuntimeError("synthetic node removed but volume deletion interrupted")

        delete_completed_smoke_scope.side_effect = failed_delete
        self.fail_before_open()
        self.assertEqual(run_installed_smoke.read_cleanup_record(marker), expected)
        self.assertFalse(receipt.exists())
        capture_cleanup_volume.assert_called_once_with(self.owner)
        self.verify.assert_not_called()
        delete_completed_smoke_scope.reset_mock()
        delete_completed_smoke_scope.side_effect = None
        capture_cleanup_volume.reset_mock()
        with self.assertRaises(FileNotFoundError):
            run_installed_smoke.verify_cleanup(self.root)
        delete_completed_smoke_scope.assert_not_called()

        for conflict in ("first-open-terminal-receipt.json", "stopped-cleanup-intent.json",
                         "smoke-cleanup-intent.json"):
            with self.subTest(conflict=conflict):
                path = self.root / conflict
                run_installed_smoke.publish_cleanup_record(path, {})
                with self.assertRaises(ValueError):
                    run_installed_smoke.resume_cleanup(self.root)
                with self.assertRaises(ValueError):
                    run_installed_smoke.verify_cleanup(self.root)
                delete_completed_smoke_scope.assert_not_called()
                path.unlink()

        # A different retained namespace identity cannot authorize cleanup.
        scope_path = self.root / "scope.json"
        scope_path.unlink()
        run_installed_smoke.publish_cleanup_record(scope_path, {
            **scope_record, "namespaceUid": "00000000-0000-0000-0000-000000000003",
        })
        with self.assertRaises(ValueError):
            run_installed_smoke.resume_cleanup(self.root)
        delete_completed_smoke_scope.assert_not_called()
        scope_path.unlink()
        run_installed_smoke.publish_cleanup_record(scope_path, scope_record)

        run_installed_smoke.resume_cleanup(self.root)
        capture_cleanup_volume.assert_not_called()
        delete_completed_smoke_scope.assert_called_once_with(self.owner, volume)
        self.verify.assert_called_once_with(self.owner, volume)
        self.assertEqual(run_installed_smoke.read_cleanup_record(receipt),
                         {"owner": self.owner, "volume": volume, "disposed": True})
        delete_completed_smoke_scope.reset_mock()
        run_installed_smoke.resume_cleanup(self.root)
        delete_completed_smoke_scope.assert_not_called()
        self.assertEqual(self.verify.call_count, 2)

    def test_interruption_before_volume_pin_preserves_exact_cleanup_eligibility(self):
        from kind_smoke_scope import capture_cleanup_volume, delete_completed_smoke_scope

        scope_record = run_installed_smoke.read_cleanup_record(self.root / "scope.json")
        scope = SimpleNamespace(
            root=self.root, name=self.owner["cluster"], node=self.owner["node"],
            container_id=self.owner["containerId"], node_uid=scope_record["nodeUid"],
            namespace_uid=scope_record["namespaceUid"],
        )
        for stopped in (False, True):
            for interrupted in ("logs", "capture"):
                with self.subTest(stopped=stopped, interrupted=interrupted):
                    for name in (
                        run_installed_smoke.PRE_OPEN_CLEANUP_INTENT, run_installed_smoke.PRE_OPEN_CLEANUP_VOLUME,
                        run_installed_smoke.PRE_OPEN_CLEANUP_RECEIPT, run_installed_smoke.STOPPED_CLEANUP_INTENT,
                        run_installed_smoke.STOPPED_CLEANUP_VOLUME, run_installed_smoke.STOPPED_CLEANUP_RECEIPT,
                        "first-open-terminal-receipt.json",
                    ):
                        (self.root / name).unlink(missing_ok=True)
                    capture_cleanup_volume.reset_mock()
                    delete_completed_smoke_scope.reset_mock()
                    self.verify.reset_mock()
                    if stopped:
                        opened = {"fixture": scope.name, "operation": "00000000-0000-0000-0000-000000000003",
                                  "artifactDigest": "sha256:" + "a" * 64, "outcome": "committed"}
                        run_installed_smoke.publish_cleanup_record(self.root / "first-open-terminal-receipt.json", opened)
                        intent_path = self.root / run_installed_smoke.STOPPED_CLEANUP_INTENT
                        pin_path = self.root / run_installed_smoke.STOPPED_CLEANUP_VOLUME
                        expected = {"scope": scope_record, "firstOpen": opened, "eligible": True}
                    else:
                        intent_path = self.root / run_installed_smoke.PRE_OPEN_CLEANUP_INTENT
                        pin_path = self.root / run_installed_smoke.PRE_OPEN_CLEANUP_VOLUME
                        expected = {"scope": scope_record, "eligible": True}

                    def stop_after_eligibility(*_args, intent_path=intent_path, expected=expected, pin_path=pin_path):
                        self.assertEqual(run_installed_smoke.read_cleanup_record(intent_path), expected)
                        self.assertFalse(pin_path.exists())
                        raise SystemExit(143)

                    capture_cleanup_volume.side_effect = stop_after_eligibility if interrupted == "capture" else None
                    try:
                        with (
                            patch.object(run_installed_smoke, "retain_pre_open_logs",
                                         side_effect=stop_after_eligibility if interrupted == "logs" else None),
                            self.assertRaises(SystemExit),
                        ):
                            if stopped:
                                run_installed_smoke.dispose_stopped_run(scope, RuntimeError("PLAY stopped"))
                            else:
                                self.fail_before_open()
                    finally:
                        capture_cleanup_volume.side_effect = None
                    self.assertEqual(run_installed_smoke.read_cleanup_record(intent_path), expected)
                    self.assertFalse(pin_path.exists())
                    delete_completed_smoke_scope.assert_not_called()
                    capture_cleanup_volume.reset_mock()
                    with self.assertRaises(FileNotFoundError):
                        run_installed_smoke.verify_cleanup(self.root)
                    capture_cleanup_volume.assert_not_called()
                    self.verify.assert_not_called()

                    # Missing/conflicting native node is never disposal evidence.
                    capture_cleanup_volume.side_effect = RuntimeError("native node absent or changed")
                    with self.assertRaises(RuntimeError):
                        run_installed_smoke.resume_cleanup(self.root)
                    self.assertFalse(pin_path.exists())
                    delete_completed_smoke_scope.assert_not_called()
                    capture_cleanup_volume.side_effect = None
                    capture_cleanup_volume.reset_mock()
                    run_installed_smoke.resume_cleanup(self.root)
                    capture_cleanup_volume.assert_called_once_with(self.owner)
                    delete_completed_smoke_scope.assert_called_once_with(self.owner, {"Name": "volume"})
                    self.assertEqual(run_installed_smoke.read_cleanup_record(pin_path),
                                     {"intent": expected, "volume": {"Name": "volume"}})
                    run_installed_smoke.verify_cleanup(self.root)

    def test_pre_open_volume_pin_must_match_exact_eligibility(self):
        from kind_smoke_scope import capture_cleanup_volume, delete_completed_smoke_scope

        retained = run_installed_smoke.read_cleanup_record(self.root / "scope.json")
        intent = {"scope": retained, "eligible": True}
        run_installed_smoke.publish_cleanup_record(self.root / run_installed_smoke.PRE_OPEN_CLEANUP_INTENT, intent)
        run_installed_smoke.publish_cleanup_record(
            self.root / run_installed_smoke.PRE_OPEN_CLEANUP_VOLUME,
            {"intent": {"scope": {**retained, "namespaceUid": "00000000-0000-0000-0000-000000000003"},
                        "eligible": True}, "volume": {"Name": "volume"}},
        )
        for operation in (run_installed_smoke.resume_cleanup, run_installed_smoke.verify_cleanup):
            with self.assertRaisesRegex(ValueError, "differs from its exact eligibility"):
                operation(self.root)
        capture_cleanup_volume.assert_not_called()
        delete_completed_smoke_scope.assert_not_called()
        self.verify.assert_not_called()

    def test_legacy_already_pinned_pre_open_intent_remains_resumable(self):
        from kind_smoke_scope import capture_cleanup_volume, delete_completed_smoke_scope

        retained = run_installed_smoke.read_cleanup_record(self.root / "scope.json")
        run_installed_smoke.publish_cleanup_record(
            self.root / run_installed_smoke.PRE_OPEN_CLEANUP_INTENT,
            {"scope": retained, "volume": {"Name": "volume"}},
        )
        run_installed_smoke.resume_cleanup(self.root)
        capture_cleanup_volume.assert_not_called()
        delete_completed_smoke_scope.assert_called_once_with(self.owner, {"Name": "volume"})
        run_installed_smoke.verify_cleanup(self.root)

    def test_a_fixture_still_present_fails_verification(self):
        self.fail_before_open()
        self.verify.side_effect = RuntimeError("node still present")
        with self.assertRaises(RuntimeError):
            run_installed_smoke.verify_cleanup(self.root)

    def test_no_record_says_so_instead_of_a_missing_receipt(self):
        with self.assertRaises(ValueError) as caught:
            run_installed_smoke.verify_cleanup(self.root)
        self.assertIn("failed before first OPEN", str(caught.exception))
        self.verify.assert_not_called()

    def test_a_record_for_another_scope_is_refused(self):
        run_installed_smoke.publish_cleanup_record(
            self.root / run_installed_smoke.PRE_OPEN_CLEANUP_RECEIPT,
            {"owner": {**self.owner, "node": "other-node"}, "volume": {"Name": "volume"}, "disposed": True},
        )
        with self.assertRaises(ValueError):
            run_installed_smoke.verify_cleanup(self.root)
        self.verify.assert_not_called()

    def test_an_internally_valid_disposal_for_another_run_is_refused(self):
        other = {"cluster": "firemud-play-abcdef02", "node": "firemud-play-abcdef02-control-plane",
                 "containerId": "c" * 64}
        for receipt, stage in ((run_installed_smoke.PRE_OPEN_CLEANUP_RECEIPT, "first OPEN"),
                               (run_installed_smoke.STOPPED_CLEANUP_RECEIPT, "World termination")):
            with self.subTest(receipt=receipt):
                run_installed_smoke.publish_cleanup_record(
                    self.root / receipt, {"owner": other, "volume": {"Name": "volume"}, "disposed": True},
                )
                with self.assertRaisesRegex(ValueError, "differs from the retained run scope"):
                    run_installed_smoke.verify_unfinished_cleanup(self.root, receipt, stage)
                self.verify.assert_not_called()

    def test_entity_fence_or_proof_failure_retains_backing_and_cause(self):
        scope_record = run_installed_smoke.read_cleanup_record(self.root / "scope.json")
        scope = SimpleNamespace(
            root=self.root, name=self.owner["cluster"], node=self.owner["node"],
            container_id=self.owner["containerId"], node_uid=scope_record["nodeUid"],
            namespace_uid=scope_record["namespaceUid"],
        )
        run_installed_smoke.publish_cleanup_record(
            self.root / "entity-actor-state-intent.json", {"intent": "inert"},
        )
        owner = {"scope": scope_record}
        entity = ModuleType("kind_entity_actor_cleanup")
        entity.fence_entity = Mock(return_value={"proof": "inert"})
        entity.observe_exited_postgres = Mock(return_value=None)
        for stage, failure in (
            ("fence", RuntimeError("native owner refusal")),
            ("fence", TimeoutExpired("inert read", 1)),
            ("proof", OSError("retention refusal")),
        ):
            with self.subTest(stage=stage, failure=type(failure)):
                entity.fence_entity.side_effect = failure if stage == "fence" else None
                with (
                    patch.dict(sys.modules, {entity.__name__: entity}),
                    patch.object(run_installed_smoke, "cleanup_owner", return_value=owner) as read_owner,
                    patch.object(run_installed_smoke, "publish_cleanup_record",
                                 side_effect=failure if stage == "proof" else None),
                    self.assertRaises(run_installed_smoke.PlacementCleanupPending) as caught,
                ):
                    run_installed_smoke.complete_cleanup(self.root, live_scope=scope)
                self.assertIs(caught.exception.__cause__, failure)
                read_owner.assert_called_once_with(self.root, entity_proof_pending=True)
                self.assertFalse((self.root / "smoke-cleanup-receipt.json").exists())
                self.assertFalse((self.root / "entity-actor-cleanup-proof.json").exists())
                sys.modules["kind_smoke_scope"].capture_cleanup_volume.assert_not_called()
                sys.modules["kind_smoke_scope"].delete_completed_smoke_scope.assert_not_called()
                self.verify.assert_not_called()

    def test_stopped_run_retains_volume_before_deletion_and_resumes_exactly(self):
        from kind_smoke_scope import capture_cleanup_volume, delete_completed_smoke_scope

        scope_record = run_installed_smoke.read_cleanup_record(self.root / "scope.json")
        scope = SimpleNamespace(
            root=self.root, name=self.owner["cluster"], node=self.owner["node"],
            container_id=self.owner["containerId"], node_uid=scope_record["nodeUid"],
            namespace_uid=scope_record["namespaceUid"],
        )
        opened = {"fixture": scope.name, "operation": "00000000-0000-0000-0000-000000000003",
                  "artifactDigest": "sha256:" + "a" * 64, "outcome": "committed"}
        run_installed_smoke.publish_cleanup_record(self.root / "first-open-terminal-receipt.json", opened)
        marker = self.root / "stopped-cleanup-intent.json"
        receipt = self.root / run_installed_smoke.STOPPED_CLEANUP_RECEIPT
        volume = {"Name": "volume"}
        expected = {"scope": scope_record, "firstOpen": opened, "eligible": True}
        volume_path = self.root / run_installed_smoke.STOPPED_CLEANUP_VOLUME

        def failed_delete(owner, pin):
            self.assertEqual((owner, pin), (self.owner, volume))
            self.assertEqual(run_installed_smoke.read_cleanup_record(marker), expected)
            self.assertEqual(run_installed_smoke.read_cleanup_record(volume_path),
                             {"intent": expected, "volume": volume})
            raise RuntimeError("synthetic node removed but volume deletion interrupted")

        original = RuntimeError("PLAY stopped")
        delete_completed_smoke_scope.side_effect = failed_delete
        run_installed_smoke.dispose_stopped_run(scope, original)
        self.assertTrue(marker.is_file())
        self.assertFalse(receipt.exists())
        capture_cleanup_volume.assert_called_once_with(self.owner)
        self.assertIn("could not be confirmed", original.__notes__[-1])
        self.verify.assert_not_called()
        delete_completed_smoke_scope.reset_mock()
        delete_completed_smoke_scope.side_effect = None
        capture_cleanup_volume.reset_mock()
        with self.assertRaises(FileNotFoundError):
            run_installed_smoke.verify_cleanup(self.root)
        delete_completed_smoke_scope.assert_not_called()

        # A normal termination marker conflicts with the stopped-run authority.
        termination = self.root / "first-open-termination-receipt.json"
        run_installed_smoke.publish_cleanup_record(termination, {**opened, "outcome": "terminated"})
        with self.assertRaises(ValueError):
            run_installed_smoke.resume_cleanup(self.root)
        with self.assertRaises(ValueError):
            run_installed_smoke.verify_cleanup(self.root)
        with self.assertRaises(ValueError):
            run_installed_smoke.complete_cleanup(self.root)
        delete_completed_smoke_scope.assert_not_called()
        self.verify.assert_not_called()
        termination.unlink()

        run_installed_smoke.resume_cleanup(self.root)
        capture_cleanup_volume.assert_not_called()
        delete_completed_smoke_scope.assert_called_once_with(self.owner, volume)
        self.verify.assert_called_once_with(self.owner, volume)
        self.assertEqual(run_installed_smoke.read_cleanup_record(receipt),
                         {"owner": self.owner, "volume": volume, "disposed": True})
        self.assertFalse((self.root / "smoke-cleanup-receipt.json").exists())

        # An already-confirmed stopped record remains read-only on retry.
        delete_completed_smoke_scope.reset_mock()
        run_installed_smoke.resume_cleanup(self.root)
        delete_completed_smoke_scope.assert_not_called()
        self.assertEqual(self.verify.call_count, 2)

    def test_started_owner_work_without_termination_refuses_new_and_resumed_disposal(self):
        from kind_smoke_scope import capture_cleanup_volume, delete_completed_smoke_scope

        retained = run_installed_smoke.read_cleanup_record(self.root / "scope.json")
        scope = SimpleNamespace(
            root=self.root, name=self.owner["cluster"], node=self.owner["node"],
            container_id=self.owner["containerId"], node_uid=retained["nodeUid"],
            namespace_uid=retained["namespaceUid"],
        )
        opened = {"fixture": scope.name, "operation": "00000000-0000-0000-0000-000000000003",
                  "artifactDigest": "sha256:" + "a" * 64, "outcome": "committed"}
        run_installed_smoke.publish_cleanup_record(self.root / "first-open-terminal-receipt.json", opened)
        (self.root / "actor-owner").mkdir()
        intent = {"scope": retained, "firstOpen": opened, "eligible": True}
        volume = {"intent": intent, "volume": {"Name": "volume"}}
        intent_path = self.root / run_installed_smoke.STOPPED_CLEANUP_INTENT
        volume_path = self.root / run_installed_smoke.STOPPED_CLEANUP_VOLUME
        message = "first-open-termination-receipt.json is missing"
        for started in ("entity-actor-state-intent.json", "actor-owner/capability.json",
                        run_installed_smoke.WORLD_TERMINATION_DISPATCH):
            with self.subTest(started=started):
                marker = self.root / started
                run_installed_smoke.publish_cleanup_record(marker, {"started": "inert"})
                failure = RuntimeError("PLAY stopped")
                run_installed_smoke.dispose_stopped_run(scope, failure)
                self.assertIn(message, failure.__notes__[-1])
                self.assertIn(started, failure.__notes__[-1])
                self.assertFalse(intent_path.exists())
                for operation in (run_installed_smoke.resume_cleanup, run_installed_smoke.verify_cleanup):
                    with self.assertRaisesRegex(run_installed_smoke.StartedOwnerWorkPending, message):
                        operation(self.root)
                # An eligible intent and pin retained by an interrupted disposal do not override it.
                run_installed_smoke.publish_cleanup_record(intent_path, intent)
                run_installed_smoke.publish_cleanup_record(volume_path, volume)
                with self.assertRaisesRegex(run_installed_smoke.StartedOwnerWorkPending, message):
                    run_installed_smoke.resume_cleanup(self.root)
                self.assertEqual(run_installed_smoke.read_cleanup_record(volume_path), volume)
                for path in (intent_path, volume_path, marker):
                    path.unlink()
        capture_cleanup_volume.assert_not_called()
        delete_completed_smoke_scope.assert_not_called()
        self.verify.assert_not_called()

    def test_first_open_receipts_keep_the_authenticated_path(self):
        self.fail_before_open()
        (self.root / "first-open-terminal-receipt.json").write_text("{}")
        self.verify.reset_mock()
        with self.assertRaises(ValueError):
            run_installed_smoke.verify_cleanup(self.root)
        self.verify.assert_not_called()


if __name__ == "__main__":
    unittest.main()
