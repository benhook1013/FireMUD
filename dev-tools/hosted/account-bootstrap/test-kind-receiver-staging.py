"""Bounded safe visibility checks for already pinned receiver lineages."""

import sys
import unittest
from pathlib import Path
from unittest.mock import Mock

sys.path.insert(0, str(Path(__file__).resolve().parent / "installed-smoke"))
from kind_receiver_staging import (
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


if __name__ == "__main__":
    unittest.main()
