"""Inert native scope setup and namespace rollback tests."""

import subprocess
import unittest
from pathlib import Path
from unittest.mock import MagicMock, Mock, call, patch

import kind_smoke_scope as smoke


class ScopeNamespaceSetupTest(unittest.TestCase):
    def setUp(self):
        self.root = MagicMock(spec=Path)
        self.root.is_absolute.return_value = True
        self.root.resolve.return_value = self.root
        self.kind = Mock(spec=Path)
        self.kind.is_absolute.return_value = True
        self.kind.is_file.return_value = True
        self.image = "kindest/node@sha256:" + "a" * 64
        self.owner = {
            "cluster": "firemud-play-abcdef01",
            "node": "firemud-play-abcdef01-control-plane",
            "containerId": "b" * 64,
        }
        self.node = {
            "Id": self.owner["containerId"],
            "Name": "/" + self.owner["node"],
            "State": {"Running": True},
            "Config": {"Labels": {
                "io.x-k8s.kind.cluster": self.owner["cluster"],
                "io.x-k8s.kind.role": "control-plane",
            }},
        }
        self.calls = Mock()
        self.volume = object()
        self.calls.capture.return_value = self.volume
        self.run_kind = self.enterContext(patch.object(smoke.subprocess, "run"))
        self.read = self.enterContext(patch.object(smoke, "_read_json"))
        self.enterContext(patch.object(smoke, "_container", return_value=self.node))
        self.enterContext(patch.object(smoke.os, "geteuid", return_value=1000))
        self.enterContext(patch.object(smoke.secrets, "token_hex", return_value="abcdef01"))
        self.enterContext(patch.object(smoke, "capture_cleanup_volume", self.calls.capture))
        self.enterContext(patch.object(smoke, "delete_completed_smoke_scope", self.calls.remove))
        self.enterContext(patch.object(smoke, "verify_smoke_scope_disposed", self.calls.verify))
        self.status = {"metadata": {"uid": "synthetic-node-uid"}}

    def create(self):
        return smoke.create_installed_smoke_scope(self.root, self.kind, self.image)

    def test_actor_opt_in_scope_works_from_installed_smoke_only(self):
        # The standalone scope test does not have account-bootstrap on sys.path.
        self.read.side_effect = [self.status, {"metadata": {"uid": "synthetic-namespace-uid"}}]
        with patch.dict(smoke.os.environ, {"FIREMUD_SMOKE_INSTALLED_ACTOR_ASSIGNMENT": "true"}):
            self.assertEqual("synthetic-namespace-uid", self.create().namespace_uid)
        self.assertIn(call("actor-owner"), self.root.__truediv__.call_args_list)
        self.assertIn(call("actor-writer"), self.root.__truediv__.call_args_list)

    def test_success_hands_off_scope_without_rollback(self):
        self.read.side_effect = [self.status, {"metadata": {"uid": "synthetic-namespace-uid"}}]
        self.assertEqual("synthetic-namespace-uid", self.create().namespace_uid)
        self.assertEqual([], self.calls.mock_calls)

    def test_namespace_error_disposes_only_the_captured_scope_and_remains_a_failure(self):
        original = subprocess.TimeoutExpired("synthetic namespace create", 15)
        self.read.side_effect = [self.status, original]
        with self.assertRaises(subprocess.TimeoutExpired) as caught:
            self.create()
        self.assertIs(original, caught.exception)
        self.assertEqual(
            [call.capture(self.owner), call.remove(self.owner, self.volume), call.verify(self.owner, self.volume)],
            self.calls.mock_calls,
        )
        self.assertIn("disposed before installation", original.__notes__[0])
        self.assertNotIn(call("scope.json"), self.root.__truediv__.call_args_list)

    def test_namespace_error_refuses_cleanup_on_invalid_or_unconfirmed_owner(self):
        for invalid_id in (False, True):
            with self.subTest(invalid_id=invalid_id):
                self.calls.reset_mock()
                self.node["Id"] = "not-an-id" if invalid_id else self.owner["containerId"]
                self.calls.capture.side_effect = RuntimeError("synthetic owner conflict")
                original = RuntimeError("synthetic namespace create failure")
                self.read.side_effect = [self.status, original]
                try:
                    with self.assertRaises(RuntimeError) as caught:
                        self.create()
                finally:
                    self.calls.capture.side_effect = None
                self.assertIs(original, caught.exception)
                self.assertEqual([] if invalid_id else [call.capture(self.owner)], self.calls.mock_calls)
                self.assertIn("could not be confirmed", original.__notes__[0])

    def test_existing_root_is_rejected_before_kind_or_rollback(self):
        self.root.mkdir.side_effect = FileExistsError
        with self.assertRaises(FileExistsError):
            self.create()
        self.run_kind.assert_not_called()
        self.read.assert_not_called()
        self.assertEqual([], self.calls.mock_calls)


if __name__ == "__main__":
    unittest.main()
