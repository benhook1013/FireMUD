"""Offline post-OPEN callback budget witnesses; no transports are opened."""

import sys
import tempfile
import unittest
from concurrent.futures import Future
from contextlib import contextmanager
from contextvars import Context
from importlib import import_module
from pathlib import Path
from threading import Event
from unittest.mock import Mock, call, patch

bootstrap = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(bootstrap))
sys.path.insert(0, str(bootstrap.parents[1] / "smoke"))
hold = import_module("kind_serial_hold")
smoke = import_module("smoke_common")
region = import_module("kind_installed_region_hold")
coordination = import_module("kind_login_coordination_hold")
attestation = import_module("kind_initial_account_barrier_attestor")


class PostOpenBudgetTest(unittest.TestCase):
    def test_same_deadline_caps_commands_and_refuses_next_phase(self):
        now = [100.0]
        observed = []
        steps = []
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
                    step_observer=lambda *result: steps.append(result),
                ),
                object(), 106.0, receiver, finished,
            )
        self.assertEqual(observed, [("first", 5), ("second", 3.0)])
        self.assertEqual(steps, [
            ("first", "passed", 3000), ("second", "passed", 3000), ("third", "failed", 0),
        ])
        self.assertTrue(finished.is_set())
        self.assertEqual(hold.post_open_read_seconds(17), 17)

    def test_command_failure_remains_primary_when_step_observer_fails(self):
        primary = smoke.ProbeCommandTimeout("PLAY timed out")
        observer = Mock(side_effect=BrokenPipeError("diagnostic sink closed"))
        execute = Mock(side_effect=primary)
        with self.assertRaises(smoke.ProbeCommandTimeout) as caught:
            smoke.run_command_plan(
                [("PLAY fixture", [], "PLAY"), ("LOOK", [], "LOOK")], execute,
                step_observer=observer,
            )
        self.assertIs(caught.exception, primary)
        self.assertIn("Step observer failed (BrokenPipeError)", primary.__notes__)
        execute.assert_called_once_with("PLAY fixture", [], "PLAY", None)
        observer.assert_called_once()
        self.assertEqual(observer.call_args.args[:2], ("PLAY", "failed"))

    def test_successful_command_does_not_suppress_step_observer_failure(self):
        observer_error = BrokenPipeError("diagnostic sink closed")
        observer = Mock(side_effect=observer_error)
        execute = Mock()
        with self.assertRaises(BrokenPipeError) as caught:
            smoke.run_command_plan(
                [("PLAY fixture", [], "PLAY"), ("LOOK", [], "LOOK")], execute,
                step_observer=observer,
            )
        self.assertIs(caught.exception, observer_error)
        execute.assert_called_once()
        observer.assert_called_once()
        self.assertEqual(observer.call_args.args[:2], ("PLAY", "passed"))

    def test_existing_receiver_error_propagates_at_cooperative_boundary(self):
        receiver = Future()
        receiver.set_exception(hold.TerminalHoldUnavailable("receiver already failed"))
        finished = Event()
        with self.assertRaisesRegex(hold.TerminalHoldUnavailable, "receiver already failed"):
            hold._check_post_open_clients(lambda _: hold.post_open_read_seconds(12), object(), 999e9, receiver, finished)
        self.assertTrue(finished.is_set())
        self.assertEqual(hold.post_open_read_seconds(12), 12)

    def test_expired_region_receiver_still_joins_and_retains_primary_failure(self):
        with tempfile.TemporaryDirectory() as directory:
            scope = Mock(root=Path(directory))
            (scope.root / "coordination-hold").mkdir()
            owner = Mock(read_installed_region_custody=Mock())
            worker = Mock()
            worker.is_alive.return_value = True
            original = RuntimeError("PLAY primary failure")
            expired = RuntimeError("receiver deadline elapsed")
            with (
                patch.object(region.RetainedPod, "read"),
                patch.object(region, "Thread", return_value=worker),
                patch.object(region, "post_open_read_seconds", side_effect=expired),
                patch.object(hold, "post_open_read_deadline", return_value=999e9),
                patch.dict(region.os.environ, {"FIREMUD_SMOKE_INSTALLED_POSITIVE_TRANSPORT": ""}),
                self.assertRaises(RuntimeError) as caught,
                region.serve_installed_region_hold(scope, Mock(), Mock(), owner, Mock(), Mock()),
            ):
                raise original
            self.assertIs(caught.exception, original)
            self.assertEqual(worker.join.call_args_list, [call(10), call()])
            self.assertIn("Installed region owner did not release its scoped wait", original.__notes__)

    def test_region_non_abandoning_join_requires_the_existing_absolute_deadline(self):
        custody = Mock()
        with (
            patch.object(region, "Thread") as worker,
            self.assertRaisesRegex(RuntimeError, "bounded post-OPEN receiver"),
            region.serve_installed_region_hold(Mock(), Mock(), Mock(), Mock(), Mock(), custody),
        ):
            self.fail("unbounded region worker must not start")
        worker.assert_not_called()
        custody.assert_not_called()
        with (
            patch.object(coordination, "Thread") as receiver,
            self.assertRaisesRegex(ValueError, "bounded post-OPEN receiver"),
            coordination.serve_coordination_during_play(
                Mock(), Mock(), exchange_seconds=12, wait_for_owner_completion=True,
            ),
        ):
            self.fail("unbounded coordination worker must not start")
        receiver.assert_not_called()

    def test_bounded_coordination_receiver_never_abandons_an_active_exchange(self):
        endpoint = Mock()
        receiver = Mock()
        receiver.is_alive.return_value = True
        original = RuntimeError("owner callback primary")
        with (
            patch.object(coordination, "Thread", return_value=receiver),
            patch.object(hold, "post_open_read_deadline", return_value=999e9),
            self.assertRaises(RuntimeError) as caught,
            coordination.serve_coordination_during_play(
                endpoint, Mock(), exchange_seconds=12, wait_for_owner_completion=True,
            ),
        ):
            raise original
        self.assertIs(caught.exception, original)
        self.assertEqual(receiver.join.call_args_list, [call(13), call()])
        self.assertIn("Coordination receiver did not finish its held exchange", original.__notes__)

    def test_coordination_receiver_owner_read_keeps_absolute_deadline_in_thread(self):
        for tighter_deadline in (None, 103.0):
            with self.subTest(tighter_deadline=tighter_deadline):
                self._assert_coordination_owner_read_deadline(tighter_deadline)

    def _assert_coordination_owner_read_deadline(self, tighter_deadline):
        now = [100.0]
        entered = Event()
        resume = Event()
        finished = Event()
        observed = []
        endpoint = Mock()
        connection = Mock()

        @contextmanager
        def listener_context():
            yield connection

        def accept():
            if entered.is_set():
                raise TimeoutError()
            return listener_context(), None

        endpoint.listener.accept.side_effect = accept
        owner = Mock(uncertain=False)

        def owner_read(*_args, **_kwargs):
            try:
                observed.append((hold.post_open_read_deadline(), hold.current_read_deadline(),
                                 hold.current_read_seconds(500)))
                entered.set()
                if not resume.wait(2):
                    raise RuntimeError("test owner read did not resume")
                hold.current_read_seconds(500)
                observed.append("incorrectly admitted another owner phase")
            finally:
                finished.set()

        owner.serve.side_effect = owner_read

        def client(_):
            token = hold._CURRENT_DEADLINE.set(tighter_deadline)
            try:
                with coordination.serve_coordination_during_play(
                    endpoint, owner, exchange_seconds=1, wait_for_owner_completion=True,
                ):
                    try:
                        self.assertTrue(entered.wait(2))
                        now[0] = tighter_deadline or 106.0
                    finally:
                        resume.set()
                    self.assertTrue(finished.wait(2))
            finally:
                hold._CURRENT_DEADLINE.reset(token)

        with (
            patch.object(hold.time, "monotonic", side_effect=lambda: now[0]),
            self.assertRaisesRegex(RuntimeError, "Coordination receiver stopped"),
        ):
            hold._check_post_open_clients(client, object(), 106.0, Future(), Event())
        effective = tighter_deadline or 106.0
        self.assertEqual(observed, [(106.0, effective, effective - 100.0)])
        owner.serve.assert_called_once()
        self.assertIsNone(hold.current_read_deadline())

    def test_initial_attestor_keeps_resources_until_delayed_owner_finishes(self):
        active = set()
        caps = []
        original = RuntimeError("PLAY primary failure")
        endpoint = Mock()
        sql = Mock(side_effect=lambda: hold.post_open_read_seconds(500))
        receiver = Mock()
        receiver.is_alive.return_value = True
        observer = Mock()
        observer.trust_bytes.return_value = b"controlled trust"
        key = Mock()
        key.public_key.return_value.public_bytes.return_value = b"controlled key"

        @contextmanager
        def resource(name, value):
            active.add(name)
            try:
                yield value
            finally:
                active.remove(name)

        def join(*_):
            self.assertEqual(active, {"sql", "socket"})
            caps.append(Context().run(factory.call_args.kwargs["query"]))

        receiver.join.side_effect = join
        self.addCleanup(hold._POST_OPEN_RECEIVER.reset,
                        hold._POST_OPEN_RECEIVER.set((hold.time.monotonic() + 30, Future())))
        with tempfile.TemporaryDirectory() as directory:
            scope = Mock(root=Path(directory), name="fixture")
            (scope.root / "coordination-hold").mkdir()
            owner = Mock()
            owner.protection.scope.run_id = scope.name
            with (
                patch.object(attestation, "_registry_digest"),
                patch.object(attestation.rsa, "generate_private_key", return_value=key),
                patch.object(attestation, "OpenSqlSession", return_value=resource("sql", sql)),
                patch.object(attestation, "private_coordination_socket", return_value=resource("socket", endpoint)),
                patch.object(attestation, "InstalledInitialAccountAttestor", return_value=observer) as factory,
                patch.object(coordination, "Thread", return_value=receiver),
                self.assertRaises(RuntimeError) as caught,
                attestation.serve_installed_initial_account_observations(
                    scope, {}, Mock(), owner, Mock(), Mock(),
                ),
            ):
                raise original
        self.assertIs(caught.exception, original)
        self.assertEqual(receiver.join.call_args_list, [call(11), call()])
        self.assertIn("Coordination receiver did not finish its held exchange", original.__notes__)
        self.assertTrue(all(0 < cap <= 30 for cap in caps))
        self.assertEqual(active, set())

    def test_websocket_close_uses_remaining_budget_without_changing_uncapped_close(self):
        class Session:
            def __init__(self):
                self.calls = []
                self.sock = Mock(spec=["shutdown"])

            def gettimeout(self):
                return 1.5

            def settimeout(self, timeout):
                self.calls.append(("socket timeout", timeout))

            def close(self, **kwargs):
                self.calls.append(("close", kwargs))

        for cap, expected in (
            (None, [("close", {})]),
            (lambda timeout: min(timeout, 0.25), [("socket timeout", 0.25), ("close", {"timeout": 0.25})]),
            (lambda timeout: timeout, [("socket timeout", 1.5), ("close", {"timeout": 3})]),
        ):
            with self.subTest(expected=expected):
                self._assert_websocket_close_budget(Session(), cap, expected)

    def _assert_websocket_close_budget(self, session, cap, expected):
        with (
            patch.object(smoke, "run_websocket_command_plan", return_value=["done"]),
            patch.object(smoke.time, "monotonic", return_value=100.0),
            patch.object(smoke.threading, "Timer") as timer,
        ):
            self.assertEqual(
                smoke.run_websocket_smoke_session(lambda: session, [], 20, cap_timeout=cap),
                ["done"],
            )
        self.assertEqual(session.calls, expected)
        session.sock.shutdown.assert_not_called()
        if cap is None:
            timer.assert_not_called()
        else:
            timer.assert_called_once()
            timer.return_value.start.assert_called_once_with()
            timer.return_value.cancel.assert_called_once_with()
            timer.return_value.join.assert_called_once_with()

    def test_expired_websocket_close_shuts_down_and_preserves_primary_failure(self):
        class Session:
            def __init__(self):
                self.shutdowns = 0

            def shutdown(self):
                self.shutdowns += 1

        def no_budget(_):
            raise hold.TerminalHoldUnavailable("receiver deadline elapsed")

        primary = smoke.ProbeOperationalFailure("original probe failure")
        session = Session()
        with (
            patch.object(smoke, "run_websocket_command_plan", side_effect=primary),
            self.assertRaises(smoke.ProbeOperationalFailure) as failure,
        ):
            smoke.run_websocket_smoke_session(lambda: session, [], 20, cap_timeout=no_budget)
        self.assertIs(failure.exception, primary)
        self.assertEqual(session.shutdowns, 1)

        finished = Session()
        with (
            patch.object(smoke, "run_websocket_command_plan", return_value=["done"]),
            self.assertRaisesRegex(smoke.ProbeOperationalFailure, "receiver deadline elapsed"),
        ):
            smoke.run_websocket_smoke_session(lambda: finished, [], 20, cap_timeout=no_budget)
        self.assertEqual(finished.shutdowns, 1)


if __name__ == "__main__":
    unittest.main()
