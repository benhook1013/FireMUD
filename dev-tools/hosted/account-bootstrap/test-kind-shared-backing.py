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


    def test_installed_actor_grant_uses_current_targets_and_exclusive_exact_mode(self):
        import hashlib
        import json
        import os
        import stat
        import sys
        from pathlib import Path
        from tempfile import TemporaryDirectory
        from types import SimpleNamespace
        from unittest.mock import patch
        from uuid import UUID, uuid5

        with patch.object(sys, "path", [str(Path(__file__).with_name("installed-smoke")), *sys.path]):
            import kind_entity_actor_cleanup as cleanup
            import kind_installed_actor_assignment as actor

        operation = "11111111-1111-4111-8111-111111111111"
        account = "22222222-2222-4222-8222-222222222222"
        target = {
            "canonicalTenantUuid": "33333333-3333-4333-8333-333333333333",
            "realmUuid": "44444444-4444-4444-8444-444444444444",
            "worldSlug": "demo", "realmSlug": "production",
            "gameInstanceId": "55555555-5555-4555-8555-555555555555",
            "catalogRevision": 1,
            "canonicalVersionUuid": "66666666-6666-4666-8666-666666666666",
            "frozenPolicyDigest": "a" * 64,
            "playableStateNamespaceUuid": "77777777-7777-4777-8777-777777777777",
            "playableStateScope": "PLAYABLE_STATE_SCOPE_SHARED",
            "fixturePolicySeal": {"operationUuid": operation, "evidenceDigest": "sha256:" + "b" * 64},
        }
        with TemporaryDirectory() as directory:
            root = Path(directory)
            (root / "actor-owner").mkdir(mode=0o700)
            (root / "keys").mkdir(mode=0o700)
            (root / "keys/ca.crt").write_text("synthetic CA")
            scope = SimpleNamespace(root=root, name="synthetic-kind", node_uid="node", namespace_uid="namespace")
            original = {
                "schema": "firemud.run-owned-initial-admission-fixture.v1",
                "operationId": operation, "runId": scope.name, "composeProjectName": scope.name,
            }
            (root / "capability.json").write_text(json.dumps(original))
            destination = root / "actor-owner/capability.json"
            self.assertFalse(destination.exists())
            previous_umask = os.umask(0o077)
            def retain_intent(path, record):
                if not path.exists():
                    self.assertFalse(destination.exists())
                    path.write_text(json.dumps(record))
                else:
                    self.assertEqual(json.loads(path.read_bytes()), record)
            try:
                with (patch.object(cleanup, "_identity", return_value={"postgres": {}, "sql": {}}),
                      patch.object(actor, "_read_owner", side_effect=[target, account] * 3) as owner_read,
                      patch.object(actor.ssl, "PEM_cert_to_DER_cert", return_value=b"synthetic DER")):
                    grant = actor.authorize_installed_fixture_actor(scope, lambda seconds: seconds, publish_intent=retain_intent)
                    actual = destination.read_bytes()
                    self.assertEqual(json.loads((root / "entity-actor-state-intent.json").read_bytes())["grant"], grant)
                    self.assertEqual(json.loads(actual), grant)
                    self.assertEqual(grant["schema"], "firemud.run-owned-preseeded-actor-assignment.v4")
                    self.assertEqual(grant["action"], "INSTALLED_FIXTURE_PRESEEDED_ACTOR_ASSIGNMENT")
                    self.assertEqual(grant["expectedTarget"], target)
                    self.assertEqual(grant["canonicalAccountUuid"], account)
                    self.assertEqual(grant["runId"], scope.name)
                    self.assertEqual(grant["assignmentUuid"],
                                     str(uuid5(UUID(operation), f"firemud:installed-preseeded-actor:{account}")))
                    self.assertEqual(grant["entityServerTrustRootSha256"], hashlib.sha256(b"synthetic DER").hexdigest())
                    self.assertEqual(stat.S_IMODE(destination.stat().st_mode), 0o444)
                    self.assertEqual(owner_read.call_args_list[0].args[1], "game_session_service")
                    self.assertEqual(owner_read.call_args_list[1].args[1], "account_service")
                    self.assertEqual(owner_read.call_args_list[0].kwargs["operation"], operation)
                    self.assertEqual(json.loads((root / "capability.json").read_bytes()), original)
                    with self.assertRaises(FileExistsError):
                        actor.authorize_installed_fixture_actor(scope, lambda seconds: seconds, publish_intent=retain_intent)
                    self.assertEqual(destination.read_bytes(), actual)
                    destination.unlink()
                    unrelated = root / "unrelated"
                    unrelated.write_bytes(b"keep")
                    destination.symlink_to(unrelated)
                    with self.assertRaises(FileExistsError):
                        actor.authorize_installed_fixture_actor(scope, lambda seconds: seconds, publish_intent=retain_intent)
                    self.assertTrue(destination.is_symlink())
                    self.assertEqual(unrelated.read_bytes(), b"keep")
            finally:
                os.umask(previous_umask)


if __name__ == "__main__":
    unittest.main()
