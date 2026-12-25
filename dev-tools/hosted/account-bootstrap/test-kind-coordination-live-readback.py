"""Offline checks of the disposable Coordination owner evidence boundary."""

import unittest
from base64 import b64encode
from contextlib import contextmanager, nullcontext
from copy import deepcopy
from dataclasses import replace
from hashlib import sha256
from io import BytesIO
from unittest import mock
from uuid import UUID

from kind_coordination_live_readback import (
    CoordinationOwnerReadback,
    CoordinationReadback,
    LiveRedisState,
    RedisMemberPin,
    RetainedAofReceipt,
    expected_installed_configuration,
)
from kind_coordination_native import CoordinationNativeProbe, _read_configuration
from kind_coordination_tls import (
    GAME_SESSION_PREFIX,
    PRIMARY_HOST,
    REDIS_IMAGE,
    REDIS_ROOT,
    REPLICA_HOST,
    CoordinationTransport,
    OwnerProbeInput,
    RunScope,
)
from kind_installed_play_manifest import PreboundClaim
from kind_login_coordination_hold import CoordinationProtection
from kind_play_mutation_fence import FenceIdentity, render_fence

NODE = "play-control-plane"
FENCE = "world-hold-run"
COMMAND = ("redis-server", str(REDIS_ROOT / "redis.conf"))
PORT = {"name": "tcp-6380", "protocol": "TCP"}
SCOPE = RunScope("held-run", UUID(int=1), UUID(int=2), "held-redis")
PROTECTION = CoordinationProtection(SCOPE, "sha256:" + "0" * 64, 4)
EPOCH = UUID(int=3)


def uid(i):
    return str(UUID(int=i))


def resource(kind, name, object_uid, *, namespaced=False, **fields):
    metadata = {"name": name, "uid": object_uid}
    if namespaced:
        metadata["namespace"] = SCOPE.namespace
    return {"apiVersion": "v1", "kind": kind, "metadata": metadata, **fields}


class CoordinationNativeAofCaptureTest(unittest.TestCase):
    def test_refused_ack_and_live_probe_key_cannot_supply_a_fresh_receipt(self):
        owner = OwnerProbeInput(SCOPE, "1" * 64, "2" * 64)
        transport = CoordinationTransport(
            REDIS_IMAGE, COMMAND, "a" * 64, "b" * 64, "c" * 64, {}, {}, {}, owner.key,
        )
        probe = CoordinationNativeProbe(transport, owner, 1234, 2345)
        primary, replica = {"run_id": "1" * 40, "master_replid": "3" * 40}, {
            "run_id": "2" * 40, "master_replid": "3" * 40,
        }
        connections = []
        requests = []

        @contextmanager
        def connected(_self, host):
            connection = object()
            stream = object()
            connections.append((host, connection, stream))
            yield connection, stream, "a" * 64

        def info(connection, stream):
            host, active_connection, active_stream = connections[-1]
            self.assertIs(connection, active_connection)
            self.assertIs(stream, active_stream)
            return primary if host == PRIMARY_HOST else replica

        values = [UUID(int=index).hex for index in (10, 11, 12)]
        responses = iter((
            12, b"OK", (1, 0),  # Initial write was not durably acknowledged.
            13, None,             # Redis still retains the expiring NX key.
            14, b"OK", (1, 1), values[2].encode("ascii"), 14,
        ))

        def request(connection, stream, *arguments):
            host, active_connection, active_stream = connections[-1]
            self.assertEqual(PRIMARY_HOST, host)
            self.assertIs(connection, active_connection)
            self.assertIs(stream, active_stream)
            requests.append((connection, arguments))
            return next(responses)

        with (
            mock.patch.object(CoordinationNativeProbe, "_connected", connected),
            mock.patch("kind_coordination_native._read_info", side_effect=info),
            mock.patch("kind_coordination_native._request", side_effect=request),
            mock.patch("kind_coordination_native.uuid4", side_effect=[UUID(int=index) for index in (10, 11, 12)]),
        ):
            with self.assertRaisesRegex(ValueError, "native observation unavailable"):
                probe.capture_retained_aof(EPOCH, primary["run_id"])
            with self.assertRaisesRegex(ValueError, "native observation unavailable"):
                probe.capture_retained_aof(EPOCH, primary["run_id"])
            # Only a genuinely fresh NX write after the previous key expires earns a receipt.
            receipt = probe.capture_retained_aof(EPOCH, primary["run_id"])

        self.assertEqual([
            REPLICA_HOST, PRIMARY_HOST, REPLICA_HOST, PRIMARY_HOST, REPLICA_HOST, PRIMARY_HOST,
        ], [host for host, _, _ in connections])
        self.assertEqual([
            ("CLIENT", "ID"), ("SET", owner.key, values[0], "NX", "PX", "30000"), ("WAITAOF", "1", "1", "2000"),
            ("CLIENT", "ID"), ("SET", owner.key, values[1], "NX", "PX", "30000"),
            ("CLIENT", "ID"), ("SET", owner.key, values[2], "NX", "PX", "30000"),
            ("WAITAOF", "1", "1", "2000"), ("GET", owner.key), ("CLIENT", "ID"),
        ], [arguments for _, arguments in requests])
        self.assertEqual([connections[1][1]] * 3 + [connections[3][1]] * 2 + [connections[5][1]] * 5,
                         [connection for connection, _ in requests])
        digest = sha256(values[2].encode("ascii")).hexdigest()
        self.assertEqual(
            RetainedAofReceipt(EPOCH, primary["run_id"], replica["run_id"], "3" * 40,
                               14, 14, (1, 1), digest, digest),
            receipt,
        )


class KindCoordinationLiveReadbackTest(unittest.TestCase):
    def setUp(self):
        self.events = []
        self.backing = {}
        self.transport = CoordinationTransport(REDIS_IMAGE, COMMAND, "a" * 64, "b" * 64, "c" * 64,
                                               {"redis.conf": b"primary"}, {"redis.conf": b"replica"}, {
                                                   "game-session-service": {
                                                       f"{GAME_SESSION_PREFIX}PROTECTED_BINDING_ID":
                                                           SCOPE.protected_binding_id,
                                                   },
                                               })
        native = LiveRedisState("1" * 40, "2" * 40, "3" * 40, "3" * 40, "master", "slave", 1, "10.8.0.2",
                                PRIMARY_HOST, 6380, "up", True, True, "b" * 64, "c" * 64, "a" * 64)
        receipt = RetainedAofReceipt(EPOCH, "1" * 40, "2" * 40, "3" * 40, 12, 12, (1, 1), "d" * 64, "d" * 64)
        node = resource("Node", NODE, uid(10), status={"conditions": [{"type": "Ready", "status": "True"}]})
        node["metadata"]["labels"] = {"kubernetes.io/hostname": NODE}
        namespace = resource("Namespace", SCOPE.namespace, str(SCOPE.namespace_uid), status={"phase": "Active"})
        volumes, claims, secrets, pods, members = {}, {}, {}, [], {}
        for index, name in enumerate((PRIMARY_HOST, REPLICA_HOST), 1):
            pin = self.member(index, name)
            members[name] = pin
            self.backing[pin.backing_path] = (pin.claim.node_uid, pin.backing_identity)
            volume, claim, secret, pod = self.objects(index, name, pin)
            volumes[pin.claim.volume_name], claims[pin.claim_name], secrets[pin.secret_name] = volume, claim, secret
            pods.append(pod)
        ports = {"tcp-6380": 6380}
        primary = {
            "podUid": members[PRIMARY_HOST].pod_uid, "podIp": "10.8.0.1",
            "serviceUid": uid(30), "clusterIp": "10.7.0.1", "ports": ports,
        }
        service = resource("Service", PRIMARY_HOST, primary["serviceUid"], namespaced=True, spec={
            "selector": {"firemud.dev/workload": PRIMARY_HOST}, "type": "ClusterIP",
            "clusterIP": primary["clusterIp"], "clusterIPs": [primary["clusterIp"]], "ipFamilies": ["IPv4"],
            "ports": [{**PORT, "port": 6380, "targetPort": "tcp-6380"}],
        })
        endpoint = resource("EndpointSlice", f"{PRIMARY_HOST}-slice", uid(31), namespaced=True,
                            addressType="IPv4", ports=[{**PORT, "port": 6380}], endpoints=[{
                                "addresses": [primary["podIp"]], "nodeName": NODE, "conditions": {"ready": True},
                                "targetRef": {"kind": "Pod", "namespace": SCOPE.namespace, "name": PRIMARY_HOST,
                                              "uid": primary["podUid"]},
                            }])
        endpoint["apiVersion"] = "discovery.k8s.io/v1"
        endpoint["metadata"].update(labels={
            "kubernetes.io/service-name": PRIMARY_HOST,
            "endpointslice.kubernetes.io/managed-by": "endpointslice-controller.k8s.io",
        }, ownerReferences=[{
            "apiVersion": "v1", "kind": "Service", "name": PRIMARY_HOST,
            "uid": primary["serviceUid"], "controller": True,
        }])
        fenced_volumes = tuple(volumes)
        policy, binding = render_fence(FENCE, NODE, fenced_volumes)
        policy["metadata"].update(uid=uid(32), generation=4)
        binding["metadata"].update(uid=uid(33), generation=1)
        denial = {
            "apiVersion": "v1", "kind": "Status", "status": "Failure", "reason": "Forbidden", "code": 403,
            "details": {"kind": "configmaps", "name": f"{FENCE}-probe"},
            "message": f'configmaps "{FENCE}-probe" is forbidden: ValidatingAdmissionPolicy \'{FENCE}\' with binding '
                       f"'{FENCE}' denied request: run-owned World installation API writes are held",
        }
        self.current = CoordinationReadback(
            UUID(int=0), EPOCH, SCOPE.cluster_uid, namespace, node,
            {"apiVersion": "v1", "kind": "PodList", "metadata": {"resourceVersion": "7"}, "items": pods},
            {"apiVersion": "discovery.k8s.io/v1", "kind": "EndpointSliceList", "metadata": {"resourceVersion": "8"},
             "items": [endpoint]},
            service, secrets, claims, volumes, policy, binding, denial, native,
        )
        self.owner = CoordinationOwnerReadback(
            PROTECTION, self.transport, EPOCH, receipt, NODE, uid(10), members, primary, uid(31), FENCE,
            FenceIdentity(uid(32), 4), FenceIdentity(uid(33), 1), fenced_volumes,
            lambda: self.events.append("exclusion"), self.read, self.backing.__getitem__,
        )

    def read(self, challenge):
        self.events.append(challenge)
        return replace(self.current, challenge=challenge)

    @staticmethod
    def member(index, name):
        volume_name = f"dev-{name}"
        prebound = PreboundClaim(volume_name, uid(70 + index), uid(100 + index), uid(10))
        return RedisMemberPin(uid(40 + index), f"containerd://{index}", f"{name}-tls", uid(50 + index),
                              f"{name}-data", prebound, f"/var/lib/firemud-fixture/dev/{name}", (1, 80 + index))

    def objects(self, index, name, pin):
        bound = {"phase": "Bound"}
        volume = resource("PersistentVolume", pin.claim.volume_name, pin.claim.volume_uid, status=bound, spec={
            "claimRef": {"uid": pin.claim.claim_uid, "name": pin.claim_name, "namespace": SCOPE.namespace},
            "local": {"path": pin.backing_path}, "persistentVolumeReclaimPolicy": "Retain",
            "nodeAffinity": {"required": {"nodeSelectorTerms": [{"matchExpressions": [
                {"key": "kubernetes.io/hostname", "operator": "In", "values": [NODE]},
            ]}]}},
        })
        claim = resource("PersistentVolumeClaim", pin.claim_name, pin.claim.claim_uid, namespaced=True, status=bound,
                         spec={"volumeName": pin.claim.volume_name})
        files = self.transport.redis_files if index == 1 else self.transport.replica_files
        secret = resource("Secret", pin.secret_name, pin.secret_uid, namespaced=True, immutable=True, type="Opaque",
                          data={key: b64encode(contents).decode() for key, contents in files.items()})
        pod_ip = f"10.8.0.{index}"
        pod = resource("Pod", name, pin.pod_uid, namespaced=True, spec={
            "nodeName": NODE, "restartPolicy": "Never", "automountServiceAccountToken": False,
            "securityContext": {"runAsNonRoot": True, "runAsUser": 999, "runAsGroup": 999, "fsGroup": 999},
            "containers": [{
                "name": name, "image": REDIS_IMAGE, "command": list(COMMAND),
                "securityContext": {"allowPrivilegeEscalation": False},
                "ports": [{**PORT, "containerPort": 6380}] if index == 1 else [],
                "volumeMounts": [{"name": "data", "mountPath": "/data"},
                                 {"name": "tls", "mountPath": str(REDIS_ROOT), "readOnly": True}],
            }],
            "volumes": [{"name": "tls", "secret": {"secretName": pin.secret_name, "defaultMode": 0o440}},
                        {"name": "data", "persistentVolumeClaim": {"claimName": pin.claim_name}}],
        }, status={
            "phase": "Running", "podIP": pod_ip, "podIPs": [{"ip": pod_ip}],
            "conditions": [{"type": "Ready", "status": "True"}],
            "containerStatuses": [{"name": name, "imageID": REDIS_IMAGE, "containerID": pin.container_id,
                                   "restartCount": 0, "state": {"running": {}}}],
        })
        pod["metadata"]["labels"] = {"firemud.dev/workload": name}
        return volume, claim, secret, pod

    def test_returns_only_the_retained_protection_after_fresh_held_reads(self):
        self.assertIs(self.owner(), PROTECTION)
        self.assertIs(self.owner(), PROTECTION)
        first, second = self.events[1], self.events[4]
        self.assertIsInstance(first, UUID)
        self.assertNotEqual(first, second)
        self.assertEqual(self.events, ["exclusion", first, "exclusion", "exclusion", second, "exclusion"])

    def test_refuses_a_different_receiver_binding_before_readback(self):
        with self.assertRaisesRegex(ValueError, "receiver binding"):
            replace(self.owner, protection=replace(PROTECTION, scope=replace(
                SCOPE, protected_binding_id="other-fixture-binding",
            )))()
        self.assertEqual(self.events, ["exclusion"])

    def test_wrong_epoch_cluster_or_stale_challenge_refuses(self):
        for patch in ({"dispatch_epoch": UUID(int=4)}, {"cluster_uid": UUID(int=5)}):
            source = lambda challenge, patch=patch: replace(self.current, challenge=challenge, **patch)
            with self.subTest(patch=patch), self.assertRaises(ValueError):
                replace(self.owner, read_current=source)()
        with self.assertRaisesRegex(ValueError, "dispatch"):
            replace(self.owner, read_current=lambda _: self.current)()

    def test_missing_or_wrong_native_receipt_refuses(self):
        for changes in ({"acknowledged": (1, 0)}, {"acknowledged": (True, 1)}, {"acknowledgement_connection_id": 13},
                        {"readback_sha256": "e" * 64}, {"dispatch_epoch": UUID(int=4)}):
            with self.subTest(changes=changes), self.assertRaisesRegex(ValueError, "AOF receipt"):
                replace(self.owner, retained_aof=replace(self.owner.retained_aof, **changes))()

    def test_redis_process_link_or_tls_replacement_refuses(self):
        native = self.current.native
        for changes in ({"connected_replica_ip": "10.8.0.9"}, {"replica_run_id": "4" * 40},
                        {"replica_master_link": "down"}, {"replica_cert_sha256": "f" * 64}):
            with self.subTest(changes=changes), self.assertRaisesRegex(ValueError, "replication, AOF or TLS"):
                self.current = replace(self.current, native=replace(native, **changes))
                self.owner()

    def test_current_mutation_denial_and_backing_identity_are_required(self):
        initial = self.current
        for name, mutation in (
            ("node", lambda item: item.node["metadata"].update(uid=uid(99))),
            ("namespace", lambda item: item.namespace["metadata"].update(uid=uid(99))),
            ("competing endpoint", lambda item: item.endpoint_slices["items"].append(item.endpoint_slices["items"][0])),
            ("unowned AOF working directory", lambda item: item.pods["items"][0]["spec"]["containers"][0]
             .update(workingDir="/tmp")),
            ("TLS config", lambda item: next(iter(item.secrets.values()))["data"].update({"redis.conf": "bad"})),
            ("fence", lambda item: item.fence_policy["metadata"].update(generation=5)),
            ("denial", lambda item: item.fence_denial.update(message="different denial")),
            ("replica claim", lambda item: item.claims[f"{REPLICA_HOST}-data"]["metadata"].update(uid=uid(99))),
        ):
            self.current = deepcopy(initial)
            mutation(self.current)
            with self.subTest(name=name), self.assertRaises(ValueError):
                self.owner()
        self.current = initial
        self.backing[self.owner.members[REPLICA_HOST].backing_path] = (uid(10), (1, 999))
        with self.assertRaisesRegex(ValueError, "backing changed"):
            self.owner()

    def test_exclusion_must_still_be_held_after_observation(self):
        def excluded():
            if self.events:
                raise RuntimeError("owner lost exclusive restore authority")
            self.events.append("exclusion")

        with self.assertRaisesRegex(RuntimeError, "lost exclusive restore authority"):
            replace(self.owner, require_exclusion=excluded)()

    def test_migration_primary_replacement_refuses_before_the_runtime_aof_write(self):
        owner = OwnerProbeInput(SCOPE, "1" * 64, "2" * 64)
        native = CoordinationNativeProbe(self.transport, owner, 14001, 14002)
        with (
            mock.patch.object(CoordinationNativeProbe, "_connected", return_value=nullcontext((None, None, None))),
            mock.patch("kind_coordination_native._read_info", side_effect=[{"run_id": "b" * 40}, {"run_id": "c" * 40}]),
            mock.patch("kind_coordination_native._request") as command,
            self.assertRaisesRegex(ValueError, "differs from the verified Game Session migration"),
        ):
            native.capture_retained_aof(EPOCH, "a" * 40)
        command.assert_not_called()

    def test_initial_account_dry_runs_are_qualified_in_order_on_one_primary_connection(self):
        owner = OwnerProbeInput(SCOPE, "1" * 64, "2" * 64)
        native = CoordinationNativeProbe(
            replace(self.transport, installed_initial_account_barrier=True), owner, 14001, 14002,
        )
        expected_run_id = self.owner.retained_aof.primary_run_id
        current = {"run_id": expected_run_id}
        changed = {"run_id": "e" * 40}
        answers = (
            b"+OK\r\n" * 6
            + b"+User gamesession_coord_app has no permissions to run the command\r\n" * 2
            + b"+User account_coord_app has no permissions to access the key\r\n"
        )
        for label, result, readbacks, admitted in (
            ("exact", answers, (current, current), True),
            ("wrong denial", answers.replace(b"User account_coord_app", b"User other"), (current, current), False),
            ("missing reply", answers[: -len(b"+User account_coord_app has no permissions to access the key\r\n")],
             (current, current), False),
            ("replacement", answers, (current, changed), False),
        ):
            with self.subTest(label=label):
                connection = mock.Mock()
                stream = BytesIO(result)
                with (
                    mock.patch.object(CoordinationNativeProbe, "_connected",
                                      return_value=nullcontext((connection, stream, "cert"))) as connect,
                    mock.patch("kind_coordination_native._read_info", side_effect=readbacks) as info,
                ):
                    if admitted:
                        native.verify_installed_initial_account_access(
                            self.owner.retained_aof, "g1-" + "1" * 32, uid(51), uid(52),
                        )
                    else:
                        with self.assertRaises(ValueError):
                            native.verify_installed_initial_account_access(
                                self.owner.retained_aof, "g1-" + "1" * 32, uid(51), uid(52),
                            )
                connect.assert_called_once_with(PRIMARY_HOST)
                connection.sendall.assert_called_once()
                frames = connection.sendall.call_args.args[0]
                key = f"session:game:account-admission:{{g1-{'1' * 32}}}:{uid(51)}:{uid(52)}"
                principal = "gamesession_coord_app"
                expected = (
                    (principal, "TYPE", key),
                    (principal, "PTTL", key),
                    (principal, "HLEN", key),
                    (principal, "HGETALL", key),
                    (principal, "HSET", key, "schema", "probe"),
                    (principal, "EVALSHA", "0" * 40, "1", key),
                    (principal, "DEL", key),
                    (principal, "HSET", key + ":other-purpose", "schema", "probe"),
                    ("account_coord_app", "HGETALL", key),
                )
                expected_frames = bytearray()
                for arguments in expected:
                    command = ("ACL", "DRYRUN", *arguments)
                    expected_frames.extend(f"*{len(command)}\r\n".encode("ascii"))
                    for argument in command:
                        raw = argument.encode("ascii")
                        expected_frames.extend(f"${len(raw)}\r\n".encode("ascii") + raw + b"\r\n")
                self.assertEqual(frames, bytes(expected_frames))
                self.assertEqual(info.call_count, 2 if label in ("exact", "replacement") else 1)
                self.assertTrue(all(call.args == (connection, stream) for call in info.call_args_list))

    def test_installed_owner_requires_both_live_configurations(self):
        installed = replace(
            self.owner,
            transport=replace(self.transport, installed_issuer_bootstrap=True),
        )
        expected = expected_installed_configuration()
        self.current = replace(
            self.current,
            native=replace(self.current.native, primary_configuration=expected, replica_configuration=expected),
        )
        self.assertEqual(PROTECTION, installed())
        changed = tuple((key, "everysec" if key == "appendfsync" else value) for key, value in expected)
        self.current = replace(self.current, native=replace(self.current.native, replica_configuration=changed))
        with self.assertRaisesRegex(ValueError, "settings differ"):
            installed()

    def test_native_config_read_accepts_only_the_requested_complete_key_set(self):
        class Wire:
            def sendall(self, data):
                self.request = data

        def response(pairs):
            fields = [item.encode("ascii") for pair in pairs for item in pair]
            return BytesIO(
                f"*{len(fields)}\r\n".encode("ascii")
                + b"".join(f"${len(item)}\r\n".encode("ascii") + item + b"\r\n" for item in fields)
            )

        expected = expected_installed_configuration()
        socket = Wire()
        self.assertEqual(_read_configuration(socket, response(reversed(expected))), expected)
        self.assertIn(b"CONFIG\r\n", socket.request)
        with self.assertRaisesRegex(ValueError, "observation unavailable"):
            _read_configuration(socket, response((*expected[:-1], expected[0])))


if __name__ == "__main__":
    unittest.main()
