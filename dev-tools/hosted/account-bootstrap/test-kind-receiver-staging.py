"""Bounded safe visibility checks for already pinned receiver lineages."""

import ast
import hashlib
import json
import re
import sys
import unittest
from copy import deepcopy
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock

sys.path.insert(0, str(Path(__file__).resolve().parent / "installed-smoke"))
from kind_receiver_staging import (
    InitialReceiverStage,
    _receiver_lifecycle_evidence,
    exact_staged_receiver,
    receiver_pod_cohort,
    receiver_staging_pin,
    wait_for_staged_receivers,
)


class ReceiverStagingTest(unittest.TestCase):
    def setUp(self):
        self.dep = {
            "metadata": {"name": "account-service", "uid": "dep", "generation": 1},
            "spec": {"selector": {"matchLabels": {"app": "account"}}},
            "status": {"observedGeneration": 1, "updatedReplicas": 1},
        }
        self.rs = {"metadata": {"uid": "rs", "ownerReferences": [
            {"controller": True, "kind": "Deployment", "uid": "dep"},
        ]}}
        self.pod = {"metadata": {"uid": "pod", "ownerReferences": [
            {"controller": True, "kind": "ReplicaSet", "uid": "rs"},
        ]}, "status": {"phase": "Running"}}
        self.expected = {"account-service": receiver_staging_pin(self.dep, self.pod, "account-service")}

    def observation(self, pods):
        return {"account-service": (self.dep, self.rs, receiver_pod_cohort(pods, strict=True))}

    def test_zero_is_transitional_but_same_pod_must_return_before_deadline(self):
        expected = self.observation([self.pod])
        observe = Mock(side_effect=[self.observation([]), expected])
        pause = Mock()
        self.assertEqual(wait_for_staged_receivers(
            observe, self.expected, exact_staged_receiver, seconds=2,
            clock=Mock(side_effect=[0, 0.5, 1]), pause=pause,
        ), expected)
        pause.assert_called_once_with(0.25)
        self.assertEqual([entry.args for entry in observe.call_args_list], [(2,), (2,)])

    def test_running_pod_waits_for_both_deployment_status_facts(self):
        ready = self.observation([self.pod])
        observe = Mock(side_effect=[
            {"account-service": ({**self.dep, "status": status}, self.rs, [self.pod])}
            for status in (
                {"observedGeneration": 0, "updatedReplicas": 1},
                {"observedGeneration": 1, "updatedReplicas": 0},
            )
        ] + [ready])
        pause = Mock()
        self.assertEqual(wait_for_staged_receivers(
            observe, self.expected, exact_staged_receiver, seconds=2,
            clock=Mock(side_effect=[0, 0.25, 0.5, 0.75]), pause=pause,
        ), ready)
        self.assertEqual([entry.args for entry in observe.call_args_list], [(2,), (2,), (2,)])
        self.assertEqual([entry.args for entry in pause.call_args_list], [(0.25,), (0.25,)])

    def test_changed_or_multiple_pods_refuse_without_retry(self):
        foreign = {"metadata": {**self.pod["metadata"], "uid": "foreign"}, "status": {"phase": "Pending"}}
        for pods in ([foreign], [self.pod, self.pod]):
            with self.subTest(pods=pods):
                observe = Mock(return_value=self.observation(pods))
                pause = Mock()
                with self.assertRaisesRegex(ValueError, "Staged Pod identity changed: account-service"):
                    wait_for_staged_receivers(observe, self.expected, exact_staged_receiver, seconds=2, pause=pause)
                observe.assert_called_once()
                pause.assert_not_called()

    def test_deleting_and_nonrunning_pins_are_not_filtered_to_zero(self):
        deleting = {**self.pod, "metadata": {**self.pod["metadata"], "deletionTimestamp": "recorded"}}
        pending = {**self.pod, "status": {"phase": "Pending"}}
        for pods in ([deleting], [pending], [self.pod, deleting]):
            with self.subTest(pods=pods):
                observe = Mock(return_value=self.observation(pods))
                pause = Mock()
                with self.assertRaisesRegex(ValueError, "Staged Pod"):
                    wait_for_staged_receivers(observe, self.expected, exact_staged_receiver, seconds=2, pause=pause)
                observe.assert_called_once()
                pause.assert_not_called()
        self.assertEqual(receiver_pod_cohort([deleting, pending, self.pod], strict=False), [self.pod])

    def test_changed_replicaset_or_deployment_is_not_transitional(self):
        for row in (
            ({**self.dep, "metadata": {**self.dep["metadata"], "generation": 2}}, self.rs, []),
            (self.dep, {"metadata": {**self.rs["metadata"], "uid": "different-rs"}}, []),
        ):
            with self.subTest(row=row):
                observe = Mock(return_value={"account-service": row})
                with self.assertRaisesRegex(ValueError, "Deployment or ReplicaSet identity changed"):
                    wait_for_staged_receivers(observe, self.expected, exact_staged_receiver, seconds=2)
                observe.assert_called_once()

    def test_missing_at_deadline_names_workload(self):
        with self.assertRaisesRegex(TimeoutError, "account-service"):
            wait_for_staged_receivers(
                Mock(return_value=self.observation([])), self.expected, exact_staged_receiver,
                seconds=1, clock=Mock(side_effect=[0, 1]),
            )


class InitialReceiverStageTest(unittest.TestCase):
    def setUp(self):
        self.workload = "account-service"
        self.stage = InitialReceiverStage(self.workload)
        template = {"metadata": {"labels": {"app": "account"}}, "spec": {"containers": [{"name": "receiver"}]}}
        self.deployment = {
            "apiVersion": "apps/v1", "kind": "Deployment",
            "metadata": {"name": self.workload, "namespace": "dev", "uid": "dep", "generation": 1},
            "spec": {"replicas": 1, "strategy": {"type": "Recreate"},
                     "selector": {"matchLabels": {"app": "account"}}, "template": template},
        }
        self.replica_set = {
            "apiVersion": "apps/v1", "kind": "ReplicaSet",
            "metadata": {"name": "account-service-owned", "namespace": "dev", "uid": "rs", "generation": 1,
                         "labels": {"app": "account", "pod-template-hash": "owned"},
                         "ownerReferences": [{"controller": True, "kind": "Deployment", "uid": "dep",
                                              "name": self.workload, "apiVersion": "apps/v1"}]},
            "spec": {"replicas": 1, "selector": {"matchLabels": {"app": "account", "pod-template-hash": "owned"}},
                     "template": {
                **template, "metadata": {"labels": {"app": "account", "pod-template-hash": "owned"}},
            }},
        }

    def pod(self, uid, controller="rs", *, deleting=False):
        return {
            "apiVersion": "v1", "kind": "Pod",
            "metadata": {"name": f"account-service-owned-{uid}", "namespace": "dev", "uid": uid,
                         "labels": {"app": "account", "pod-template-hash": "owned"},
                         "ownerReferences": [{"controller": True, "kind": "ReplicaSet", "uid": controller,
                                              "name": "account-service-owned", "apiVersion": "apps/v1"}],
                         **({"deletionTimestamp": "seen"} if deleting else {})},
            "status": {"phase": "Running"},
        }

    def test_lifecycle_evidence_summarizes_ready_and_terminating_receivers(self):
        new = self.pod("new")
        old = self.pod("old", deleting=True)
        new["status"]["conditions"] = [{"type": "Ready", "status": "True"}]
        old["status"]["conditions"] = [{"type": "Ready", "status": "False"}]
        self.replica_set["metadata"]["annotations"] = {"deployment.kubernetes.io/revision": "12"}
        self.assertEqual(
            _receiver_lifecycle_evidence(self.replica_set, [new, old]),
            "candidates=2 replicaSets=1 revision=12 ownership=exact-deployment-and-replicaset "
            "states=[Running/Ready=False/deleting=true:1,Running/Ready=True/deleting=false:1]",
        )
        self.assertIsNone(self.stage.observe(self.deployment, [self.replica_set], [new, old]))
        self.assertEqual(self.stage.observe(self.deployment, [self.replica_set], [new]), (self.deployment, new))

    def test_lifecycle_evidence_omits_unrecognized_metadata(self):
        pod = self.pod("synthetic-identity")
        pod["status"] = {"phase": "fixture-metadata", "conditions": [{"type": "Ready", "status": "fixture-status"}]}
        self.replica_set["metadata"]["annotations"] = {"deployment.kubernetes.io/revision": "fixture-revision"}
        self.assertEqual(
            _receiver_lifecycle_evidence(self.replica_set, [pod]),
            "candidates=1 replicaSets=1 revision=unknown ownership=exact-deployment-and-replicaset "
            "states=[unknown/Ready=unknown/deleting=false:1]",
        )

    def test_lifecycle_evidence_retains_only_bounded_failure_reasons(self):
        old, new = self.pod("old"), self.pod("new")
        old["status"] = {
            "phase": "Failed", "reason": "Evicted", "message": "private detail",
            "containerStatuses": [{"name": "private-container-id", "state": {"terminated": {
                "reason": "OOMKilled", "exitCode": 137, "message": "private container data",
            }}, "lastState": {"terminated": {"reason": "private-reason", "exitCode": "private-exit"}}}],
        }
        new["status"] = {"phase": "Pending", "conditions": [{
            "type": "PodScheduled", "status": "False", "reason": "Unschedulable", "message": "private event",
        }]}
        result = _receiver_lifecycle_evidence(self.replica_set, [old, new])
        self.assertIn("Failed/PodReason=Evicted", result)
        self.assertIn("Failed/containerStatuses/state=OOMKilled/exit=137", result)
        self.assertIn("Pending/SchedulingReason=Unschedulable", result)
        self.assertNotIn("private", result)
        with self.assertRaisesRegex(ValueError, "Multiple nondeleting exact receiver Pods"):
            self.stage.observe(self.deployment, [self.replica_set], [old, new])

    def test_drains_verified_terminating_pod_only_before_receiver_pin(self):
        old, new = self.pod("old", deleting=True), self.pod("new")
        self.assertIsNone(self.stage.observe(self.deployment, [], []))
        self.assertIsNone(self.stage.observe(self.deployment, [self.replica_set], [old, new]))
        self.assertIn("same-ReplicaSet terminating", self.stage.wait_reason)
        self.assertEqual(self.stage.observe(self.deployment, [self.replica_set], [new]), (self.deployment, new))
        pin = receiver_staging_pin(self.deployment, new, self.workload)
        with self.assertRaisesRegex(ValueError, "not the original Running receiver"):
            exact_staged_receiver(self.workload,
                                  (self.deployment, self.replica_set, [self.pod("new", deleting=True)]), pin)

    def test_foreign_terminating_and_multiple_live_are_not_transitional(self):
        for pods, message in (
            ([self.pod("foreign", "other", deleting=True)], "Foreign or mismatched Pod"),
            ([self.pod("one"), self.pod("two")], "Multiple nondeleting"),
        ):
            with self.subTest(pods=pods), self.assertRaisesRegex(ValueError, message):
                self.stage.observe(self.deployment, [self.replica_set], pods)

    def test_replica_set_and_template_must_not_change_after_staging(self):
        self.assertIsNone(self.stage.observe(self.deployment, [self.replica_set], []))
        different = {**self.replica_set, "metadata": {**self.replica_set["metadata"], "uid": "replaced"},
                     "spec": self.replica_set["spec"]}
        with self.assertRaisesRegex(ValueError, "ReplicaSet changed"):
            self.stage.observe(self.deployment, [different], [])

    def test_mismatched_template_refuses_before_any_receiver_is_selected(self):
        different = {**self.replica_set, "spec": {"replicas": 1, "selector": {"matchLabels": {"app": "account", "pod-template-hash": "owned"}},
                     "template": {
            **self.replica_set["spec"]["template"], "spec": {"containers": [{"name": "other"}]},
        }}}
        with self.assertRaisesRegex(ValueError, "diverges from authored receiver template"):
            self.stage.observe(self.deployment, [different], [])


    def test_wrong_terminating_owner_or_workload_refuses(self):
        for target, value in (("name", "wrong"), ("apiVersion", "v1"), ("kind", "Deployment")):
            pod = self.pod("old", deleting=True)
            pod["metadata"]["ownerReferences"][0][target] = value
            with self.subTest(target=target), self.assertRaisesRegex(ValueError, "Foreign or mismatched Pod"):
                InitialReceiverStage(self.workload).observe(self.deployment, [self.replica_set], [pod])
        pod = self.pod("old", deleting=True)
        pod["metadata"]["labels"]["app"] = "other"
        with self.assertRaisesRegex(ValueError, "Foreign or mismatched Pod"):
            self.stage.observe(self.deployment, [self.replica_set], [pod])

    def test_wrong_replica_set_owner_and_complete_selector_refuse_even_with_empty_pods(self):
        for target, value in (("name", "wrong"), ("apiVersion", "v1")):
            rs = deepcopy(self.replica_set)
            rs["metadata"]["ownerReferences"][0][target] = value
            with self.subTest(target=target), self.assertRaisesRegex(ValueError, "ReplicaSet authority"):
                self.stage.observe(self.deployment, [rs], [])
        rs = deepcopy(self.replica_set)
        rs["spec"]["selector"]["matchExpressions"] = [{"key": "x", "operator": "Exists"}]
        with self.assertRaisesRegex(ValueError, "ReplicaSet selector"):
            self.stage.observe(self.deployment, [rs], [])

    def test_wrong_namespace_and_wrong_replicaset_name_do_not_drain(self):
        pod = self.pod("old", deleting=True)
        pod["metadata"]["namespace"] = "different"
        with self.assertRaisesRegex(ValueError, "Invalid Pod identity"):
            self.stage.observe(self.deployment, [self.replica_set], [pod])
        rs = deepcopy(self.replica_set)
        rs["metadata"]["name"] = "foreign-owned"
        with self.assertRaisesRegex(ValueError, "ReplicaSet selector or hash"):
            InitialReceiverStage(self.workload).observe(self.deployment, [rs], [])

    def test_changed_deployment_generation_after_initial_empty_is_not_transitional(self):
        self.assertIsNone(self.stage.observe(self.deployment, [], []))
        self.deployment["metadata"]["generation"] = 2
        with self.assertRaisesRegex(ValueError, "Deployment changed"):
            self.stage.observe(self.deployment, [self.replica_set], [])

    def test_changed_replica_set_generation_after_empty_pods_is_not_transitional(self):
        self.assertIsNone(self.stage.observe(self.deployment, [self.replica_set], []))
        self.replica_set["metadata"]["generation"] = 2
        with self.assertRaisesRegex(ValueError, "ReplicaSet changed"):
            self.stage.observe(self.deployment, [self.replica_set], [])

    def test_noncontroller_metadata_change_is_not_normalized(self):
        rs = deepcopy(self.replica_set)
        rs["spec"]["template"]["metadata"]["creationTimestamp"] = None
        self.assertIsNone(self.stage.observe(self.deployment, [rs], []))
        bad = deepcopy(rs)
        bad["spec"]["template"]["metadata"]["finalizers"] = ["example.test/not-authored"]
        with self.assertRaisesRegex(ValueError, "ReplicaSet diverges"):
            InitialReceiverStage(self.workload).observe(self.deployment, [bad], [])

class ReadinessReceiptQueryTest(unittest.TestCase):
    def test_receipt_read_binds_the_selected_operation(self):
        source = Path(__file__).with_name("installed-smoke") / "kind_smoke_receivers.py"
        module = ast.parse(source.read_text(encoding="utf-8"))
        deliver = next(node for node in module.body if isinstance(node, ast.FunctionDef) and node.name == "deliver")
        receipt = next(
            stmt.value for stmt in deliver.body
            if isinstance(stmt, ast.Assign) and any(
                isinstance(target, ast.Name) and target.id == "receipt" for target in stmt.targets
            )
        )
        self.assertIsInstance(receipt, ast.Call)
        self.assertEqual(ast.unparse(receipt.func), "sql")
        [query] = receipt.args
        self.assertIsInstance(query, ast.JoinedStr)
        before, operation, after = query.values
        self.assertIn("FROM account_jwt_readiness_probe_entries", before.value)
        self.assertTrue(before.value.endswith("WHERE rotation_operation_id = '"))
        self.assertIsInstance(operation, ast.FormattedValue)
        self.assertEqual(ast.unparse(operation.value), "UUID(plan['operation_id'])")
        self.assertTrue(after.value.startswith("'"))
        self.assertIn("ORDER BY validator_id, token_profile, probe_kind", after.value)


class ReadinessFailureDetailsTest(unittest.TestCase):
    def test_only_bounded_fields_from_accounts_log_lines_are_kept(self):
        root = Path(__file__).resolve().parents[3]
        source = (Path(__file__).with_name("installed-smoke") / "kind_smoke_receivers.py").read_text()
        selected = [node for node in ast.parse(source).body
                    if isinstance(node, ast.FunctionDef) and node.name == "readiness_failure_details"]
        namespace = {"re": re}
        exec(compile(ast.Module(selected, []), "kind_smoke_receivers.py", "exec"), namespace)  # noqa: S102 - runs one pure helper from this repo
        details = namespace["readiness_failure_details"]
        delivery = "Installed readiness delivery failed phase=claim-delivery error=a.b.C$D"
        probe = "Installed readiness probe failed validator=account-service status=DEADLINE_EXCEEDED elapsed_ms=15003"
        self.assertEqual(
            [line.removeprefix("Installed readiness ") for line in (probe, delivery)],
            details(f"x {probe}\nsecret=1\ny {delivery}\nz {delivery} token=abc\n"),
        )
        # A reworded log line would silently lose the reason again.
        service = root / "services/account-service/src/main/java/net/firedevops/firemud/accountservice/service/session"
        for name, template in (
            ("AccountInstalledFixtureReadiness", "Installed readiness delivery failed phase={} error={}"),
            ("AccountFixtureReadinessReceiverRouter",
             "Installed readiness probe failed validator={} status={} elapsed_ms={}"),
        ):
            self.assertIn(template, (service / f"{name}.java").read_text())


class CatalogMarkerOrderingTest(unittest.TestCase):
    def test_same_private_mount_and_receiver_are_rechecked_before_marker(self):
        source = Path(__file__).with_name("installed-smoke") / "kind_smoke_receivers.py"
        module = ast.parse(source.read_text(encoding="utf-8"))
        # Load the actual callables without the launcher's top-level I/O.
        names = {"qualify_lineages", "release_game_session"}
        functions = [node for node in module.body if getattr(node, "name", None) in names]
        self.assertEqual({node.name for node in functions}, names)
        orchestrator = ast.parse(source.with_name("run_installed_smoke.py").read_text(encoding="utf-8"))
        entry = next(node for node in orchestrator.body if getattr(node, "name", "") == "qualify_installed_smoke")
        operations = [
            (node.lineno, node.args[3].value)
            for node in ast.walk(entry)
            if isinstance(node, ast.Call)
            and getattr(node.func, "id", None) == "stage_script"
            and len(node.args) >= 4
            and getattr(node.args[2], "value", None) == "kind_smoke_receivers.py"
            and getattr(node.args[3], "value", None) in {"qualify", "release-game-session"}
        ]
        self.assertEqual([argument for _, argument in sorted(operations)], ["qualify", "release-game-session"])
        account, game = "account-service", "game-session-service"
        workloads = (account, game)
        events, files = [], {}
        catalog_path = "/var/lib/firemud-fixture/dev/runtime-catalog-output"
        mount_path = "/run/firemud-kind-runtime-catalog"
        jwks = json.dumps({"keys": ["inert-fixture"]})
        catalog_mode = "2770"
        pods = {
            work: {
                "metadata": {"name": work, "uid": work + "-pod", "ownerReferences": [
                    {"uid": work + "-rs", "controller": True},
                ]},
                "status": {"podIP": ip, "containerStatuses": [
                    {"containerID": work + "-container", "state": {"running": {}}, "ready": True},
                ]},
                "spec": {"nodeName": "fixture-node", "containers": [{"image": work + "-image"}]},
            }
            for work, ip in zip(workloads, ("192.0.2.1", "192.0.2.2"), strict=True)
        }
        files["images.json"] = json.dumps({work: work + "-image" for work in workloads})
        files["env-digests.json"] = json.dumps(dict.fromkeys(workloads, "fixture-env"))
        files["account-signer-scope.json"] = json.dumps({"expectedClusterIncarnationUid": "fixture"})
        home = _RecordedFiles(files, events)

        def get(*args):
            kind, selector = args[-2:]
            if kind == "namespace" or kind == "node":
                return {"metadata": {"uid": kind + "-uid"}}
            if kind == "deployment":
                return {"metadata": {"uid": selector + "-dep", "generation": 1},
                        "spec": {"selector": {"matchLabels": {"app": selector}}}}
            if kind == "pvc":
                return {"metadata": {"uid": "claim-uid"}, "spec": {"volumeName": "volume"},
                        "status": {"phase": "Bound"}}
            if kind == "pv":
                return {"metadata": {"uid": "volume-uid"},
                        "spec": {"local": {"path": catalog_path}, "claimRef": {"uid": "claim-uid"}}}
            if kind == "pod" and selector == game:
                events.append(("release-pod", pods[game]["metadata"]["uid"]))
                return pods[game]
            if kind == "configmap":
                if selector == "kube-root-ca.crt":
                    return {"data": {"ca.crt": "synthetic-ca"}}
                if selector == "jwt-jwks":
                    return {"data": {"jwks.json": jwks}}
            if kind == "-l":
                work = selector.split("=", 1)[1]
                if args[-3] == "rs":
                    return {"items": [{"metadata": {"name": work + "-rs", "uid": work + "-rs",
                                                       "labels": {"pod-template-hash": "template"}},
                                       "spec": {"replicas": 1}}]}
                if args[-3] == "pods":
                    return {"items": [pods[work]]}
            self.fail(f"unexpected synthetic observation: {args!r}")

        def run(command, *_args, **_kwargs):
            nonlocal catalog_mode
            if command[:2] == ["docker", "inspect"]:
                return '[{"Id":"fixture-node","State":{"Running":true}}]'
            if command[-3:-1] == ["chmod", "00700"] and command[-1] == catalog_path:
                events.append(("restore", catalog_mode))
                catalog_mode = "700"
                return ""
            if command[-1] in {catalog_path, mount_path} and "stat" in command:
                events.append(("mount", catalog_mode, command[-1]))
                return f"5:8:1000:10001:{catalog_mode}:directory\n"
            if command[-2:] == ["catalog-absence", catalog_path]:
                return "absent-directory-entry\n"
            if command[-1].endswith("jwks.json"):
                return jwks
            if command[-1].endswith(("initial-login-coordination-hold", "firemud-kind-coordination")):
                return "2:3:1000:700"
            self.fail(f"unexpected synthetic process callback: {command!r}")

        receiver = SimpleNamespace(name=game, uid=game + "-pod", readiness_command=())

        def verify(*_args, **_kwargs):
            events.append(("verified", receiver.uid))
            return SimpleNamespace(staged_game_session={game: receiver})

        def apply(resource):
            if resource["kind"] == "ConfigMap":
                events.append(("marker", resource["data"]["pod-uid"]))
            return ""

        namespace = {
            "home": home, "services": workloads, "ns": "dev", "node": "fixture-node", "name": "fixture",
            "docker": ["docker"], "kube": ["kubectl"], "get": get, "run": run, "json": json,
            "hashlib": hashlib, "os": SimpleNamespace(getuid=lambda: 1000, environ={}),
            "issuer_bootstrap_enabled": False,
            "initial_account_barrier_enabled": False, "original_new_enabled": False,
            "final_admission_enabled": False,
            "time": SimpleNamespace(monotonic=lambda: 0), "sys": SimpleNamespace(stderr=None),
            "print": Mock(), "fixture": {"api_binding_digest": lambda _api: "fixture-binding"},
            "stage": object(), "jwks_uri": "fixture-jwks", "leaf_inputs": lambda _work: "fixture-leaf",
            "marker_name": "fixture-startup", "CATALOG_OUTPUT_CLAIM": "fixture-claim",
            "PRIOR_ABSENCE_PROBE": "inert-probe",
            "ReceiverPin": lambda dep, _gen, _rs, rs_uid, _label, _hash, _replicas, image, env, pod_map, **_kwargs:
                SimpleNamespace(deployment_uid=dep, replica_set_uid=rs_uid, image=image, literal_env_sha256=env,
                                pods=pod_map),
            "wait_for_staged_receivers": lambda observe, *_args, **_kwargs: observe(),
            "exact_staged_receiver": object(), "receiver_pod_cohort": lambda pods, **_kw: pods,
            "verify_receiver_lineages": verify, "kind_account_receiver_access": lambda *_args: (),
            "render_staged_account_trust": lambda *_args, **_kwargs: ({"kind": "FixtureTrust"}, {}),
            "obj": lambda _api, kind, name, **kw: {"kind": kind, "name": name, **kw},
            "apply": apply, "require_game_session_owner_listeners": Mock(),
            "observe_game_session_start": lambda _gs, _cmd, marker: events.append(("observed", marker["pod-uid"])),
        }
        exec(compile(ast.Module(body=functions, type_ignores=[]), str(source), "exec"), namespace)  # noqa: S102
        namespace["qualify_lineages"](dict.fromkeys(workloads, object()))
        namespace["release_game_session"]()
        self.assertEqual([event for event in events if event[0] == "marker"], [("marker", receiver.uid)])
        start = events.index(("restore", "2770"))
        self.assertEqual(events[start:], [
            ("restore", "2770"), ("mount", "700", catalog_path), ("mount", "700", mount_path),
            ("verified", receiver.uid), ("receipt", receiver.uid), ("release-pod", receiver.uid),
            ("marker", receiver.uid), ("observed", receiver.uid),
        ])


class _RecordedFiles:
    def __init__(self, files, events):
        self.files, self.events = files, events

    def __truediv__(self, name):
        def write(raw):
            self.files[name] = raw
            if name == "game-session-catalog-private-mount.json":
                self.events.append(("receipt", json.loads(raw)["podUid"]))

        return SimpleNamespace(
            read_text=lambda: self.files[name], read_bytes=lambda: self.files[name].encode(), write_text=write,
        )


if __name__ == "__main__":
    unittest.main()
