"""Exercise the complete owner checks that bracket one installed fixture PLAY."""

import hashlib
import json
import os
import socket
import subprocess
import sys
import tempfile
import time
import unittest
from concurrent.futures import Future
from contextlib import contextmanager
from pathlib import Path
from threading import Event, Thread
from unittest.mock import Mock, patch

sys.path.insert(0, str(Path(__file__).resolve().parent / "installed-smoke"))

import kind_initial_account_barrier_attestor as attestation
import kind_installed_region_hold as region
import kind_installed_region_incarnation as incarnation
import kind_serial_hold
from kind_initial_account_barrier_owner import _READ_CURRENT, OpenSqlSession
from kind_installation_hold import KindInstallationHold
from kind_login_coordination_hold import private_coordination_socket, serve_coordination_during_play
from kind_play_check_window import RECEIPT, PlayCheckWindow, read_passed_play_window

ARTIFACT = b"controlled issuer"
PIN = "sha256:" + hashlib.sha256(ARTIFACT).hexdigest()


class PlayCheckWindowTest(unittest.TestCase):
    def setUp(self):
        # AF_UNIX paths must remain short even when CI TMPDIR is deeply nested.
        directory = tempfile.TemporaryDirectory(prefix="fm-", dir="/tmp" if os.name == "posix" else None)
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name).resolve()
        self.root.chmod(0o700)
        self.window = PlayCheckWindow(self.root)
        self.complete, self.local = Mock(), Mock()
        self.hold = KindInstallationHold(
            ARTIFACT, PIN, self.complete, window=self.window, require_local_current=self.local,
        )

    @contextmanager
    def issued_scope(self):
        client, owner = socket.socketpair()
        client.settimeout(5)
        worker = Thread(target=self.hold.serve, args=(owner,), kwargs={"idle_seconds": 5}, daemon=True)
        worker.start()
        with client, client.makefile("rb") as replies:
            def send(command):
                client.sendall(command.encode() + b" " + b"1" * 32 + b"\n")
                return replies.readline()

            client.sendall(b"ACQUIRE\n")
            self.assertEqual(replies.readline(), f"OK {len(ARTIFACT)}\n".encode())
            replies.read(len(ARTIFACT))
            yield send
        worker.join(5)
        self.assertFalse(worker.is_alive())

    def receipt(self):
        return json.loads((self.root / RECEIPT).read_bytes())

    def test_complete_checks_bracket_the_scope_and_the_receipt_says_so(self):
        owners = {"region": Mock(), "initial-account": Mock()}
        for owner, check in owners.items():
            self.assertFalse(self.window.join(owner, check))
        with self.issued_scope() as send:
            for owner, check in owners.items():
                self.assertTrue(self.window.join(owner, check))
            for _ in range(3):
                self.assertTrue(send("CURRENT").startswith(b"OK CURRENT"))
            self.assertEqual(self.complete.call_count, 1)
            self.assertEqual(self.local.call_count, 3)
            for check in owners.values():
                check.assert_not_called()
            self.assertTrue(send("CLOSE").startswith(b"OK CLOSE"))
        self.assertEqual(self.complete.call_count, 2)
        for check in owners.values():
            check.assert_called_once_with()
        self.assertFalse(self.hold.uncertain)
        self.assertFalse(self.window.join("region", Mock()))
        receipt = read_passed_play_window(self.root)
        self.assertEqual((receipt["checkedAt"], receipt["continuous"]), (["OPEN", "CLOSE"], False))
        self.assertEqual((self.root / RECEIPT).stat().st_mode & 0o777, 0o600)

    def test_any_failed_closing_check_refuses_close_and_the_rest_of_the_run(self):
        for owner in ("issuer", "region", "initial-account"):
            with self.subTest(owner=owner):
                self.setUp()
                with self.issued_scope() as send:
                    changed = Mock(side_effect=RuntimeError("replaced"))
                    if owner == "issuer":
                        self.complete.side_effect = changed
                    else:
                        self.window.join(owner, changed)
                    self.assertEqual(send("CLOSE"), b"UNAVAILABLE\n")
                self.assertTrue(self.hold.uncertain)
                self.assertEqual(self.receipt()["windows"][0]["outcome"], "CLOSING_CHECK_FAILED")
                self.assertFalse(self.window.join("region", Mock()))
                with self.assertRaises(RuntimeError):
                    self.window.open()
                with self.assertRaisesRegex(RuntimeError, "complete closing owner checks"):
                    read_passed_play_window(self.root)

    def test_failed_close_fails_the_serving_run(self):
        path = self.root / "issuer.sock"
        with (
            self.assertRaisesRegex(RuntimeError, "did not confirm release"),
            private_coordination_socket(path) as endpoint,
            serve_coordination_during_play(endpoint, self.hold),
            socket.socket(socket.AF_UNIX) as client,
            client.makefile("rb") as replies,
        ):
            client.settimeout(5)
            client.connect(str(path))
            client.sendall(b"ACQUIRE\n")
            replies.readline()
            replies.read(len(ARTIFACT))
            self.window.join("region", Mock(side_effect=RuntimeError("replaced")))
            client.sendall(b"CLOSE " + b"1" * 32 + b"\n")
            self.assertEqual(replies.readline(), b"UNAVAILABLE\n")

    def test_dropped_scope_is_recorded_as_unchecked(self):
        with self.issued_scope():
            pass
        self.assertTrue(self.hold.uncertain)
        self.assertEqual(self.receipt()["windows"][0]["outcome"], "NOT_CLOSED")
        with self.assertRaises(RuntimeError):
            read_passed_play_window(self.root)

    def test_a_scope_without_every_play_owner_is_not_a_checked_play(self):
        with self.issued_scope() as send:
            send("CLOSE")
        with self.assertRaises(RuntimeError):
            read_passed_play_window(self.root)

    def test_completed_initial_read_can_outlive_login_but_unfinished_read_cannot(self):
        # Match the canonical Java read: a retained OPEN receipt is historical evidence,
        # not permission to start or acknowledge another INITIAL operation.
        self.assertIn(
            "AND (t.target_state = 'OPEN_INSTALLED' OR NOT login.abandoned)", _READ_CURRENT,
        )
        self.assertEqual(_READ_CURRENT.count("login.abandoned"), 1)
        for guard in (
            "login.caller_context_id = i.original_caller_context_id",
            "login.expected_attempt_fence = i.original_attempt_fence",
            "login.verified_token_jti IS NOT NULL",
            "login.verified_token_sha256 IS NOT NULL",
            "login.verified_token_generation IS NOT NULL",
            "login.verified_issuance_fence IS NOT NULL",
            "control.last_operation_fence = i.source_control_epoch",
            "control.current_operation_id IS NULL",
        ):
            self.assertIn(guard, _READ_CURRENT)

    def test_open_sql_session_repeats_whole_statements_and_ends_after_any_failure(self):
        answer = (
            "import os, sys\n"
            "for line in sys.stdin:\n"
            "    if line.startswith('EXIT'): sys.exit(1)\n"
            "    if line.startswith('SELECT'): print(line.split(\"'\")[1], flush=True)\n"
            "    if line.startswith('PID'): print(os.getpid(), flush=True)\n"
        )
        command = [sys.executable, "-c", answer]
        with OpenSqlSession() as sql:
            first = sql(command, "PID\n", timeout=10)
            self.assertEqual(sql(command, "PID\n", timeout=10), first)
            self.assertEqual(sql(command, "\n", timeout=10), "")
            with self.assertRaisesRegex(RuntimeError, "session ended"):
                sql(command, "EXIT\n", timeout=10)
            self.assertNotEqual(sql(command, "PID\n", timeout=10), first)
            with self.assertRaisesRegex(RuntimeError, "another read"):
                sql([*command, "other"], "PID\n", timeout=10)
            silent = [sys.executable, "-c", "import time; time.sleep(30)"]
            with self.assertRaisesRegex(RuntimeError, "did not arrive"):
                sql(silent, "PID\n", timeout=0.2)
            sql(command, "PID\n", timeout=10)
            process = sql._process
        self.assertIsNotNone(process.poll())

    def test_account_reply_uses_the_window_only_after_a_complete_reply(self):
        binding = {name: name for name in attestation._BINDING_FIELDS}
        key = Mock()
        key.sign.return_value = b"signature"
        read_binding, custody, access, local = Mock(return_value=binding), Mock(), Mock(), Mock()
        attestor = attestation.InstalledInitialAccountAttestor(
            Mock(), {}, key, "key", read_binding, custody, access,
            window=self.window, require_local_current=local,
        )
        context = (
            {"originalRequestId": "request", "accountId": "account"},
            {"tenantGameplayTag": "tenant", "playableStateNamespaceId": "namespace"},
        )
        now = attestation._now_millis()
        challenge = {
            **binding, "schema": attestation._REQUEST, "owner": context[0], "target": context[1],
            "observationNonce": "a" * 43, "observationIssuedAtEpochMillis": now,
            "observationExpiresAtEpochMillis": now + 10_000,
        }

        def reply():
            for check in (read_binding, custody, access, local):
                check.reset_mock()
            attestor._reply(challenge, Event(), lambda phase: None)

        with patch.object(attestation, "read_original_initial_account_context", return_value=context) as sql:
            self.window.open()
            reply()
            self.assertEqual((read_binding.call_count, custody.call_count, access.call_count), (1, 1, 1))
            reply()
            self.assertEqual((read_binding.call_count, custody.call_count, access.call_count), (0, 0, 0))
            local.assert_called_once_with()
            sql.return_value = (context[0], {**context[1], "tenantGameplayTag": "other"})
            with self.assertRaises(RuntimeError):
                attestor._reply(challenge, Event(), lambda phase: None)
            self.window.close(Mock())
            access.assert_called_once_with("tenant", "account", "namespace")
            read_binding.assert_called_once_with()
            self.window.open()
            sql.return_value = context
            reply()
            self.assertEqual((read_binding.call_count, custody.call_count, access.call_count), (1, 1, 1))
            # Even a single full answer owes a closing check in the new window.
            self.window.close(Mock())
            self.assertEqual((read_binding.call_count, access.call_count), (2, 2))
            self.window.open()
            read_binding.return_value = {**binding, "attestorBinding": "replaced"}
            signatures = key.sign.call_count
            with self.assertRaisesRegex(RuntimeError, "deployment changed"):
                reply()
            self.assertEqual(key.sign.call_count, signatures)
            read_binding.return_value = binding
            reply()
            self.assertEqual((read_binding.call_count, custody.call_count, access.call_count), (1, 1, 1))
            reply()
            self.assertEqual((read_binding.call_count, access.call_count, local.call_count), (0, 0, 1))
            read_binding.return_value = {**binding, "attestorBinding": "replaced"}
            with self.assertRaisesRegex(RuntimeError, "deployment changed"):
                self.window.close(Mock())

    def test_generation_cannot_join_a_reopened_window(self):
        self.window.open()
        original = self.window.open_generation()
        self.window.close(Mock())
        self.assertIsNone(self.window.open_generation())
        self.window.open()
        self.assertNotEqual(self.window.open_generation(), original)
        self.assertFalse(self.window.join("initial-account", Mock(), generation=original))
        with self.assertRaisesRegex(RuntimeError, "has changed"):
            self.window.require_open(generation=original)
        current = self.window.open_generation()
        check = Mock()
        self.assertTrue(self.window.join("initial-account", check, generation=current))
        self.window.close(Mock())
        check.assert_called_once_with()

    def test_region_cache_probe_timeout_refuses_context_exit(self):
        (self.root / "coordination-hold").mkdir()
        scope = Mock(root=self.root)
        cache = Mock()
        cache.name = "redis-cache"
        reached = Event()
        command = ["kubectl", "exec", "redis-cache", "redis-cli", "INFO", "SERVER"]
        scope.kubectl.return_value = command
        timeout = subprocess.TimeoutExpired(command, 5)

        def expire(*args, **kwargs):
            reached.set()
            raise timeout

        def read_cache(*args, **kwargs):
            return incarnation._read_cache_work(scope, cache, lambda seconds: seconds, 1, 2)

        token = kind_serial_hold._POST_OPEN_RECEIVER.set((time.monotonic() + 30, Future()))
        self.addCleanup(kind_serial_hold._POST_OPEN_RECEIVER.reset, token)
        with (
            patch.dict(os.environ, {"FIREMUD_SMOKE_INSTALLED_POSITIVE_TRANSPORT": "websocket"}),
            patch.object(region.RetainedPod, "read", return_value=cache),
            patch.object(region, "read_installed_fixture_actor", return_value={"actor": "exact"}),
            patch.object(region, "_requested_region"),
            patch.object(region, "_require_recovery_workers_absent"),
            patch.object(region, "read_installed_region_observation", side_effect=read_cache),
            patch.object(incarnation.subprocess, "run", side_effect=expire) as probe,
            self.assertRaisesRegex(RuntimeError, "Installed first-region owner refused") as refused,
            region.serve_installed_region_hold(scope, {}, Mock(), Mock(), Mock(), Mock()),
        ):
            self.assertTrue(reached.wait(5))
        self.assertIs(refused.exception.__cause__, timeout)
        probe.assert_called_once_with(command, input=b"", capture_output=True, check=False, timeout=5)
        self.assertEqual(scope.kubectl.call_args.args[-2:], ("INFO", "SERVER"))

    def test_region_is_read_in_full_before_play_and_again_at_close(self):
        (self.root / "coordination-hold").mkdir()
        actor, provisional = {"actor": "exact"}, Event()
        tag = "r1-" + "-".join(("1" * 32, "2" * 32, "3" * 32))
        observed = Mock(
            coordination_key_types=((f"tick:{{{tag}}}:meta", "none"),
                                    (f"tick-executor-lease:{{{tag}}}", "none"),
                                    (f"tick:{{{tag}}}:session-binding:42", "none")),
            cache_key_types=tuple((key, "none") for key in (
                "queue", "pending", "command-index", "command-index-ready", "mutation-lock", "lock",
            )),
            durable_work=(("commands", False),),
        )

        def receipt(*_):
            if not provisional.is_set():
                raise RuntimeError("not provisional")
            return {"transitionId": "one"}

        directory = self.root / "coordination-hold/region"
        # The installed runner receives an explicit run directory. Exercise the real
        # region socket under that short root while the ambient TMPDIR is too deep.
        deep = self.root / ("nested-" * 12)
        deep.mkdir()
        if os.name == "posix":
            self.assertGreaterEqual(len(os.fsencode(deep / "coordination-hold/region/coordination.sock")), 104)

        def wait_for(path):
            deadline = time.monotonic() + 5
            while not path.exists() and time.monotonic() < deadline:
                time.sleep(0.01)
            self.assertTrue(path.exists(), path)

        scope = Mock(root=self.root)
        # The region worker runs only inside the bounded receiver that follows OPEN.
        token = kind_serial_hold._POST_OPEN_RECEIVER.set((time.monotonic() + 30, Future()))
        self.addCleanup(kind_serial_hold._POST_OPEN_RECEIVER.reset, token)
        with (
            patch.object(tempfile, "tempdir", str(deep)),
            patch.object(region.RetainedPod, "read"),
            patch.object(region, "read_installed_fixture_actor", return_value=actor),
            patch.object(region, "read_installed_original_new_receipt", side_effect=receipt),
            patch.object(region, "_requested_region"),
            patch.object(region, "_require_recovery_workers_absent"),
            patch.object(region, "_record", return_value=b"region record"),
            patch.object(region, "read_installed_region_observation", return_value=observed) as complete,
            patch.object(region, "provision_installed_capacity_evidence_budget") as budget,
            region.serve_installed_region_hold(scope, {}, Mock(), Mock(), Mock(), Mock(), window=self.window),
        ):
            wait_for(directory / "prepared")
            self.assertEqual(tempfile.gettempdir(), str(deep))
            if os.name == "posix":
                self.assertTrue((directory / "coordination.sock").is_socket())
                self.assertLess(len(os.fsencode(directory / "coordination.sock")), 104)
            self.assertEqual(complete.call_count, 1)
            self.assertFalse((directory / "expected-digest").exists())
            self.window.open()
            provisional.set()
            wait_for(directory / "expected-digest")
            budget.assert_called_once()
            self.assertEqual(complete.call_count, 1)
            self.window.close(Mock())
            self.assertEqual(complete.call_count, 2)


if __name__ == "__main__":
    unittest.main()
