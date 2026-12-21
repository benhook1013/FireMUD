"""In-memory tests for PostgreSQL staging cleanup before the World owner starts."""

import sys
import unittest
from types import ModuleType, SimpleNamespace
from unittest.mock import Mock, call, patch

import run_installed_smoke


class SyntheticRepo:
    def __truediv__(self, _path):
        return SimpleNamespace(read_text=lambda: "image: postgres:18@sha256:" + "a" * 64)


class PreOpenPostgresCleanupTest(unittest.TestCase):
    def setUp(self):
        self.scope = SimpleNamespace(
            name="firemud-play-abcdef01",
            node="firemud-play-abcdef01-control-plane",
            container_id="b" * 64,
        )
        self.owner = {
            "cluster": self.scope.name,
            "node": self.scope.node,
            "containerId": self.scope.container_id,
        }
        self.steps = Mock()
        self.volume = object()
        self.steps.capture.return_value = self.volume
        self.backing = SimpleNamespace(check_scope=self.steps.check)
        cleanup = ModuleType("kind_smoke_scope")
        cleanup.capture_cleanup_volume = self.steps.capture
        cleanup.delete_completed_smoke_scope = self.steps.remove
        cleanup.verify_smoke_scope_disposed = self.steps.verify
        self.enterContext(patch.dict(sys.modules, {cleanup.__name__: cleanup}))
        self.enterContext(patch.object(run_installed_smoke, "local_backing_image", return_value="synthetic-image"))
        self.expected_cleanup = [
            call.check(),
            call.capture(self.owner),
            call.remove(self.owner, self.volume),
            call.verify(self.owner, self.volume),
        ]

    def stage(self, install):
        run_installed_smoke.stage_installed_postgres(SyntheticRepo(), self.scope, self.backing, install)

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
        self.assertIn("disposed before World startup", original.__notes__[0])

    def test_disposal_stops_on_each_refusal_and_retains_the_staging_error(self):
        for count, step in enumerate(("check", "capture", "remove", "verify"), 1):
            with self.subTest(step=step):
                self.steps.reset_mock()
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


if __name__ == "__main__":
    unittest.main()
