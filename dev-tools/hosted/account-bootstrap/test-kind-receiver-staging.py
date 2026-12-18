"""Bounded safe visibility checks for already pinned receiver lineages."""

import sys
import unittest
from copy import deepcopy
from pathlib import Path
from unittest.mock import Mock

sys.path.insert(0, str(Path(__file__).resolve().parent / "installed-smoke"))
from kind_receiver_staging import (
    InitialReceiverStage,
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

if __name__ == "__main__":
    unittest.main()
