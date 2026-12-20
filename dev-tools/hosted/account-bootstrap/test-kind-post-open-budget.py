"""Offline post-OPEN callback budget witnesses; no transports are opened."""

import sys
import unittest
from concurrent.futures import Future
from pathlib import Path
from threading import Event
from unittest.mock import patch

import kind_serial_hold as hold

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "smoke"))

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

        with (
            patch.object(hold.time, "monotonic", side_effect=lambda: now[0]),
            patch.object(smoke, "send_websocket_command_and_expect", side_effect=send),
            self.assertRaisesRegex(hold.TerminalHoldUnavailable, "receiver deadline"),
        ):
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


class BoundedWebSocketCloseTest(unittest.TestCase):
    def test_send_and_receive_share_one_close_deadline(self):
        for response_delay in (0.2, 0.8):
            with self.subTest(response_delay=response_delay):
                now = [100.0]
                timers = []
                events = []

                class Timer:
                    def __init__(self, seconds, callback):
                        self.deadline = now[0] + seconds
                        self.callback = callback
                        self.active = False
                        timers.append(self)

                    def start(self):
                        self.active = True

                    def cancel(self):
                        self.active = False

                    def join(self):
                        events.append("joined")

                def advance(seconds):
                    arrival = now[0] + seconds
                    for timer in timers:
                        if timer.active and timer.deadline <= arrival:
                            now[0] = timer.deadline
                            timer.callback()
                            return
                    now[0] = arrival

                class Transport:
                    def shutdown(self, how):
                        self_test.assertEqual(how, smoke.socket.SHUT_RDWR)
                        events.append("interrupted")

                class WebSocket:
                    sock = Transport()

                    def gettimeout(self):
                        return 2

                    def settimeout(self, timeout):
                        self_test.assertEqual(timeout, 1)

                    def close(self, timeout):
                        self_test.assertEqual(timeout, 1)
                        advance(0.6)  # Close frame send.
                        advance(response_delay)  # Peer receive or deadline.
                        events.append("closed")

                    def shutdown(self):
                        events.append("cleaned")

                self_test = self
                with (
                    patch.object(smoke.time, "monotonic", side_effect=lambda: now[0]),
                    patch.object(smoke.threading, "Timer", Timer),
                ):
                    if response_delay < 0.4:
                        smoke._close_bounded_websocket(WebSocket(), lambda _: 1)
                        self.assertEqual(events, ["closed", "joined"])
                        self.assertAlmostEqual(now[0], 100.8)
                    else:
                        with self.assertRaisesRegex(smoke.ProbeCommandTimeout, "close deadline"):
                            smoke._close_bounded_websocket(WebSocket(), lambda _: 1)
                        self.assertEqual(events, ["interrupted", "closed", "joined", "cleaned"])
                        self.assertEqual(now[0], 101)
                self.assertFalse(timers[0].active)


if __name__ == "__main__":
    unittest.main()
