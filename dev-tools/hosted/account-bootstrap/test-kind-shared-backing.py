import os
import sys
import unittest
from pathlib import Path
from unittest.mock import Mock, call, patch

from kind_shared_backing import ACTOR_CAPABILITY_CLAIM, ENTITY_WRITER_CLAIM, declarations, verify
from kind_world_socket_backing import world_socket_backing


class SharedBackingTest(unittest.TestCase):
    def setUp(self):
        pairs = declarations("fixture-one", "kind-node")
        self.pvs, self.claims = map(list, zip(*pairs))
        for n, (pv, claim) in enumerate(pairs):
            pv["metadata"]["uid"] = f"pv-{n}"
            claim["metadata"]["uid"] = f"claim-{n}"
            pv["spec"]["claimRef"]["uid"] = claim["metadata"]["uid"]
            for entry in (pv, claim):
                entry["status"] = {"phase": "Bound"}

    def proof(self, reader=lambda path: ("node-1", path)):
        return verify("fixture-one", "kind-node", "node-1", self.pvs, self.claims, reader)

    def test_exact_distinct_prebound_claims(self):
        self.assertEqual(len(self.proof()), 3)

    def test_disposable_actor_capability_and_writer_have_distinct_backing(self):
        claims = {
            pvc["metadata"]["name"]: pv["spec"]["local"]["path"]
            for pv, pvc in declarations("dev", "kind-node", actor_assignment=True)
        }
        self.assertEqual(claims[ACTOR_CAPABILITY_CLAIM], "/var/lib/firemud-fixture/dev/fixture-actor-owner")
        self.assertEqual(claims[ENTITY_WRITER_CLAIM], "/var/lib/firemud-fixture/dev/fixture-entity-writer")
        with self.assertRaisesRegex(ValueError, "exact disposable dev namespace"):
            declarations("fixture-one", "kind-node", actor_assignment=True)

    def test_installed_actor_claims_use_only_exact_readonly_binds_and_bound_roster(self):
        with patch.object(sys, "path", [str(Path(__file__).with_name("installed-smoke")), *sys.path]):
            import kind_native_backing as native
        from kind_world_socket_backing import CLAIM_NAME

        base = {CLAIM_NAME, "authored-world-source", "pre-v1-jwt-secret",
                "runtime-catalog-output", "initial-login-coordination-hold"}
        actor_paths = {
            ACTOR_CAPABILITY_CLAIM: "actor-owner",
            ENTITY_WRITER_CLAIM: "actor-writer",
        }
        for enabled in (False, True):
            with self.subTest(enabled=enabled):
                scope = Mock(node="kind-node", artifacts=Path("/synthetic/run"), dock=["docker"])
                def create(objects, _manifest):
                    return {(o["kind"], o["metadata"]["name"]): "uid" for o in objects}
                scope.create.side_effect = create
                def bound(pairs, created, *, actor_claims_enabled=enabled):
                    names = {pvc["metadata"]["name"] for _, pvc in pairs}
                    self.assertEqual(names, base | (set(actor_paths) if actor_claims_enabled else set()))
                    self.assertEqual(len(created), 2 * len(names))
                    return {name: {"claimUid": name} for name in names}
                scope.bound.side_effect = bound
                scope.receipt.side_effect = lambda _name, body: body
                with (patch.dict(os.environ, {"FIREMUD_SMOKE_INSTALLED_ACTOR_ASSIGNMENT": str(enabled).lower()}),
                      patch.object(native.os, "geteuid", return_value=1000),
                      patch.object(native, "run")):
                    result = native.install_world_backing(
                        scope, world_hold=scope.artifacts / "world-hold",
                        coordination_hold=scope.artifacts / "coordination-hold",
                    )
                for claim, host in actor_paths.items():
                    node_path = f"/var/lib/firemud-fixture/dev/{claim}"
                    witness = call(scope.artifacts / host, node_path, 1000, readonly=True)
                    self.assertEqual(witness in scope.observe_bind.call_args_list, enabled)
                    self.assertFalse(any(c.args[0] == node_path for c in scope.new_directory.call_args_list))
                    self.assertEqual(claim in result["claims"], enabled)

    def test_namespace_matches_manifest_and_node_remains_separately_validated(self):
        for namespace in ("a", "1-fixture", "n" * 63):
            with self.subTest(namespace=namespace):
                for pv, claim in declarations(namespace, "kind-node"):
                    self.assertEqual(pv["spec"]["claimRef"]["namespace"], namespace)
                    self.assertEqual(claim["metadata"]["namespace"], namespace)
        for namespace, node in (("long/escape", "kind-node"), ("a", "node/escape"), ("a", "x" * 64), ("n" * 64, "kind-node")):
            with self.subTest(namespace=namespace, node=node), self.assertRaises(ValueError):
                declarations(namespace, node)

    def test_shared_and_world_backing_use_the_same_exact_node_label(self):
        for node in ("a", "kind-node", "play-" + "n" * 30 + "-control-plane", "n" * 63):
            with self.subTest(node=node):
                shared_pv, _ = declarations("fixture-one", node)[0]
                world_pv, _ = world_socket_backing("fixture-one", node, enabled=True)
                self.assertEqual(shared_pv["spec"]["nodeAffinity"], world_pv["spec"]["nodeAffinity"])
                self.assertEqual(shared_pv["spec"]["local"]["path"], "/var/lib/firemud-fixture/fixture-one/authored-world-source")
        for node in ("n" * 64, "mixed.Name", "-not-a-label", "a/b", "line\n"):
            with self.subTest(node=node):
                with self.assertRaises(ValueError):
                    declarations("fixture-one", node)
                with self.assertRaises(ValueError):
                    world_socket_backing("fixture-one", node, enabled=True)

    def test_refuses_unowned_or_shared_directory(self):
        for reader in (lambda path: ("other", path), lambda path: ("node-1", "same")):
            with self.assertRaises(ValueError):
                self.proof(reader)

    def test_refuses_different_claim_or_location(self):
        self.pvs[0]["spec"]["claimRef"]["uid"] = self.claims[1]["metadata"]["uid"]
        with self.assertRaises(ValueError):
            self.proof()
        self.pvs[0]["spec"]["claimRef"]["uid"] = self.claims[0]["metadata"]["uid"]
        self.pvs[0]["spec"]["local"]["path"] = "/unowned"
        with self.assertRaises(ValueError):
            self.proof()


if __name__ == "__main__":
    unittest.main()
