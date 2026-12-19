#!/usr/bin/env python3
"""Test the installed custody boundary over a real private Unix socket."""

import hashlib
import json
import os
import socket
import tempfile
import unittest
from contextlib import ExitStack
from dataclasses import replace
from pathlib import Path
from threading import Event, Thread
from uuid import UUID

from kind_application_custody import FixtureCustodyUnavailable, FixtureInstallationCustody
from kind_coordination_tls import RunScope
from kind_login_coordination_hold import (
    HOLD_ENABLED,
    HOLD_SOCKET,
    SOCKET_PATH,
    CoordinationProtection,
    mount_coordination_owner,
    private_coordination_socket,
    serve_coordination_during_play,
)
from kind_shared_backing import COORDINATION_HOLD_CLAIM, declarations

ARTIFACT = b'{"testWorldInstallation":true}'
PIN = f"sha256:{hashlib.sha256(ARTIFACT).hexdigest()}"
SCOPE = RunScope("owned-run", UUID(int=71), UUID(int=72), "owned-redis-binding")
PROTECTION = CoordinationProtection(SCOPE, PIN, 17)


class KindLoginCoordinationHoldTest(unittest.TestCase):
    def setUp(self):
        self.contexts = ExitStack()
        self.addCleanup(self.contexts.close)
        directory = self.contexts.enter_context(
            tempfile.TemporaryDirectory(prefix="fm-", dir="/tmp" if os.name == "posix" else None)
        )
        self.path = Path(directory).resolve() / "coordination.sock"
        self.endpoint = self.contexts.enter_context(private_coordination_socket(self.path))
        self.custody = FixtureInstallationCustody(SCOPE.run_id)
        self.redis = PROTECTION
        self.world = True
        self.redis_reads = 0
        self.world_reads = 0

    def test_only_the_exact_game_session_uid_can_mount_its_prebound_hold(self):
        container = {
            "name": "game-session-service",
            "env": [{"name": HOLD_ENABLED, "value": "true"}, {"name": HOLD_SOCKET, "value": SOCKET_PATH}],
            "securityContext": {"runAsUser": 999},
        }
        spec = {"containers": [container]}
        deployment = {
            "metadata": {"name": "game-session-service", "namespace": "dev"},
            "spec": {"template": {"spec": spec}},
        }
        with self.assertRaisesRegex(ValueError, "runtime UID differs"):
            mount_coordination_owner(deployment, 10001)
        mount_coordination_owner(deployment, 999)
        (pv, claim) = declarations("dev", "fixture-control-plane", coordination_hold=True)[-1]
        self.assertEqual(claim["metadata"]["name"], COORDINATION_HOLD_CLAIM)
        self.assertEqual(pv["spec"]["claimRef"]["name"], COORDINATION_HOLD_CLAIM)
        self.assertEqual(spec["volumes"], [{
            "name": COORDINATION_HOLD_CLAIM,
            "persistentVolumeClaim": {"claimName": COORDINATION_HOLD_CLAIM, "readOnly": True},
        }])
        self.assertEqual(container["volumeMounts"], [
            {"name": COORDINATION_HOLD_CLAIM, "mountPath": str(Path(SOCKET_PATH).parent), "readOnly": True},
        ])
        with self.assertRaisesRegex(ValueError, "one read-only mount"):
            mount_coordination_owner(deployment, 999)

    def seal(self):
        def verify_world():
            self.world_reads += 1
            if not self.world:
                raise FixtureCustodyUnavailable("retained World seal disappeared")

        self.custody.seal("world-operation", ARTIFACT, verify_world, installation_digest=PIN)

    def bind(self, protection=PROTECTION):
        def read_redis():
            self.redis_reads += 1
            return self.redis

        return self.custody.bind_initial_login_coordination(self.endpoint, protection, read_redis)

    def connect(self, hold):
        def serve():
            with self.endpoint.listener.accept()[0] as connection:
                hold.serve(connection, idle_seconds=3)

        server = Thread(target=serve, daemon=True)
        server.start()
        self.addCleanup(server.join, 4)
        client = self.contexts.enter_context(socket.socket(socket.AF_UNIX, socket.SOCK_STREAM))
        client.settimeout(3)
        client.connect(str(self.path))
        response = self.contexts.enter_context(client.makefile("rb"))
        return server, client, response

    def acquire(self, client, response):
        client.sendall(b"ACQUIRE\n")
        status, length = response.readline().split()
        self.assertEqual(status, b"OK")
        data = json.loads(response.read(int(length)))
        self.assertEqual(data, {
            "schema": "firemud-kind-initial-login-coordination-hold/v1",
            "runId": "owned-run",
            "protectedBindingId": "owned-redis-binding",
            "familyScope": "session:game:initial-context:v1:",
            "fence": 17,
        })
        self.assertIs(type(data["fence"]), int)

    def scoped(self, client, response, command, *, available=True):
        exchange_id = b"0" * 32
        client.sendall(command + b" " + exchange_id + b"\n")
        expected = b"OK " + command + b" " + exchange_id + b"\n" if available else b"UNAVAILABLE\n"
        self.assertEqual(response.readline(), expected)

    def test_player_checks_share_one_current_socket_across_two_released_scopes(self):
        self.seal()
        hold = self.bind()
        with serve_coordination_during_play(self.endpoint, hold, exchange_seconds=3):
            for _ in range(2):
                with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as client:
                    client.settimeout(3)
                    client.connect(str(self.path))
                    with client.makefile("rb") as response:
                        self.acquire(client, response)
                        self.scoped(client, response, b"CURRENT")
                        self.scoped(client, response, b"CLOSE")
        self.assertFalse(hold.uncertain)
        self.assertGreaterEqual(self.redis_reads, 7)

    def test_player_check_cannot_succeed_after_abandoning_an_issued_scope(self):
        self.seal()
        hold = self.bind()
        with (
            self.assertRaisesRegex(RuntimeError, "did not confirm release"),
            serve_coordination_during_play(self.endpoint, hold, exchange_seconds=3),
            socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as client,
        ):
            client.settimeout(3)
            client.connect(str(self.path))
            with client.makefile("rb") as response:
                self.acquire(client, response)
        self.assertTrue(hold.uncertain)

    def test_requires_exact_sealed_world_and_owner_pins(self):
        with self.assertRaises(FixtureCustodyUnavailable):
            self.bind()
        self.seal()
        for protection in (
            replace(PROTECTION, scope=replace(SCOPE, run_id="other-run")),
            replace(PROTECTION, installation_digest="sha256:" + "1" * 64),
        ):
            with self.subTest(protection=protection), self.assertRaises(FixtureCustodyUnavailable):
                self.bind(protection)
        self.redis = replace(PROTECTION, scope=replace(SCOPE, protected_binding_id="other-binding"))
        with self.assertRaises(FixtureCustodyUnavailable):
            self.bind()
        self.redis = PROTECTION
        with self.assertRaises(FixtureCustodyUnavailable):
            self.bind()

    def test_rejects_non_positive_or_inexact_generation(self):
        for generation in (False, True, 0, -1, 1.0, "1", 2**63):
            with self.subTest(generation=generation), self.assertRaises(ValueError):
                replace(PROTECTION, generation=generation)

    def test_wire_refuses_caller_supplied_scope_and_binding(self):
        self.seal()
        hold = self.bind()
        _, client, response = self.connect(hold)
        client.sendall(b"ACQUIRE different-binding different-family\n")
        self.assertEqual(response.readline(), b"UNAVAILABLE\n")

    def test_currentness_loss_quarantines_the_issued_scope(self):
        self.seal()
        hold = self.bind()
        server, client, response = self.connect(hold)
        self.acquire(client, response)
        self.redis = replace(PROTECTION, generation=18)
        self.scoped(client, response, b"CURRENT", available=False)
        server.join(4)
        self.assertFalse(server.is_alive())
        self.redis = PROTECTION
        _, _, response = self.connect(hold)
        self.assertEqual(response.readline(), b"UNAVAILABLE\n")
        with self.assertRaises(FixtureCustodyUnavailable):
            self.bind()

    def test_world_seal_is_checked_during_release(self):
        self.seal()
        hold = self.bind()
        _, client, response = self.connect(hold)
        self.acquire(client, response)
        self.world = False
        self.scoped(client, response, b"CLOSE", available=False)

    def test_listener_permissions_are_part_of_the_retained_backing(self):
        self.seal()
        hold = self.bind()
        _, client, response = self.connect(hold)
        self.acquire(client, response)
        self.path.chmod(0o660)
        self.scoped(client, response, b"CURRENT", available=False)

    def test_close_leaves_scope_sealed_and_rechecks_owner_each_time(self):
        self.seal()
        hold = self.bind()
        for _ in range(2):
            server, client, response = self.connect(hold)
            self.acquire(client, response)
            self.scoped(client, response, b"CURRENT")
            self.scoped(client, response, b"CLOSE")
            server.join(4)
            self.assertFalse(server.is_alive())
        self.assertEqual(self.world_reads, 8)
        self.assertEqual(self.redis_reads, 7)
        with self.assertRaises(FixtureCustodyUnavailable):
            self.bind()
        with self.assertRaises(FixtureCustodyUnavailable):
            self.custody.mutate_installation(lambda: self.fail("CLOSE released installation"))

    def test_live_lease_excludes_overlapping_terminal_cleanup_and_restoration(self):
        self.seal()
        hold = self.bind()
        _, client, response = self.connect(hold)
        self.acquire(client, response)
        attempted = Event()
        authenticated = Event()
        restored = Event()

        def verify_terminal():
            authenticated.set()
            return "world-operation", PIN, "committed"

        def cleanup():
            attempted.set()
            self.custody.cleanup(verify_terminal, restored.set)

        worker = Thread(target=cleanup, daemon=True)
        self.addCleanup(worker.join, 4)
        worker.start()
        self.assertTrue(attempted.wait(1))
        self.assertFalse(authenticated.wait(0.1))
        self.assertFalse(restored.is_set())
        with self.assertRaises(FixtureCustodyUnavailable):
            self.custody.mutate_installation(lambda: self.fail("restored during lease"))
        self.scoped(client, response, b"CURRENT")
        self.assertFalse(restored.is_set())
        self.scoped(client, response, b"CLOSE")
        self.assertTrue(restored.wait(1))
        self.assertTrue(authenticated.is_set())

    def test_uncertain_disconnect_cannot_authorize_cleanup_with_world_terminal_evidence(self):
        self.seal()
        hold = self.bind()
        server, client, response = self.connect(hold)
        self.acquire(client, response)
        client.shutdown(socket.SHUT_RDWR)
        server.join(4)
        self.assertFalse(server.is_alive())

        def verify_terminal():
            return "world-operation", PIN, "committed"

        with self.assertRaisesRegex(FixtureCustodyUnavailable, "uncertain Coordination release"):
            self.custody.cleanup(verify_terminal, lambda: self.fail("removed after uncertain release"))
        _, _, response = self.connect(hold)
        self.assertEqual(response.readline(), b"UNAVAILABLE\n")


if __name__ == "__main__":
    unittest.main()
