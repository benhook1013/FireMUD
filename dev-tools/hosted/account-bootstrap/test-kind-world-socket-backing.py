"""Offline World socket manifest, readback and private-descriptor tests."""

import os
import tempfile
import unittest
from copy import deepcopy
from dataclasses import replace
from pathlib import Path
from uuid import UUID

from kind_installation_hold import private_hold_socket
from kind_world_socket_backing import (
    CLAIM_NAME,
    NODE_SOCKET_DIR,
    SOCKET_NAME,
    WORLD_NAME,
    WORLD_SOCKET_DIR,
    WORLD_SOCKET_PATH,
    OwnerSocketWitness,
    read_private_owner_socket,
    verify_world_socket_backing,
    with_world_socket_backing,
    world_socket_backing,
)


def uid(n):
    return str(UUID(int=n))


class WorldSocketManifestTest(unittest.TestCase):
    def setUp(self):
        self.namespace, self.node = "world-fixture", "world-fixture-control-plane"
        self.pins = {
            key: uid(i)
            for i, key in enumerate(("namespaceUid", "nodeUid", "pvUid", "claimUid", "worldUid"), 1)
        }
        self.pod = {
            "apiVersion": "v1",
            "kind": "Pod",
            "metadata": {"name": WORLD_NAME, "namespace": self.namespace, "uid": self.pins["worldUid"]},
            "spec": {
                "nodeName": self.node,
                "restartPolicy": "Never",
                "automountServiceAccountToken": False,
                "containers": [{"name": WORLD_NAME, "securityContext": {"runAsUser": 10001}}],
            },
        }
        self.namespace_read = {
            "apiVersion": "v1", "kind": "Namespace",
            "metadata": {"name": self.namespace, "uid": self.pins["namespaceUid"]},
            "status": {"phase": "Active"},
        }
        self.node_read = {
            "apiVersion": "v1", "kind": "Node",
            "metadata": {
                "name": self.node, "uid": self.pins["nodeUid"],
                "labels": {"kubernetes.io/hostname": self.node},
            },
        }
        self.pv, self.claim = world_socket_backing(self.namespace, self.node, enabled=True)
        self.pv["metadata"]["uid"] = self.pins["pvUid"]
        self.claim["metadata"]["uid"] = self.pins["claimUid"]
        self.pv["spec"]["claimRef"]["uid"] = self.pins["claimUid"]
        self.pv["status"] = self.claim["status"] = {"phase": "Bound"}
        self.mounted = with_world_socket_backing(self.pod, self.namespace, enabled=True)
        self.witness = OwnerSocketWitness(self.pins["nodeUid"], (1, 20), (1, 21), 10001, 0o700, 0o600, 10001)
        self.calls = []

    def _verify(self, witness=None):
        def read_held_socket(*args):
            self.calls.append(args)
            return witness or self.witness

        return verify_world_socket_backing(
            namespace=self.namespace, node=self.node, pins=self.pins, namespace_read=self.namespace_read,
            node_read=self.node_read, pv_read=self.pv, claim_read=self.claim,
            world_pod=self.mounted, retained_witness=self.witness, read_held_socket=read_held_socket,
        )

    def test_long_names_retain_exact_manifest_identity(self):
        for length in (40, 63):
            with self.subTest(length=length):
                namespace = "w" * length
                pv, claim = world_socket_backing(namespace, "fixture-node", enabled=True)
                expected = f"{namespace}-{CLAIM_NAME}"
                self.assertEqual(expected, pv["metadata"]["name"])
                self.assertEqual(expected, claim["spec"]["volumeName"])
                self.assertEqual(namespace, pv["spec"]["claimRef"]["namespace"])
                self.assertEqual(namespace, claim["metadata"]["namespace"])

    def test_namespace_and_node_remain_single_dns_labels(self):
        for namespace, node in (
            ("w" * 64, "fixture-node"),
            ("world.example", "fixture-node"),
            ("world", "fixture.node"),
            ("world", "n" * 64),
        ):
            with (
                self.subTest(namespace=namespace, node=node),
                self.assertRaisesRegex(ValueError, "exact fixture namespace and node required"),
            ):
                world_socket_backing(namespace, node, enabled=True)

    def test_default_off_and_exact_opt_in_static_mount(self):
        self.assertEqual(world_socket_backing(self.namespace, self.node), ())
        self.assertEqual(with_world_socket_backing(self.pod, self.namespace), self.pod)
        self.assertNotIn("volumes", self.pod["spec"])
        self.assertEqual(self.pv["spec"]["local"], {"path": NODE_SOCKET_DIR})
        self.assertEqual(self.claim["spec"]["volumeName"], self.pv["metadata"]["name"])
        self.assertEqual(
            self.mounted["spec"]["volumes"],
            [{"name": CLAIM_NAME, "persistentVolumeClaim": {"claimName": CLAIM_NAME, "readOnly": True}}],
        )
        self.assertEqual(
            self.mounted["spec"]["containers"][0]["volumeMounts"],
            [{"name": CLAIM_NAME, "mountPath": WORLD_SOCKET_DIR, "readOnly": True}],
        )
        accepted = self._verify()
        self.assertEqual(accepted["socketPath"], WORLD_SOCKET_PATH)
        self.assertEqual(accepted["socketIdentity"], self.witness.socket_identity)
        self.assertEqual(self.calls, [(self.pins["nodeUid"], NODE_SOCKET_DIR, SOCKET_NAME)])

    def test_wrong_claim_namespace_and_local_path_are_refused_before_owner_read(self):
        self.pv["spec"]["claimRef"]["namespace"] = "other-fixture"
        with self.assertRaisesRegex(ValueError, "static Local PV claim"):
            self._verify()
        self.pv["spec"]["claimRef"]["namespace"] = self.namespace
        self.pv["spec"]["local"]["path"] = NODE_SOCKET_DIR + "/elsewhere"
        with self.assertRaisesRegex(ValueError, "static Local PV claim"):
            self._verify()
        self.assertEqual(self.calls, [])

    def test_cannot_alias_claim_or_expose_another_mount(self):
        self.mounted["spec"]["volumes"].append({
            "name": "alias", "persistentVolumeClaim": {"claimName": CLAIM_NAME, "readOnly": True},
        })
        with self.assertRaisesRegex(ValueError, "alternate alias"):
            self._verify()
        self.mounted["spec"]["volumes"].pop()
        self.mounted["spec"]["containers"][0]["volumeMounts"][0]["readOnly"] = False
        with self.assertRaisesRegex(ValueError, "read-only mount"):
            self._verify()

    def test_runtime_mount_alias_is_compared_without_rewriting(self):
        mount = {"name": "unrelated", "mountPath": "/var/run/fixture-cache"}
        self.pod["spec"]["containers"][0]["volumeMounts"] = [mount]
        candidate = with_world_socket_backing(self.pod, self.namespace, enabled=True)
        self.assertIn(mount, candidate["spec"]["containers"][0]["volumeMounts"])
        self.assertEqual(mount["mountPath"], "/var/run/fixture-cache")

        mount["mountPath"] = "/var/run"
        with self.assertRaisesRegex(ValueError, "no alternate alias"):
            with_world_socket_backing(self.pod, self.namespace, enabled=True)

    def test_other_mounts_require_an_absolute_canonical_posix_path(self):
        self.pod["spec"]["volumes"] = [{"name": "unrelated", "emptyDir": {}}]
        (container,) = self.pod["spec"]["containers"]
        mount = {"name": "unrelated", "mountPath": "/var/lib/fixture-cache"}
        container["volumeMounts"] = [mount]
        self.mounted = with_world_socket_backing(self.pod, self.namespace, enabled=True)
        self._verify()
        for path in ("var/lib/fixture-cache", "/var//lib/fixture-cache", "/var/lib/./fixture-cache"):
            with self.subTest(path=path):
                mount["mountPath"] = path
                self.mounted["spec"]["containers"][0]["volumeMounts"][0]["mountPath"] = path
                with self.assertRaisesRegex(ValueError, "alternate alias"):
                    with_world_socket_backing(self.pod, self.namespace, enabled=True)
                with self.assertRaisesRegex(ValueError, "alternate alias"):
                    self._verify()

    def test_refuses_wrong_socket_mode_uid_or_replaced_inode(self):
        with self.assertRaisesRegex(ValueError, "private socket"):
            self._verify(replace(self.witness, socket_mode=0o660))
        with self.assertRaisesRegex(ValueError, "private socket"):
            self._verify(replace(self.witness, world_effective_uid=0))
        with self.assertRaisesRegex(ValueError, "socket identity changed"):
            self._verify(replace(self.witness, socket_identity=(1, 22)))

    def test_refuses_changed_hostname_label_before_socket_readback(self):
        self._verify()
        self.calls.clear()
        # The same Node name and UID do not imply its PV-affinity label is unchanged.
        self.node_read["metadata"]["labels"]["kubernetes.io/hostname"] = "different-host"
        with self.assertRaisesRegex(ValueError, "held node affinity identity differs"):
            self._verify()
        self.assertEqual(self.calls, [])

    def test_refuses_wrong_node_or_pod_and_does_not_modify_credentials(self):
        same = deepcopy(self.mounted["spec"]["containers"][0]["securityContext"])
        self.mounted["spec"]["nodeName"] = "other-fixture"
        with self.assertRaisesRegex(ValueError, "held Kind node"):
            self._verify()
        self.mounted["spec"]["nodeName"] = self.node
        self.assertEqual(self.mounted["spec"]["containers"][0]["securityContext"], same)
        self.mounted["metadata"]["uid"] = uid(19)
        with self.assertRaisesRegex(ValueError, "pinned Pod"):
            self._verify()

    def test_refuses_generic_hostpath_and_non_world_mount_consumers(self):
        self.pod["spec"]["volumes"] = [{"name": "not-allowed", "hostPath": {"path": NODE_SOCKET_DIR}}]
        with self.assertRaisesRegex(ValueError, "alternate alias"):
            with_world_socket_backing(self.pod, self.namespace, enabled=True)
        self.pod["spec"]["volumes"] = []
        self.pod["spec"]["initContainers"] = [{"name": "sidecar", "volumeMounts": [{"name": CLAIM_NAME}]}]
        with self.assertRaisesRegex(ValueError, "alternate alias"):
            with_world_socket_backing(self.pod, self.namespace, enabled=True)


@unittest.skipUnless(os.name == "posix", "requires local POSIX socket and directory-FD support")
class PrivateOwnerSocketTest(unittest.TestCase):
    def test_posix_socket_readback_never_follows_a_replaced_entry(self):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory).resolve() / SOCKET_NAME
            fd = os.open(directory, os.O_RDONLY | os.O_DIRECTORY)
            try:
                with private_hold_socket(path):
                    backing, socket, owner = read_private_owner_socket(fd)
                    self.assertNotEqual(backing, socket)
                    self.assertEqual(owner, os.geteuid())
                    path.chmod(0o660)
                    with self.assertRaisesRegex(ValueError, "not private"):
                        read_private_owner_socket(fd)
                other = Path(directory) / "not-a-socket"
                other.touch()
                path.symlink_to(other)
                with self.assertRaisesRegex(ValueError, "not private"):
                    read_private_owner_socket(fd)
            finally:
                os.close(fd)


if __name__ == "__main__":
    unittest.main()