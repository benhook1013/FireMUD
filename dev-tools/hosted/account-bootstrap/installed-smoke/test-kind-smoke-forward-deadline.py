"""Inert proof of one budget across an exact fixture forward."""

import io
import json
import unittest
from unittest.mock import MagicMock, Mock, patch

import kind_smoke_scope as smoke


class FixtureForwardDeadlineTest(unittest.TestCase):
    def setUp(self):
        self.now = 10.0
        self.deadline = 11.0
        self.scope = Mock(node="fixture-node", namespace="dev")
        self.scope.kubectl.side_effect = lambda *args: args
        self.pod = smoke.RetainedPod("fixture-pod", "fixture-uid", "fixture-container")
        self.process = MagicMock()
        self.process.__enter__.return_value = self.process
        self.process.poll.return_value = None
        self.process.stdout = io.BytesIO(b"Forwarding from 127.0.0.1:32123 -> 8444\n")
        self.popen = self.enterContext(patch.object(smoke.subprocess, "Popen", return_value=self.process))
        row = {
            "metadata": {"namespace": "dev", "name": self.pod.name, "uid": self.pod.uid},
            "spec": {"nodeName": self.scope.node},
            "status": {
                "phase": "Running",
                "containerStatuses": [{"containerID": self.pod.container_id, "state": {"running": {}}}],
            },
        }
        self.read = self.enterContext(patch.object(smoke.subprocess, "check_output", return_value=json.dumps(row)))
        self.enterContext(patch.object(smoke.time, "monotonic", side_effect=lambda: self.now))
        self.reader = MagicMock()
        self.reader.__enter__.return_value = self.reader
        self.reader.select.return_value = True
        self.enterContext(patch.object(smoke.selectors, "DefaultSelector", return_value=self.reader))

    def cap(self, limit):
        remaining = self.deadline - self.now
        if remaining <= 0:
            raise RuntimeError("fixture receiver deadline elapsed")
        return min(limit, remaining)

    def test_capped_forward_checks_then_stops_its_exact_child(self):
        with smoke.port_forward(self.scope, self.pod, 8444, cap_timeout=self.cap) as result:
            self.assertEqual(result.port, 32123)
            self.now = 10.75
        self.assertEqual([c.kwargs["timeout"] for c in self.read.call_args_list], [1.0, 1.0, 0.25])
        self.reader.select.assert_called_once_with(1.0)
        self.process.terminate.assert_called_once_with()
        self.process.wait.assert_called_once_with(timeout=0.25)
        self.process.kill.assert_not_called()

    def test_expiry_before_launch_refuses_without_creating_a_child(self):
        def read_pod(*_args, **_kwargs):
            self.now = self.deadline
            return self.read.return_value

        self.read.side_effect = read_pod
        with self.assertRaisesRegex(RuntimeError, "receiver deadline"), smoke.port_forward(
            self.scope, self.pod, 8444, cap_timeout=self.cap,
        ):
            self.fail("expired forward must not be entered")
        self.popen.assert_not_called()

    def test_expiry_after_use_still_reaps_the_same_child(self):
        with self.assertRaisesRegex(RuntimeError, "receiver deadline"), smoke.port_forward(
            self.scope, self.pod, 8444, cap_timeout=self.cap,
        ):
            self.now = self.deadline
        self.assertEqual(self.read.call_count, 2)
        self.process.kill.assert_called_once_with()
        self.process.wait.assert_called_once_with(timeout=5)
        self.process.terminate.assert_not_called()

    def test_before_open_forward_keeps_existing_independent_bounds(self):
        with smoke.port_forward(self.scope, self.pod, 8444):
            self.now = self.deadline
        self.assertEqual([c.kwargs["timeout"] for c in self.read.call_args_list], [15, 15, 15])
        self.reader.select.assert_called_once_with(15)
        self.process.terminate.assert_called_once_with()
        self.process.wait.assert_called_once_with(timeout=5)
