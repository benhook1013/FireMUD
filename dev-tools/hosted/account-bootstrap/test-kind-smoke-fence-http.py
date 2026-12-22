"""Benign response and supervisor contract checks for installed fence readback."""

import io
import json
import subprocess
import sys
import tempfile
import unittest
import urllib.error
from contextlib import contextmanager
from pathlib import Path
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parent / "installed-smoke"))
import kind_smoke_fence_http as fence


class FenceHttpTest(unittest.TestCase):
    def test_success_and_http_error_return_the_exact_body(self):
        body = b'{"kind":"Status","code":403}'
        refusal = urllib.error.HTTPError("unused", 403, "Forbidden", {}, io.BytesIO(body))
        for result in (io.BytesIO(body), refusal):
            opener = Mock()
            if isinstance(result, Exception):
                opener.open.side_effect = result
            else:
                opener.open.return_value = result
            request, tls = object(), object()
            with (
                patch.object(fence.urllib.request, "build_opener", return_value=opener),
                patch.object(fence.urllib.request, "urlopen", side_effect=AssertionError("unexpected urlopen")) as direct,
            ):
                self.assertEqual(fence._read_body(request, tls), body)
            opener.open.assert_called_once_with(request, timeout=fence._FENCE_SECONDS)
            direct.assert_not_called()

    def test_body_above_cap_is_never_emitted(self):
        opener = Mock()
        opener.open.return_value = io.BytesIO(b"x" * (fence._RESULT_LIMIT + 1))
        request, tls = object(), object()
        with (
            patch.object(fence.urllib.request, "build_opener", return_value=opener),
            patch.object(fence.urllib.request, "urlopen", side_effect=AssertionError("unexpected urlopen")) as direct,
            self.assertRaisesRegex(ValueError, "invalid response size"),
        ):
            fence._read_body(request, tls)
        opener.open.assert_called_once_with(request, timeout=fence._FENCE_SECONDS)
        direct.assert_not_called()

    def test_parent_bounds_and_validates_result_and_removes_credentials_on_failure(self):
        config = {
            "clusters": [{"cluster": {"server": "https://127.0.0.1:12345", "certificate-authority-data": "Y2E="}}],
            "users": [{"user": {"client-certificate-data": "Y2VydA==", "client-key-data": "a2V5"}}],
        }
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "kubeconfig").write_text(json.dumps(config), encoding="utf-8")
            for body, failure in (
                (b'{"code":403}', None),
                (b'{"code":', "invalid JSON"),
                (b"x" * (fence._RESULT_LIMIT + 1), "invalid response size"),
                (subprocess.TimeoutExpired("mock", 5), "unavailable"),
            ):
                def child(argv, body=body, **kwargs):
                    self.assertEqual(kwargs, {
                        "input": b"test", "stderr": subprocess.DEVNULL, "timeout": fence._FENCE_SECONDS,
                    })
                    self.assertEqual(Path(argv[-1]).read_bytes(), b"certkey")
                    if isinstance(body, Exception):
                        raise body
                    return body

                with self.subTest(failure=failure), patch.object(fence.subprocess, "check_output", side_effect=child):
                    if failure is None:
                        self.assertEqual(fence.read_fence_status(root, b"test"), {"code": 403})
                    else:
                        with self.assertRaisesRegex(ValueError, failure):
                            fence.read_fence_status(root, b"test")
                self.assertEqual([path.name for path in root.iterdir()], ["kubeconfig"])


    def test_current_fence_consumes_bounded_owner_remaining(self):
        import kind_serial_hold as hold

        config = {
            "clusters": [{"cluster": {"server": "https://127.0.0.1:12345", "certificate-authority-data": "Y2E="}}],
            "users": [{"user": {"client-certificate-data": "Y2VydA==", "client-key-data": "a2V5"}}],
        }

        class Receiver:
            def serve(self, _, *, idle_seconds):
                return fence.read_fence_status(root, b"test", remaining=hold.current_read_seconds)

        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "kubeconfig").write_text(json.dumps(config), encoding="utf-8")
            with (
                patch.object(hold.time, "monotonic", side_effect=(1, 8, 9, 9, 10)),
                patch.object(fence.subprocess, "check_output", return_value=b'{"code":403}') as child,
            ):
                hold._serve_current(Receiver(), None, 3, 10)
                with self.assertRaises(hold.TerminalHoldUnavailable):
                    hold._serve_current(Receiver(), None, 3, 10)
                child.assert_called_once()
                self.assertEqual(child.call_args.kwargs["timeout"], 2)
                self.assertEqual([path.name for path in root.iterdir()], ["kubeconfig"])

    def test_current_fence_rejects_valid_status_after_cleanup_or_decode_deadline(self):
        for late_phase in (None, "cleanup", "decode"):
            with self.subTest(late_phase=late_phase):
                self._assert_current_fence_status(late_phase)

    def _assert_current_fence_status(self, late_phase):
        import kind_serial_hold as hold

        root = Path("/fixture")
        config = json.dumps({
            "clusters": [{"cluster": {"server": "https://127.0.0.1:12345", "certificate-authority-data": "Y2E="}}],
            "users": [{"user": {"client-certificate-data": "Y2VydA==", "client-key-data": "a2V5"}}],
        }).encode("utf-8")
        body = b'{"code":403}'
        decode = json.loads

        now = 8
        events = []
        statuses = []

        @contextmanager
        def temporary_directory(*, dir):
            nonlocal now
            self.assertEqual(dir, root)
            yield str(root / "credentials")
            events.append("cleanup")
            if late_phase == "cleanup":
                now = 10

        def decode_status(raw):
            nonlocal now
            self.assertEqual(raw, body)
            status = decode(raw)
            events.append("decode")
            if late_phase == "decode":
                now = 10
            return status

        class Receiver:
            def serve(self, _, *, idle_seconds):
                statuses.append(fence.read_fence_status(root, b"test", remaining=hold.current_read_seconds))

        with (
            patch.object(hold.time, "monotonic", side_effect=lambda: now),
            patch.object(fence.Path, "read_bytes", return_value=config),
            patch.object(fence.Path, "write_bytes") as write,
            patch.object(fence.tempfile, "TemporaryDirectory", side_effect=temporary_directory),
            patch.object(fence.subprocess, "check_output", return_value=body) as child,
            patch.object(fence.json, "loads", side_effect=decode_status),
        ):
            if late_phase is None:
                hold._serve_current(Receiver(), None, 3, 10)
                self.assertEqual(statuses, [{"code": 403}])
            else:
                with self.assertRaisesRegex(hold.TerminalHoldUnavailable, "CURRENT read exceeded"):
                    hold._serve_current(Receiver(), None, 3, 10)
                self.assertEqual(statuses, [])
            child.assert_called_once()
            self.assertEqual(child.call_args.kwargs["timeout"], 2)
            self.assertEqual(write.call_count, 2)
            self.assertEqual(events, ["cleanup", "decode"])


if __name__ == "__main__":
    unittest.main()
