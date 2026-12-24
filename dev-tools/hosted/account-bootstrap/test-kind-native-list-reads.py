#!/usr/bin/env python3
"""Check the grouped native Kubernetes reads of the installed owners."""

import json
import sys
import unittest
from contextlib import nullcontext
from pathlib import Path
from unittest.mock import Mock, patch
from uuid import UUID


class NativeWorldListReadTest(unittest.TestCase):
    def setUp(self):
        installed_smoke = Path(__file__).with_name("installed-smoke")
        imports = patch.object(sys, "path", [str(installed_smoke), *sys.path])
        imports.start()
        self.addCleanup(imports.stop)

    @staticmethod
    def _list(version, kind, *members):
        return {"apiVersion": version, "kind": f"{kind}List", "metadata": {"resourceVersion": "12"}, "items": list(members)}

    def test_reads_fixed_scoped_paths_and_supplies_list_member_type(self):
        import kind_smoke_world_hold as world

        pod = {"metadata": {"name": "world", "namespace": "dev", "uid": "world-uid"}, "spec": {}}
        deployment = {
            "apiVersion": "apps/v1", "kind": "Deployment",
            "metadata": {"name": "game-session", "namespace": "dev", "uid": "session-uid"},
        }
        cluster_role = {"metadata": {"name": "owner", "uid": "owner-uid"}}
        api = object()
        with patch.object(world, "read_current_kind_lists", return_value=(
            self._list("v1", "Pod", pod),
            self._list("apps/v1", "Deployment", deployment),
            self._list("rbac.authorization.k8s.io/v1", "ClusterRole", cluster_role),
        )) as read:
            self.assertEqual(world._read_current_world_objects(api, "pods,deployments,clusterroles"), [
                {**pod, "kind": "Pod", "apiVersion": "v1"}, deployment,
                {**cluster_role, "kind": "ClusterRole", "apiVersion": "rbac.authorization.k8s.io/v1"},
            ])
        read.assert_called_once_with(api, (
            "/api/v1/namespaces/dev/pods",
            "/apis/apps/v1/namespaces/dev/deployments",
            "/apis/rbac.authorization.k8s.io/v1/clusterroles",
        ))
        self.assertNotIn("kind", pod)

    def test_rejects_incomplete_mistyped_aliased_and_foreign_lists(self):
        import kind_smoke_world_hold as world

        metadata = {"name": "world", "namespace": "dev", "uid": "world-uid"}
        pod = {"metadata": metadata}
        document = self._list("v1", "Pod", pod)
        cases = {
            "continue": {**document, "metadata": {"resourceVersion": "12", "continue": "another-page"}},
            "remaining items": {**document, "metadata": {"resourceVersion": "12", "remainingItemCount": 1}},
            "missing resource version": {**document, "metadata": {}},
            "wrong list type": self._list("v1", "Service", pod),
            "wrong member type": self._list("v1", "Pod", {**pod, "kind": "Service"}),
            "wrong member version": self._list("v1", "Pod", {**pod, "apiVersion": "apps/v1"}),
            "duplicate name": self._list("v1", "Pod", pod, pod),
            "wrong namespace": self._list("v1", "Pod", {"metadata": {**metadata, "namespace": "other"}}),
            "invalid UID": self._list("v1", "Pod", {"metadata": {**metadata, "uid": 123}}),
        }
        for name, document in cases.items():
            with (
                self.subTest(name=name),
                patch.object(world, "read_current_kind_lists", return_value=(document,)),
                self.assertRaises(ValueError),
            ):
                world._read_current_world_objects(object(), "pods")

    def test_group_uses_one_pinned_connection_and_refuses_a_closed_connection(self):
        import kind_live_coordination_owner as native

        paths = ("/api/v1/namespaces/dev/pods", "/api/v1/namespaces/dev/services")
        raw = object()
        tls = Mock()
        context = Mock(wrap_socket=Mock(return_value=nullcontext(tls)))
        payload = b'{"items":[]}'
        response = Mock(status=200, chunked=False, length=len(payload), read=Mock(return_value=payload))
        connection = Mock()

        def read_response():
            connection.sock = None
            return nullcontext(response)

        for close in (False, True):
            connection.reset_mock()
            connection.getresponse.side_effect = read_response if close else None
            connection.getresponse.return_value = nullcontext(response)
            with (
                self.subTest(close=close),
                patch.object(native.socket, "create_connection", return_value=nullcontext(raw)) as dial,
                patch.object(native.http.client, "HTTPSConnection", return_value=connection) as create,
            ):
                if close:
                    with self.assertRaisesRegex(RuntimeError, "connection closed"):
                        native.read_current_kind_lists((6443, context), paths)
                else:
                    self.assertEqual(native.read_current_kind_lists((6443, context), paths), ({"items": []},) * 2)
                dial.assert_called_once()
                self.assertEqual(dial.call_args.args, (("127.0.0.1", 6443),))
                create.assert_called_once_with("127.0.0.1", 6443, context=context)
                expected_paths = paths[:1] if close else paths
                self.assertEqual([call.args for call in connection.request.call_args_list], [
                    ("GET", path) for path in expected_paths
                ])
                connection.close.assert_called_once()
        context.wrap_socket.assert_called_with(raw, server_hostname="127.0.0.1", do_handshake_on_connect=False)

    def test_coordination_reads_every_exact_native_resource_in_one_group(self):
        import kind_live_coordination_owner as native

        def member(name):
            return Mock(secret_name=f"{name}-tls", claim_name=f"{name}-data",
                        claim=Mock(volume_name=f"{name}-volume"))

        api = object()
        members = (member("primary"), member("replica"))
        dev = "/api/v1/namespaces/dev"
        policies = "/apis/admissionregistration.k8s.io/v1"
        paths = (
            "/api/v1/namespaces/kube-system", dev, "/api/v1/nodes/fixture-node",
            f"{dev}/pods", "/apis/discovery.k8s.io/v1/namespaces/dev/endpointslices",
            f"{dev}/services/redis-coord", f"{policies}/validatingadmissionpolicies/fixture-fence",
            f"{policies}/validatingadmissionpolicybindings/fixture-fence",
            f"{dev}/secrets/primary-tls", f"{dev}/secrets/replica-tls",
            f"{dev}/persistentvolumeclaims/primary-data", f"{dev}/persistentvolumeclaims/replica-data",
            "/api/v1/persistentvolumes/primary-volume", "/api/v1/persistentvolumes/replica-volume",
        )
        documents = tuple({"witness": path} for path in paths)
        with patch.object(native, "read_current_kind_lists", return_value=documents) as read:
            current = native._read_coordination_resources(api, "fixture-node", members, "fixture-fence")
            read.assert_called_once_with(api, paths)
            self.assertEqual(current["anchor"], documents[0])
            self.assertEqual(current["endpoint_slices"], documents[4])
            self.assertEqual(current["fence_binding"], documents[7])
            self.assertEqual(current["secrets"], dict(zip(("primary-tls", "replica-tls"), documents[8:10], strict=True)))
            self.assertEqual(current["claims"]["replica-data"], documents[11])
            self.assertEqual(current["volumes"]["primary-volume"], documents[12])
            read.return_value = documents[:-1]
            with self.assertRaises(ValueError):
                native._read_coordination_resources(api, "fixture-node", members, "fixture-fence")

    def test_batched_scope_identity_still_checks_the_exact_node_and_namespace(self):
        import kind_native_backing as native

        scope = native.KindBacking.__new__(native.KindBacking)
        scope.cluster = "fixture-run"
        scope.node = "fixture-run-control-plane"
        scope.docker_node_id = "a" * 64
        scope.cluster_uid, scope.namespace_uid, scope.node_uid = (str(UUID(int=i)) for i in (1, 2, 3))
        docker_node = {
            "Id": scope.docker_node_id, "Name": f"/{scope.node}", "State": {"Running": True},
            "Config": {"Labels": {"io.x-k8s.kind.cluster": scope.cluster, "io.x-k8s.kind.role": "control-plane"}},
        }
        anchor = {"metadata": {"name": "kube-system", "uid": scope.cluster_uid}, "status": {"phase": "Active"}}
        namespace = {"metadata": {"name": "dev", "uid": scope.namespace_uid}, "status": {"phase": "Active"}}
        node = {"metadata": {"name": scope.node, "uid": scope.node_uid, "labels": {"kubernetes.io/hostname": scope.node}}}
        identities = Mock(return_value=(anchor, namespace, node))
        with patch.object(native, "run", return_value=json.dumps([docker_node])) as inspect:
            scope.check_scope(read_identities=identities)
            identities.assert_called_once_with()
            self.assertEqual(inspect.call_args.args[0][-3:], ["--type", "container", scope.docker_node_id])
            namespace["metadata"]["uid"] = str(UUID(int=4))
            with self.assertRaisesRegex(RuntimeError, "native Kubernetes identity changed"):
                scope.check_scope(read_identities=identities)

    def test_expired_current_deadline_refuses_before_connect(self):
        import kind_live_coordination_owner as native
        import kind_serial_hold

        def serve(_connection, *, idle_seconds):
            native.read_current_kind_lists((6443, object()), ("/api/v1/namespaces/dev/pods",))

        with (
            patch.object(kind_serial_hold.time, "monotonic", return_value=10),
            patch.object(native.socket, "create_connection") as connect,
            self.assertRaises(kind_serial_hold.TerminalHoldUnavailable),
        ):
            kind_serial_hold._serve_current(Mock(serve=serve), None, 2, 10)
        connect.assert_not_called()


if __name__ == "__main__":
    unittest.main()
