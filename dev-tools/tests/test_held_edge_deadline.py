"""Verify that the held Telnet observer keeps its existing and outer budgets."""

import importlib.util
import sys
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch

DEV_TOOLS = Path(__file__).resolve().parents[1]
TOOL = DEV_TOOLS / "hosted/account-bootstrap/installed-smoke/installed_kind_held_edge_proof.py"
SPEC = importlib.util.spec_from_file_location("installed_kind_held_edge_proof_deadline_test", TOOL)
held_edge = importlib.util.module_from_spec(SPEC)
assert SPEC.loader is not None
with patch.dict(sys.modules, {SPEC.name: held_edge}), patch.object(
    sys, "path", [str(TOOL.parent), str(DEV_TOOLS / "smoke"), *sys.path]
):
    SPEC.loader.exec_module(held_edge)


class FakeConnection:
    def __init__(self, reads=()):
        self.reads = iter(reads)
        self.timeouts = []

    def __enter__(self):
        return self

    def __exit__(self, *_):
        return False

    def settimeout(self, timeout):
        self.timeouts.append(timeout)

    def recv(self, _size):
        return next(self.reads)


class HeldOuterDeadlineTest(unittest.TestCase):
    def setUp(self):
        self.raw = FakeConnection()
        self.tcp = FakeConnection((b"fixture-only", b""))
        self.connect = Mock(return_value=self.raw)
        self.validate = Mock()
        self.clock = Mock(return_value=0)
        self.tls = SimpleNamespace(wrap_socket=Mock(return_value=self.tcp))
        self.enterContext(patch.object(held_edge, "socket", SimpleNamespace(create_connection=self.connect)))
        self.enterContext(patch.object(held_edge, "time", SimpleNamespace(monotonic=self.clock)))
        self.enterContext(patch.object(held_edge, "validate_telnet_denial", self.validate))

    def assert_timeouts(self, connect, raw, tcp):
        self.connect.assert_called_once_with((held_edge.LOOPBACK, 42), timeout=connect)
        self.assertEqual(self.raw.timeouts, raw)
        self.assertEqual(self.tcp.timeouts, tcp)

    def test_rechecks_outer_remaining_at_each_read_and_before_acceptance(self):
        self.clock.side_effect = [0, 1, 2, 3, 4, 5]
        outer = Mock(side_effect=[3, 2.5, 2, 1.5, 1])
        result = held_edge._telnet_denial(42, self.tls, "fixture", 10, cap_timeout=outer)
        self.assertEqual(result, b"fixture-only")
        self.assert_timeouts(3, [2.5], [2, 1.5])
        self.assertEqual([call.args[0] for call in outer.call_args_list], [9, 8, 7, 6, 5])
        self.validate.assert_called_once_with(b"fixture-only", closed=True)

    def test_keeps_tighter_existing_cap(self):
        held_edge._telnet_denial(42, self.tls, "fixture", 3, cap_timeout=lambda _: 8)
        self.assert_timeouts(3, [3], [3, 3])

    def test_expired_outer_deadline_stops_before_read_and_credits_no_proof(self):
        expired = held_edge.QualificationFailure("fixture outer deadline expired")
        outer = Mock(side_effect=[3, 2, expired])
        with self.assertRaisesRegex(held_edge.QualificationFailure, "fixture outer deadline expired"):
            held_edge._telnet_denial(42, self.tls, "fixture", 10, cap_timeout=outer)
        self.assert_timeouts(3, [2], [])
        self.validate.assert_not_called()

    def test_unscoped_reader_retains_original_timeouts(self):
        held_edge._telnet_denial(42, self.tls, "fixture", 7)
        self.assert_timeouts(7, [7], [7, 7])


if __name__ == "__main__":
    unittest.main()
