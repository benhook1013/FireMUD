import hashlib
import threading
import unittest
from concurrent.futures import ThreadPoolExecutor
from copy import deepcopy
from unittest.mock import Mock, patch

from kind_application_custody import (
    FixtureCustodyUnavailable,
    FixtureInstallationCustody,
    OwnerImageIdentity,
    OwnerObservedImage,
    require_closed_mounts,
    verify_fixed_pod_incarnations,
    verify_immutable_projected_inputs,
)

ARTIFACT = b'{"disposableTest":true}\n'
PIN = "sha256:" + hashlib.sha256(ARTIFACT).hexdigest()
NS = "run-fixture"
IMAGE = "example.invalid/fixture@" + PIN


class FixtureApplicationCustodyTest(unittest.TestCase):
    def test_quarantine_is_scoped_to_an_owned_mutation_and_stays_closed(self):
        custody = FixtureInstallationCustody("run", PIN)
        calls = []
        with self.assertRaises(FixtureCustodyUnavailable):
            custody.quarantine_uncertain_mutation()
        custody.mutate_installation(custody.quarantine_uncertain_mutation)
        with self.assertRaises(FixtureCustodyUnavailable):
            custody.mutate_installation(lambda: calls.append("unexpected mutation"))
        with self.assertRaises(FixtureCustodyUnavailable):
            custody.seal("operation", ARTIFACT, lambda: calls.append("unexpected seal"))
        with self.assertRaises(FixtureCustodyUnavailable):
            custody.cleanup(lambda: calls.append("unexpected proof"), lambda: calls.append("unexpected cleanup"))
        FixtureInstallationCustody("separate", PIN).mutate_installation(lambda: calls.append("separate install"))
        self.assertEqual(calls, ["separate install"])

    def test_install_seal_current_terminal_cleanup(self):
        custody = FixtureInstallationCustody("run", PIN)
        calls = []
        custody.mutate_installation(lambda: calls.append("install"))
        custody.seal("operation", ARTIFACT, lambda: calls.append("verify"))
        custody.require_current()
        with self.assertRaises(FixtureCustodyUnavailable):
            custody.mutate_installation(lambda: calls.append("unexpected install"))
        with self.assertRaises(FixtureCustodyUnavailable):
            custody.cleanup(lambda: ("operation", PIN, "pending"), lambda: calls.append("unexpected teardown"))
        with self.assertRaises(FixtureCustodyUnavailable):
            custody.cleanup(lambda: ("other", PIN, "committed"), lambda: calls.append("unexpected teardown"))
        with self.assertRaises(FixtureCustodyUnavailable):
            other_digest = "sha256:" + PIN[7:-1] + ("0" if PIN[-1] != "0" else "1")
            self.assertNotEqual(other_digest, PIN)
            custody.cleanup(
                lambda: ("operation", other_digest, "committed"),
                lambda: calls.append("unexpected teardown"),
            )
        custody.cleanup(lambda: ("operation", PIN, "committed"), lambda: calls.append("teardown"))
        self.assertEqual(calls, ["install", "verify", "verify", "teardown"])
        with self.assertRaises(FixtureCustodyUnavailable):
            custody.require_current()
        with self.assertRaises(FixtureCustodyUnavailable):
            custody.cleanup(lambda: ("operation", PIN, "committed"), lambda: calls.append("duplicate"))

    def test_post_open_world_uncertainty_blocks_cleanup_even_when_callback_raises(self):
        custody = FixtureInstallationCustody("run", PIN)
        world = Mock(uncertain=False)
        terminal = Mock(return_value=("operation", PIN, "committed"))
        remove = Mock()
        with patch("kind_application_custody.KindInstallationHold", return_value=world):
            hold = custody.seal("operation", ARTIFACT, lambda: None)
        with (
            self.assertRaisesRegex(RuntimeError, "fixture continuation"),
            custody.track_post_open_world_hold(hold),
        ):
            with self.assertRaisesRegex(FixtureCustodyUnavailable, "post-OPEN World hold"):
                custody.cleanup(terminal, remove)
            world.uncertain = True
            raise RuntimeError("fixture continuation")
        with self.assertRaisesRegex(FixtureCustodyUnavailable, "post-OPEN World hold"):
            custody.cleanup(terminal, remove)
        terminal.assert_not_called()
        remove.assert_not_called()

    def test_post_open_world_entry_and_first_open_cleanup_use_separate_evidence(self):
        for initially_uncertain in (False, True):
            with self.subTest(initially_uncertain=initially_uncertain):
                custody = FixtureInstallationCustody("run", PIN)
                world = Mock(uncertain=initially_uncertain)
                with patch("kind_application_custody.KindInstallationHold", return_value=world):
                    hold = custody.seal("operation", ARTIFACT, lambda: None)
                continued = Mock()
                if initially_uncertain:
                    with (
                        self.assertRaisesRegex(FixtureCustodyUnavailable, "requires a clean World release"),
                        custody.track_post_open_world_hold(hold),
                    ):
                        continued()
                    continued.assert_not_called()
                else:
                    with custody.track_post_open_world_hold(hold):
                        continued()
                    continued.assert_called_once_with()
                remove = Mock()
                custody.cleanup(lambda: ("operation", PIN, "committed"), remove)
                remove.assert_called_once_with()

    def test_removal_retry_rechecks_exact_terminal_and_never_reopens_seal(self):
        custody = FixtureInstallationCustody("run", PIN)
        custody.seal("operation", ARTIFACT, lambda: None)
        attempts = []

        def remove():
            attempts.append("remove")
            if len(attempts) == 1:
                raise OSError("disposable removal was interrupted")

        def terminal():
            return ("operation", PIN, "committed")

        with self.assertRaisesRegex(OSError, "removal was interrupted"):
            custody.cleanup(terminal, remove)
        for preserve_seal in (
            custody.require_current,
            lambda: custody.mutate_installation(remove),
            lambda: custody.seal("operation", ARTIFACT, remove),
            lambda: custody.cleanup(lambda: ("operation", PIN, "aborted"), remove),
            lambda: custody.cleanup(lambda: ("different", PIN, "committed"), remove),
        ):
            with self.assertRaises(FixtureCustodyUnavailable):
                preserve_seal()
        self.assertEqual(attempts, ["remove"])
        custody.cleanup(terminal, remove)
        with self.assertRaises(FixtureCustodyUnavailable):
            custody.cleanup(terminal, remove)
        self.assertEqual(attempts, ["remove", "remove"])

    def test_sealing_waits_for_all_nested_mutations_to_return(self):
        custody = FixtureInstallationCustody("run", PIN)
        writes = []

        def verify():
            self.assertEqual(writes, ["inner", "outer"])

        def try_seal():
            with self.assertRaisesRegex(FixtureCustodyUnavailable, "mutation is still active"):
                custody.seal("operation", ARTIFACT, verify)
            writes.append("inner")

        def install():
            custody.mutate_installation(try_seal)
            with self.assertRaisesRegex(FixtureCustodyUnavailable, "mutation is still active"):
                custody.seal("operation", ARTIFACT, verify)
            writes.append("outer")

        custody.mutate_installation(install)
        custody.seal("operation", ARTIFACT, verify)
        custody.require_current()

    def test_exception_releases_mutation_tracking(self):
        custody = FixtureInstallationCustody("run", PIN)

        def fail():
            raise RuntimeError("installation operation failed")

        with self.assertRaisesRegex(RuntimeError, "operation failed"):
            custody.mutate_installation(fail)
        custody.seal("operation", ARTIFACT, lambda: None)

    def test_queued_callers_share_only_a_complete_check_that_began_after_they_asked(self):
        for fails in (False, True):
            with self.subTest(fails=fails):
                custody = FixtureInstallationCustody("run", PIN)
                running, release, checks = threading.Event(), threading.Event(), []

                def verify(*, events=(running, release), seen=checks, refuse=fails):
                    seen.append(len(seen))
                    if len(seen) == 2:
                        events[0].set()
                        self.assertTrue(events[1].wait(5))
                    elif len(seen) == 3 and refuse:
                        raise FixtureCustodyUnavailable("changed")

                custody.seal("operation", ARTIFACT, verify)
                with ThreadPoolExecutor(max_workers=4) as callers:
                    first = callers.submit(custody.require_current)
                    self.assertTrue(running.wait(5))
                    lock = custody._lock
                    registered = threading.Event()
                    registration_lock = threading.Lock()
                    registrations = []

                    class ObservedLock:
                        def __enter__(self):
                            # require_current has captured asked_after before entering this lock.
                            with registration_lock:
                                registrations.append(1)
                                if len(registrations) == 3:
                                    registered.set()
                            return lock.__enter__()

                        def __exit__(self, *exc):
                            return lock.__exit__(*exc)

                    custody._lock = ObservedLock()
                    try:
                        queued = [callers.submit(custody.require_current) for _ in range(3)]
                        self.assertTrue(registered.wait(5))
                    finally:
                        release.set()
                    first.result(5)
                    refused = [type(call.exception(5)) for call in queued]
                self.assertEqual(len(checks), 3)
                self.assertEqual(refused, [FixtureCustodyUnavailable if fails else type(None)] * 3)
                if not fails:
                    custody.require_current()
                    self.assertEqual(len(checks), 4)

    def test_currentness_loss_quarantines_but_retains_exact_terminal_cleanup(self):
        custody = FixtureInstallationCustody("run", PIN)
        reads = iter([True, False])
        def prove():
            if not next(reads):
                raise FixtureCustodyUnavailable("fixture no longer current")
        custody.seal("operation", ARTIFACT, prove)
        with self.assertRaises(FixtureCustodyUnavailable):
            custody.require_current()
        with self.assertRaises(FixtureCustodyUnavailable):
            custody.require_current()
        custody.cleanup(lambda: ("operation", PIN, "aborted"), lambda: None)

    def test_fixed_pod_members_require_exact_runtime_digest_and_incarnation(self):
        pod = {
            "apiVersion": "v1", "kind": "Pod",
            "metadata": {"name": "fixture", "namespace": NS, "uid": "pod-1"},
            "spec": {"restartPolicy": "Never", "automountServiceAccountToken": False,
                     "containers": [{"name": "app", "image": IMAGE}],
                     "initContainers": [{"name": "init", "image": IMAGE}]},
            "status": {"phase": "Running",
                       "containerStatuses": [{"name": "app", "imageID": IMAGE, "containerID": "app-1",
                                              "restartCount": 0, "state": {"running": {}}}],
                       "initContainerStatuses": [{"name": "init", "imageID": IMAGE, "containerID": "init-1",
                                                  "restartCount": 0, "state": {"terminated": {"exitCode": 0}}}]},
        }
        expected = {"fixture": {("APPLICATION", "app"): IMAGE, ("INIT", "init"): IMAGE}}
        self.assertEqual(verify_fixed_pod_incarnations(expected, [pod], NS), {
            ("fixture", "APPLICATION", "app"): ("pod-1", "app-1"),
            ("fixture", "INIT", "init"): ("pod-1", "init-1"),
        })
        for member_type in ("containers", "initContainers"):
            never = deepcopy(pod)
            never["spec"][member_type][0].update(restartPolicy="Never", restartPolicyRules=[])
            self.assertEqual(len(verify_fixed_pod_incarnations(expected, [never], NS)), 2)
            for override in (
                {"restartPolicy": "Always"},
                {"restartPolicy": "OnFailure"},
                {"restartPolicy": "Never", "restartPolicyRules": [{"action": "Restart"}]},
                {"restartPolicyRules": None},
            ):
                with self.subTest(member_type=member_type, override=override):
                    changed = deepcopy(pod)
                    changed["spec"][member_type][0].update(override)
                    with self.assertRaisesRegex(FixtureCustodyUnavailable, "must not enable container restarts"):
                        verify_fixed_pod_incarnations(expected, [changed], NS)
        changed = deepcopy(pod)
        changed["metadata"]["ownerReferences"] = [{"name": "controller"}]
        with self.assertRaises(FixtureCustodyUnavailable):
            verify_fixed_pod_incarnations(expected, [changed], NS)
        changed = deepcopy(pod)
        changed["status"]["initContainerStatuses"] = []
        with self.assertRaises(FixtureCustodyUnavailable):
            verify_fixed_pod_incarnations(expected, [changed], NS)
        changed = deepcopy(pod)
        changed["status"]["containerStatuses"][0]["imageID"] = "sha256:" + ("0" * 64)
        with self.assertRaises(FixtureCustodyUnavailable):
            verify_fixed_pod_incarnations(expected, [changed], NS)

    def test_observed_import_alias_requires_exact_node_container_and_config(self):
        config = "sha256:" + ("b" * 64)
        alias = "example.invalid/imported"
        pod = {
            "apiVersion": "v1", "kind": "Pod",
            "metadata": {"name": "fixture", "namespace": NS, "uid": "pod-1"},
            "spec": {"restartPolicy": "Never", "automountServiceAccountToken": False,
                     "nodeName": "kind-node", "containers": [{"name": "app", "image": IMAGE}]},
            "status": {"phase": "Running",
                       "containerStatuses": [{"name": "app", "imageID": alias, "containerID": "app-1",
                                              "restartCount": 0, "state": {"running": {}}}]},
        }
        expected = {"fixture": {("APPLICATION", "app"): IMAGE}}
        with self.assertRaises(FixtureCustodyUnavailable):
            verify_fixed_pod_incarnations(expected, [pod], NS)
        key = ("node-uid", "pod-1", "app-1")
        row = OwnerObservedImage(alias, PIN, config)
        owner = OwnerImageIdentity("kind-node", "node-uid", {IMAGE: config}, {key: row})
        self.assertEqual(verify_fixed_pod_incarnations(expected, [pod], NS, owner_images=owner),
                         {("fixture", "APPLICATION", "app"): ("pod-1", "app-1")})
        for bad in (
            OwnerImageIdentity("other", "node-uid", {IMAGE: config}, {key: row}),
            OwnerImageIdentity("kind-node", "node-uid", {IMAGE: PIN}, {key: row}),
            OwnerImageIdentity("kind-node", "node-uid", {IMAGE: config},
                               {("node-uid", "pod-2", "app-1"): row}),
            OwnerImageIdentity("kind-node", "node-uid", {IMAGE: config},
                               {("node-uid", "pod-1", "app-2"): row}),
        ):
            with self.assertRaises(FixtureCustodyUnavailable):
                verify_fixed_pod_incarnations(expected, [pod], NS, owner_images=bad)
        conflicting = deepcopy(pod)
        conflicting["status"]["containerStatuses"][0]["imageID"] = f"example.invalid/imported@{config}"
        row = OwnerObservedImage(f"example.invalid/imported@{config}", PIN, config)
        contradicting_owner = OwnerImageIdentity("kind-node", "node-uid", {IMAGE: config}, {key: row})
        with self.assertRaises(FixtureCustodyUnavailable):
            verify_fixed_pod_incarnations(expected, [conflicting], NS, owner_images=contradicting_owner)

    def test_immutable_inputs_must_match_pinned_shape_without_returning_contents(self):
        item = {
            "apiVersion": "v1", "kind": "Secret",
            "metadata": {"name": "fixture", "namespace": NS, "uid": "secret-1"},
            "immutable": True, "type": "Opaque", "data": {"dummy": "dGVzdA=="},
        }
        expected = {("Secret", "fixture"): {"type": "Opaque", "data": {"dummy": "dGVzdA=="}}}
        self.assertEqual(verify_immutable_projected_inputs(expected, [item], NS),
                         {("Secret", "fixture"): "secret-1"})
        with self.assertRaises(FixtureCustodyUnavailable):
            verify_immutable_projected_inputs(expected, [{**item, "immutable": False}], NS)
        with self.assertRaises(FixtureCustodyUnavailable):
            verify_immutable_projected_inputs(expected, [{**item, "data": {}}], NS)
        with self.assertRaises(FixtureCustodyUnavailable):
            verify_immutable_projected_inputs(expected, [{**item, "kind": "PersistentVolumeClaim"}], NS)


    def test_mount_scope_refuses_writable_unknown_and_token_sources(self):
        workload = {"spec": {
            "volumes": [{"name": "credentials", "projected": {
                "sources": [{"secret": {"name": "fixture"}}],
            }}],
            "containers": [{"volumeMounts": [{"name": "credentials", "readOnly": True}]}],
        }}
        pinned = {("Secret", "fixture")}
        require_closed_mounts([workload], pinned)
        changed = deepcopy(workload)
        changed["spec"]["containers"][0]["volumeMounts"][0]["readOnly"] = False
        with self.assertRaises(FixtureCustodyUnavailable):
            require_closed_mounts([changed], pinned)
        changed = deepcopy(workload)
        changed["spec"]["volumes"][0]["projected"]["sources"].append({"serviceAccountToken": {}})
        with self.assertRaises(FixtureCustodyUnavailable):
            require_closed_mounts([changed], pinned)
        changed = deepcopy(workload)
        changed["spec"]["volumes"] = [{"name": "credentials", "persistentVolumeClaim": {"claimName": "shared"}}]
        with self.assertRaises(FixtureCustodyUnavailable):
            require_closed_mounts([changed], pinned)
        with self.assertRaises(FixtureCustodyUnavailable):
            require_closed_mounts([workload], set())


if __name__ == "__main__":
    unittest.main()
