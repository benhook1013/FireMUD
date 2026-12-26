"""Offline regression for the installed migration driver's bounded owner observations."""
import hashlib
import json
import sys
import unittest
from pathlib import Path
from unittest.mock import MagicMock, Mock, patch
from uuid import UUID

BOOTSTRAP = Path(__file__).resolve().parents[1] / "hosted/account-bootstrap"
sys.path[:0] = [str(BOOTSTRAP / "installed-smoke"), str(BOOTSTRAP)]

import kind_native_backing as backing_module
import kind_smoke_legacy_migration as legacy
import kind_smoke_migration_driver as driver


def fixture():
    storage = {field: str(index) for index, field in enumerate(driver._STORAGE_IDENTITY_FIELDS, 1)}
    initialization = {
        "storageIdentity": storage,
        "cohortId": "cohort",
        "legacyWriterFence": "fence",
        "fenceDigest": "digest",
    }
    common = {key: initialization[key] for key in ("cohortId", "legacyWriterFence", "fenceDigest")}
    challenge = {
        **common, "schema": driver._SCHEMA, "kind": "reobserve", "sequence": 1,
        "storageIdentityDigest": driver._storage_identity_digest(storage),
        "nonce": "12345678-1234-4234-8234-123456789abc",
        "postgres": {"observed": "postgres"}, "redis": {"observed": "redis"},
    }
    return initialization, challenge


class MigrationDriverDeadlineTest(unittest.TestCase):
    def test_timeout_stops_exact_child_before_executor_joins_and_refuses_further_reads(self):
        initialization, challenge = fixture()
        child = MagicMock()
        child.__enter__.return_value = child
        child.poll.return_value = None
        events, callbacks = [], []
        child.stdin.close.side_effect = lambda: events.append("close")
        child.terminate.side_effect = lambda: events.append("terminate")

        def wait(*, timeout):
            self.assertEqual(timeout, 10)
            events.append("wait")
            return 0

        child.wait.side_effect = wait
        reads = MagicMock()
        reads.__enter__.return_value = reads

        def submit(read, remaining):
            callbacks.append((read, remaining))
            future = Mock()
            future.result.side_effect = TimeoutError("synthetic observation timeout")
            return future

        def join(*_args):
            events.append("join")
            self.assertEqual(len(callbacks), 3)
            for _, remaining in callbacks:
                with self.assertRaisesRegex(TimeoutError, "cancelled"):
                    remaining(12)

        reads.submit.side_effect = submit
        reads.__exit__.side_effect = join
        scope = Mock(root=Path("/synthetic"))
        observers = [Mock(), Mock(), Mock()]
        with (
            patch.object(Path, "open", return_value=MagicMock()),
            patch.object(driver.subprocess, "Popen", return_value=child),
            patch.object(driver.concurrent.futures, "ThreadPoolExecutor", return_value=reads),
            patch.object(driver, "_read_challenges", return_value=iter([challenge])),
            patch.object(driver, "_send_frame") as send,
            patch.object(driver.time, "monotonic", return_value=0),
            self.assertRaisesRegex(TimeoutError, "synthetic observation timeout"),
        ):
            driver.run_fenced_migration(scope, "pod/postgres", initialization,
                require_fence=observers[0], observe_postgres=observers[1], observe_redis=observers[2])
        self.assertEqual(events, ["close", "terminate", "wait", "join"])
        send.assert_called_once_with(child.stdin, initialization)
        child.kill.assert_not_called()
        for observe in observers:
            observe.assert_not_called()

    def test_successful_observations_and_final_fence_share_remaining_deadline(self):
        initialization, challenge = fixture()
        child = MagicMock()
        child.__enter__.return_value = child
        child.poll.return_value = 0
        child.wait.return_value = 0
        reads = MagicMock()
        reads.__enter__.return_value = reads
        clock = [0]
        caps = []

        def submit(read, remaining):
            clock[0] = 380
            future = Mock()
            future.result.return_value = read(remaining)
            return future

        def fence(remaining):
            caps.append(("fence", remaining(50)))

        def observed(name, remaining):
            caps.append((name, remaining(12)))
            return {"observed": name}

        reads.submit.side_effect = submit
        scope = Mock(root=Path("/synthetic"))
        with (
            patch.object(Path, "open", return_value=MagicMock()),
            patch.object(driver.subprocess, "Popen", return_value=child),
            patch.object(driver.concurrent.futures, "ThreadPoolExecutor", return_value=reads),
            patch.object(driver, "_read_challenges", return_value=iter([challenge])),
            patch.object(driver, "_send_frame") as send,
            patch.object(driver.time, "monotonic", side_effect=lambda: clock[0]),
        ):
            self.assertEqual(driver.run_fenced_migration(scope, "pod/postgres", initialization,
                require_fence=fence, observe_postgres=lambda remaining: observed("postgres", remaining),
                observe_redis=lambda remaining: observed("redis", remaining)), 1)
        self.assertEqual(caps, [("fence", 10), ("postgres", 10), ("redis", 10), ("fence", 10)])
        self.assertEqual(send.call_count, 2)
        response = send.call_args.args[1]
        self.assertEqual(response["kind"], "observed")
        self.assertEqual(response["nonce"], challenge["nonce"])
        self.assertEqual(response["storageIdentity"], initialization["storageIdentity"])
        child.terminate.assert_not_called()
        child.kill.assert_not_called()
        child.stdin.close.assert_called_once()

    def test_storage_reads_recompute_cap_before_every_external_read(self):
        backing = Mock(kube=["inert-kubectl"])
        acl = b"inert-acl"
        trust = "a" * 64
        installation = Mock()
        installation.transport.ca_sha256 = trust
        installation.transport.redis_files = {"users.acl": acl}
        values = [
            "port\n0", "tls-port\n" + str(legacy.REDIS_PORT), "cluster_enabled:0", "0",
            "id=1 user=" + legacy.MIGRATION_OBSERVER, "run_id:" + "b" * 40,
            f"{trust} {legacy.REDIS_ROOT}/ca.crt {hashlib.sha256(acl).hexdigest()} {legacy.REDIS_ROOT}/users.acl",
        ]
        caps = [9, 8, 7, 6, 5, 4, 3]
        cap = Mock(side_effect=caps)
        with patch.object(legacy, "run", side_effect=values) as run:
            result = legacy._redis_observation(backing, installation, "synthetic-password", cap_timeout=cap)
            self.assertEqual(result["runId"], "b" * 40)
        self.assertEqual([call.kwargs["timeout"] for call in run.call_args_list], caps)
        self.assertEqual([call.args for call in cap.call_args_list], [(12,)] * 7)
        with patch.object(legacy, "run", return_value="port\n0") as run:
            with self.assertRaisesRegex(TimeoutError, "expired"):
                legacy._redis_observation(
                    backing, installation, "synthetic-password",
                    cap_timeout=Mock(side_effect=[4, TimeoutError("expired")]),
                )
            self.assertEqual(run.call_count, 1)
        with patch.object(legacy, "run", return_value="inert") as run:
            self.assertEqual(legacy.postgres_read(backing, "synthetic statement", cap_timeout=lambda _: 2), "inert")
            self.assertEqual(run.call_args.kwargs["timeout"], 2)

    def test_scope_checks_recompute_cap_before_every_native_identity_read(self):
        backing = object.__new__(backing_module.KindBacking)
        backing.kube = ["inert-kubectl"]
        backing.cluster, backing.node = "fixture", "fixture-control-plane"
        backing.docker_node_id = "a" * 64
        backing.cluster_uid, backing.namespace_uid, backing.node_uid = (str(UUID(int=i)) for i in (1, 2, 3))
        inspect = [{"Id": backing.docker_node_id, "Name": "/" + backing.node, "State": {"Running": True},
                    "Config": {"Labels": {"io.x-k8s.kind.cluster": backing.cluster,
                                           "io.x-k8s.kind.role": "control-plane"}}}]
        anchor = {"metadata": {"name": "kube-system", "uid": backing.cluster_uid}, "status": {"phase": "Active"}}
        namespace = {"metadata": {"name": "dev", "uid": backing.namespace_uid}, "status": {"phase": "Active"}}
        node = {"metadata": {"name": backing.node, "uid": backing.node_uid,
                             "labels": {"kubernetes.io/hostname": backing.node}}}
        caps = [8, 7, 6, 5, 4]
        cap = Mock(side_effect=caps)
        # The namespace and node reads run in parallel, so answer each by what it asks for.
        replies = {"kube-system": anchor, "dev": namespace, backing.node: node, backing.docker_node_id: inspect}

        def reply(argv, **_):
            return json.dumps(next((replies[word] for word in argv if word in replies), {}))

        with patch.object(backing_module, "run", side_effect=reply) as run:
            backing.check_scope(cap_timeout=cap)
            backing.get_list("pods", cap_timeout=cap)
        timeouts = [call.kwargs["timeout"] for call in run.call_args_list]
        self.assertEqual((timeouts[0], sorted(timeouts[1:4]), timeouts[4]), (8, [5, 6, 7], 4))
        self.assertEqual([call.args for call in cap.call_args_list], [(50,)] * 5)


class RedisWriterTest(unittest.TestCase):
    def test_only_a_connection_that_never_sent_a_command_is_no_writer(self):
        # The first row is what a health check that only opens the port leaves in a real Redis 8.
        for row, writer in (
            ("flags=N cmd=NULL user=default", False), ("flags=N cmd=client|list user=coord_migration_observer", False),
            ("flags=S cmd=replconf user=coord_replica", False), ("flags=N cmd=set user=default", True),
            ("flags=N cmd=auth user=gamesession_coord_app", True), ("flags=N cmd=NULL user=gamesession_coord_app", True),
        ):
            with self.subTest(row):
                self.assertEqual(bool(legacy._redis_writers("id=1 name= " + row)), writer)


if __name__ == "__main__":
    unittest.main()
