"""Offline post-OPEN callback budget witnesses; no transports are opened."""

import unittest
from concurrent.futures import Future
from threading import Event
from unittest.mock import patch

import kind_serial_hold as hold
import smoke_common as smoke


class PostOpenBudgetTest(unittest.TestCase):
    def test_same_deadline_caps_commands_and_refuses_next_phase(self):
        now = [100.0]
        observed = []
        finished = Event()
        receiver = Future()

        def send(_ws, _responses, _line, _expected, label, seconds, _results, **_options):
            observed.append((label, seconds))
            now[0] += 3.0

        with patch.object(hold.time, "monotonic", side_effect=lambda: now[0]), patch.object(
            smoke, "send_websocket_command_and_expect", side_effect=send,
        ):
            with self.assertRaisesRegex(hold.TerminalHoldUnavailable, "receiver deadline"):
                hold._check_post_open_clients(
                    lambda _: smoke.run_websocket_command_plan(
                        object(),
                        [("first", [], "first", 5), ("second", [], "second", 100), ("third", [], "third")],
                        20, cap_timeout=hold.post_open_read_seconds,
                    ),
                    object(), 106.0, receiver, finished,
                )
        self.assertEqual(observed, [("first", 5), ("second", 3.0)])
        self.assertTrue(finished.is_set())
        self.assertEqual(hold.post_open_read_seconds(17), 17)

    def test_existing_receiver_error_propagates_at_cooperative_boundary(self):
        receiver = Future()
        receiver.set_exception(hold.TerminalHoldUnavailable("receiver already failed"))
        finished = Event()
        with self.assertRaisesRegex(hold.TerminalHoldUnavailable, "receiver already failed"):
            hold._check_post_open_clients(lambda _: hold.post_open_read_seconds(12), object(), 999e9, receiver, finished)
        self.assertTrue(finished.is_set())
        self.assertEqual(hold.post_open_read_seconds(12), 12)


if __name__ == "__main__":
    unittest.main()
