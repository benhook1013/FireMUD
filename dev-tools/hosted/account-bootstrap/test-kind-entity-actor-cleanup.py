"""Inert tests of exact fixture Entity retirement and companion proof."""
import copy
import json
import os
import re
import sys
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch
from uuid import UUID

sys.path.insert(0, str(Path(__file__).with_name("installed-smoke")))
import kind_entity_actor_cleanup as cleanup
import stage_catalog_observers as observers


def sample():
    target = {
        "canonicalTenantUuid": "tenant", "realmUuid": "realm", "worldSlug": "demo",
        "realmSlug": "production", "gameInstanceId": "instance", "catalogRevision": 1,
        "canonicalVersionUuid": "version", "frozenPolicyDigest": "digest",
        "playableStateNamespaceUuid": "namespace", "playableStateScope": "PLAYABLE_STATE_SCOPE_SHARED",
        "fixturePolicySeal": {"operationUuid": "operation", "evidenceDigest": "seal"},
    }
    grant = {"assignmentUuid": "assignment", "canonicalAccountUuid": "account",
             "expectedTarget": target, "intentDigest": "intent"}
    a = {"assignment_uuid": "assignment", "account_uuid": "account", "tenant_uuid": "tenant",
         "realm_uuid": "realm", "world_slug": "demo", "realm_slug": "production",
         "game_instance_id": "instance", "catalog_revision": 1, "canonical_version_uuid": "version",
         "frozen_policy_digest": "digest", "playable_state_namespace_id": "namespace",
         "playable_state_scope": "PLAYABLE_STATE_SCOPE_SHARED", "intent_digest": "intent",
         "status": "ASSIGNED", "publication_evidence_format": "RUN_OWNED_FIXTURE",
         "character_uuid": "character", "fixture_owner_proof_digest": "sha256:" + "a" * 64}
    source = {"fixturePolicySealOperationId": "operation", "fixturePolicySealEvidenceDigest": "seal",
              "requestUuid": "assignment", "canonicalAccountUuid": "account", "canonicalTenantUuid": "tenant",
              "canonicalGameInstanceUuid": "instance", "playableStateNamespaceUuid": "namespace"}
    a["fixture_source_bytes"] = r"\x" + json.dumps(source).encode().hex()
    projection = {key: a[key] for key in ("assignment_uuid", "tenant_uuid", "playable_state_namespace_id",
                                           "game_instance_id", "character_uuid", "intent_digest",
                                           "fixture_owner_proof_digest")}
    projection["projection_state"] = "CURRENT"
    character = {key: a[key] for key in ("character_uuid", "account_uuid", "tenant_uuid",
                                        "playable_state_namespace_id", "playable_state_scope")}
    namespace = {key: a[key] for key in ("tenant_uuid", "playable_state_namespace_id", "playable_state_scope")}
    return grant, {"assignment": [a], "projection": [projection], "character": [character],
                   "tenant": [{"canonical_tenant_uuid": "tenant"}], "namespace": [namespace]}


class Retirement(unittest.TestCase):
    def test_authorized_join_and_failed_join_are_distinct(self):
        grant, rows = sample()
        self.assertEqual(cleanup.validate_rows(grant, rows), "RETAINED_FENCED_ACTOR")
        self.assertEqual(cleanup.validate_rows(grant, {key: [] for key in rows}), "ABSENT")

    def test_unexpected_rows_and_wrong_companions_refuse(self):
        grant, rows = sample()
        for key in rows:
            with self.subTest(key=key):
                extra = copy.deepcopy(rows)
                extra[key].append(extra[key][0])
                with self.assertRaises(RuntimeError):
                    cleanup.validate_rows(grant, extra)
        rows["projection"][0]["intent_digest"] = "other"
        with self.assertRaises(RuntimeError):
            cleanup.validate_rows(grant, rows)

    def test_never_authorized_and_authorized_pending_disposal_are_distinct(self):
        import run_installed_smoke as runner
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp).resolve()
            cluster = "firemud-play-01234567"
            scope = {"cluster": cluster, "directory": str(root), "node": cluster + "-control-plane",
                     "containerId": "f" * 64, "nodeUid": str(UUID(int=1)), "namespaceUid": str(UUID(int=2))}
            opened = {"fixture": cluster, "artifactDigest": "sha256:" + "d" * 64,
                      "operation": str(UUID(int=3)), "outcome": "committed"}
            terminal = {**opened, "operation": str(UUID(int=4)), "outcome": "terminated",
                        "placementCleanupRequired": False}
            for name, record in (("scope.json", scope), ("first-open-terminal-receipt.json", opened),
                                 ("first-open-termination-receipt.json", terminal)):
                runner.publish_cleanup_record(root / name, record)
            self.assertNotIn("entity", runner.cleanup_owner(root))
            grant, _ = sample()
            grant["expectedTarget"]["fixturePolicySeal"]["operationUuid"] = opened["operation"]
            intent = {"schema": "firemud.installed-fixture-entity-state/v1", "fixture": cluster,
                      "nodeUid": scope["nodeUid"], "namespaceUid": scope["namespaceUid"], "grant": grant}
            runner.publish_cleanup_record(root / "entity-actor-state-intent.json", intent)
            with self.assertRaises(runner.PlacementCleanupPending):
                runner.cleanup_owner(root)
            proof = {"intent": intent, "disposition": "ABSENT", "publicSchemaUsageViaPublic": False, "rowDigest": "sha256:" + "a" * 64}
            runner.publish_cleanup_record(root / "entity-actor-cleanup-proof.json", proof)
            owner = runner.cleanup_owner(root)
            self.assertEqual(owner["entity"], proof)
            # The only cleanup receipt is emitted after independent physical disposal in complete_cleanup.
            self.assertFalse((root / "smoke-cleanup-receipt.json").exists())

    def test_resume_pending_entity_proof_requires_exact_original_owner(self):
        import kind_smoke_scope as smoke_scope
        import run_installed_smoke as runner

        for stage in (
            "pending", "proof-retained", "changed-owner", "missing-owner",
            "insecure-kubeconfig", "symlink-kubeconfig", "missing-placement",
        ):
            with self.subTest(stage=stage), tempfile.TemporaryDirectory() as temp:
                root = Path(temp).resolve()
                cluster = "firemud-play-01234567"
                scope = {
                    "cluster": cluster, "directory": str(root), "node": cluster + "-control-plane",
                    "containerId": "f" * 64, "nodeUid": str(UUID(int=1)), "namespaceUid": str(UUID(int=2)),
                }
                opened = {
                    "fixture": cluster, "artifactDigest": "sha256:" + "d" * 64,
                    "operation": str(UUID(int=3)), "outcome": "committed",
                }
                terminated = {
                    **opened, "operation": str(UUID(int=4)), "outcome": "terminated",
                    "placementCleanupRequired": True,
                }
                placed = {key: terminated[key] for key in ("operation", "artifactDigest", "fixture")}
                placed["outcome"] = "verified"
                grant, _ = sample()
                grant["expectedTarget"]["fixturePolicySeal"]["operationUuid"] = opened["operation"]
                identity = {
                    "postgres": {"pod": "retained-pod", "container": "retained-container"},
                    "sql": {"role": 11, "database": 22, "system": "33"},
                }
                intent = {
                    "schema": "firemud.installed-fixture-entity-state/v1", "fixture": cluster,
                    "nodeUid": scope["nodeUid"], "namespaceUid": scope["namespaceUid"], "grant": grant,
                    "owner": identity,
                }
                if stage == "missing-owner":
                    intent.pop("owner")
                proof = {
                    "intent": intent, "disposition": "ABSENT", "publicSchemaUsageViaPublic": False,
                    "rowDigest": "sha256:" + "a" * 64,
                }
                for name, record in (
                    ("scope.json", scope), ("first-open-terminal-receipt.json", opened),
                    ("first-open-termination-receipt.json", terminated),
                    ("first-open-placement-cleanup-receipt.json", placed),
                    ("entity-actor-state-intent.json", intent),
                ):
                    runner.publish_cleanup_record(root / name, record)
                if stage == "missing-placement":
                    (root / "first-open-placement-cleanup-receipt.json").unlink()
                kubeconfig = root / "kubeconfig"
                kubeconfig.write_text("inert original config")
                kubeconfig.chmod(0o644 if stage == "insecure-kubeconfig" else 0o600)
                if stage == "symlink-kubeconfig":
                    target = root / "other-config"
                    kubeconfig.rename(target)
                    kubeconfig.symlink_to(target)
                if stage == "proof-retained":
                    runner.publish_cleanup_record(root / "entity-actor-cleanup-proof.json", proof)
                volume = {"Name": "inert"}

                def capture(expected, root=root, scope=scope, proof=proof, volume=volume):
                    self.assertEqual(expected, scope)
                    self.assertEqual(runner.read_cleanup_record(root / "entity-actor-cleanup-proof.json"), proof)
                    return volume

                def dispose(expected, pin, root=root, scope=scope, volume=volume):
                    self.assertEqual((expected, pin), (scope, volume))
                    self.assertEqual(runner.read_cleanup_record(root / "smoke-cleanup-intent.json")["volume"], volume)

                observed = {**identity, "sql": {**identity["sql"], "role": 99}} if stage == "changed-owner" else identity
                with (
                    patch.object(cleanup, "_identity", return_value=observed) as read_identity,
                    patch.object(cleanup, "fence_entity", return_value=proof) as fence,
                    patch.object(smoke_scope, "capture_cleanup_volume", side_effect=capture) as pin,
                    patch.object(smoke_scope, "delete_completed_smoke_scope", side_effect=dispose) as delete,
                    patch.object(smoke_scope, "verify_smoke_scope_disposed") as verify,
                ):
                    if stage == "pending":
                        failure = RuntimeError("retained writer still unavailable")
                        fence.side_effect = failure
                        with self.assertRaises(runner.PlacementCleanupPending) as pending:
                            runner.complete_cleanup(root)
                        self.assertIs(pending.exception.__cause__, failure)
                        pin.assert_not_called()
                        delete.assert_not_called()
                        fence.side_effect = None
                    if stage not in {"pending", "proof-retained"}:
                        with self.assertRaises(runner.PlacementCleanupPending):
                            runner.complete_cleanup(root)
                        if stage != "changed-owner":
                            read_identity.assert_not_called()
                        fence.assert_not_called()
                        pin.assert_not_called()
                        delete.assert_not_called()
                        verify.assert_not_called()
                        continue
                    runner.complete_cleanup(root)
                    live = read_identity.call_args.args[0]
                    self.assertEqual(live.kubectl("get", "pod", "postgres"), (
                        "kubectl", "--kubeconfig", str(kubeconfig), "--context", "kind-" + cluster,
                        "--namespace", "dev", "get", "pod", "postgres",
                    ))
                    self.assertEqual(live.container_id, scope["containerId"])
                    self.assertEqual(live.node_uid, scope["nodeUid"])
                    self.assertEqual(live.namespace_uid, scope["namespaceUid"])
                    self.assertEqual(fence.call_count, 2 if stage == "pending" else 0)
                    pin.assert_called_once_with(scope)
                    delete.assert_called_once_with(scope, volume)
                    verify.assert_called_once_with(scope, volume)
                    self.assertTrue(runner.read_cleanup_record(root / "smoke-cleanup-receipt.json")["disposed"])

    def terminated_fixture(self, root):
        import run_installed_smoke as runner

        cluster = "firemud-play-01234567"
        scope = {"cluster": cluster, "directory": str(root), "node": cluster + "-control-plane",
                 "containerId": "f" * 64, "nodeUid": str(UUID(int=1)), "namespaceUid": str(UUID(int=2))}
        opened = {"fixture": cluster, "artifactDigest": "sha256:" + "d" * 64,
                  "operation": str(UUID(int=3)), "outcome": "committed"}
        terminated = {**opened, "operation": str(UUID(int=4)), "outcome": "terminated",
                      "placementCleanupRequired": False}
        grant, _ = sample()
        grant["expectedTarget"]["fixturePolicySeal"]["operationUuid"] = opened["operation"]
        intent = {"schema": "firemud.installed-fixture-entity-state/v1", "fixture": cluster,
                  "nodeUid": scope["nodeUid"], "namespaceUid": scope["namespaceUid"], "grant": grant,
                  "owner": {"postgres": {"pod": "pod-uid", "container": "containerd://original"},
                            "sql": {"role": 11, "database": 22, "system": "33"}}}
        for name, record in (("scope.json", scope), ("first-open-terminal-receipt.json", opened),
                             ("first-open-termination-receipt.json", terminated),
                             (runner.WORLD_TERMINATION_DISPATCH, {
                                 "operation": terminated["operation"], "firstOpen": opened["operation"],
                                 "fixture": cluster}),
                             ("entity-actor-state-intent.json", intent)):
            runner.publish_cleanup_record(root / name, record)
        (root / "kubeconfig").write_text("inert original config")
        (root / "kubeconfig").chmod(0o600)
        return scope, intent

    def test_only_the_exact_exited_postgres_allows_unverified_disposal(self):
        import kind_smoke_abandon as abandon
        import kind_smoke_scope as smoke_scope
        import run_installed_smoke as runner

        exited = {"terminated": {"exitCode": 137}}
        for case, uid, container, restarts, state, allowed in (
            ("exited", "pod-uid", "containerd://original", 0, exited, True),
            ("running", "pod-uid", "containerd://original", 0, {"running": {}}, False),
            ("restarted", "pod-uid", "containerd://original", 1, exited, False),
            ("other-container", "pod-uid", "containerd://other", 0, exited, False),
            ("other-pod", "other-uid", "containerd://original", 0, exited, False),
        ):
            for live in (False, True):
                with self.subTest(case=case, live=live), tempfile.TemporaryDirectory() as temp:
                    root = Path(temp).resolve()
                    scope, intent = self.terminated_fixture(root)
                    objects = {
                        "namespace": {"metadata": {"uid": scope["namespaceUid"]}},
                        "node": {"metadata": {"uid": scope["nodeUid"]}},
                        "pod": {"metadata": {"uid": uid}, "spec": {"nodeName": scope["node"]},
                                "status": {"phase": "Failed", "containerStatuses": [
                                    {"containerID": container, "restartCount": restarts, "state": state}]}},
                    }

                    def native(command, *_args, objects=objects, **_options):
                        return json.dumps(objects[command[command.index("get") + 1]])

                    live_scope = SimpleNamespace(
                        root=root, name=scope["cluster"], node=scope["node"], container_id=scope["containerId"],
                        node_uid=scope["nodeUid"], namespace_uid=scope["namespaceUid"],
                    ) if live else None
                    volume = {"Name": "inert"}
                    with (
                        patch.object(cleanup, "run", side_effect=native),
                        patch.object(cleanup, "fence_entity", side_effect=RuntimeError("process lost")),
                        patch.object(smoke_scope, "_cleanup_node", return_value={}),
                        patch.object(smoke_scope, "capture_cleanup_volume", return_value=volume) as pin,
                        patch.object(smoke_scope, "delete_completed_smoke_scope") as delete,
                        patch.object(smoke_scope, "verify_smoke_scope_disposed"),
                        patch.dict(os.environ, {"CI": "", "GITHUB_ACTIONS": ""}),
                        patch.object(abandon, "retain_evidence",
                                     side_effect=RuntimeError("could not save")) as retain,
                    ):
                        if not allowed:
                            with self.assertRaises(runner.PlacementCleanupPending):
                                runner.complete_cleanup(root, live_scope=live_scope)
                            self.assertFalse((root / runner.ENTITY_PROOF_UNAVAILABLE).exists())
                            pin.assert_not_called()
                            delete.assert_not_called()
                            retain.assert_not_called()
                            continue
                        # A local run keeps its cluster until its only database files are copied out.
                        with self.assertRaisesRegex(runner.PlacementCleanupPending, "could not be saved"):
                            runner.complete_cleanup(root, live_scope=live_scope)
                        pin.assert_not_called()
                        delete.assert_not_called()
                        retain.reset_mock()
                        retain.side_effect = None
                        retain.return_value = (root / "saved", {})
                        if live:
                            # The qualifying run still fails after its physical disposal.
                            with self.assertRaisesRegex(runner.EntityProofUnavailable, "was not verified"):
                                runner.complete_cleanup(root, live_scope=live_scope)
                        else:
                            runner.complete_cleanup(root)
                        delete.assert_called_once_with(scope, volume)
                        retain.assert_called_once_with(
                            root, {key: scope[key] for key in ("cluster", "node", "containerId")})
                        runner.verify_cleanup(root)
                    receipt = runner.read_cleanup_record(root / "smoke-cleanup-receipt.json")
                    self.assertTrue(receipt["disposed"])
                    self.assertEqual(receipt["entityProofUnavailable"], {
                        "intent": intent, "disposition": "UNVERIFIED_POSTGRES_EXITED", "exitCode": 137})
                    self.assertNotIn("entity", receipt)
                    self.assertNotIn("entityRowsRetiredByPhysicalDisposal", receipt)
                    self.assertFalse((root / "entity-actor-cleanup-proof.json").exists())

    def test_termination_must_match_its_retained_dispatch(self):
        import run_installed_smoke as runner

        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp).resolve()
            scope, _ = self.terminated_fixture(root)
            runner.cleanup_owner(root, entity_proof_pending=True)
            (root / runner.WORLD_TERMINATION_DISPATCH).unlink()
            runner.publish_cleanup_record(root / runner.WORLD_TERMINATION_DISPATCH, {
                "operation": str(UUID(int=5)), "firstOpen": str(UUID(int=3)), "fixture": scope["cluster"]})
            with self.assertRaisesRegex(ValueError, "differs from its retained dispatch"):
                runner.cleanup_owner(root, entity_proof_pending=True)

    def test_dispatch_is_retained_before_the_first_owner_mutation(self):
        import kind_smoke_world_hold as world
        import run_installed_smoke as runner

        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp).resolve()
            dispatch = {"operation": "request", "firstOpen": "opened", "fixture": "fixture"}

            def execute(*args):
                self.assertEqual(runner.read_cleanup_record(root / runner.WORLD_TERMINATION_DISPATCH), dispatch)
                return args

            write = world.retained_termination_sql(root, dispatch, execute)
            self.assertFalse((root / runner.WORLD_TERMINATION_DISPATCH).exists())
            for statement in ("drain", "terminate"):
                self.assertEqual(write("owner", statement), ("owner", statement))
            changed = world.retained_termination_sql(root, {**dispatch, "operation": "other"}, self.fail)
            with self.assertRaisesRegex(ValueError, "record changed"):
                changed("owner", "drain")

    def test_queries_close_every_bracket(self):
        # The other tests replace the database call, so they never parse this SQL.
        for query in (cleanup._IDENT, cleanup._FENCE, cleanup._EFFECTIVE, cleanup._rows_query()):
            for statement in re.sub(r"'[^']*'", "''", query).split(";"):
                self.assertEqual(statement.count("("), statement.count(")"), statement)

    def test_remaining_effective_grant_prevents_readback(self):
        grant, _ = sample()
        scope = SimpleNamespace(name="fixture", node_uid="node", namespace_uid="namespace",
                                kubectl=lambda *args: args)
        identity = {"postgres": {}, "sql": {"role": 11, "database": 22, "system": "33"}}
        intent = {"schema": "firemud.installed-fixture-entity-state/v1", "fixture": scope.name,
                  "nodeUid": scope.node_uid, "namespaceUid": scope.namespace_uid,
                  "grant": grant, "owner": identity}
        with (patch.object(cleanup, "_identity", return_value=identity),
              patch.object(cleanup, "run") as native,
              patch.object(cleanup, "_read_owner", return_value={"closed": False, "sessions": 0, "publicSchemaUsageViaPublic": False}),
              self.assertRaises(RuntimeError)):
            cleanup.fence_entity(scope, intent, lambda cap: cap)
        native.assert_called_once()
        self.assertIn("NOLOGIN", native.call_args.args[1])
        self.assertNotIn("pg_terminate_backend", native.call_args.args[1])
        self.assertNotIn("DELETE FROM", native.call_args.args[1])

    def test_actual_order_fence_drain_readback(self):
        grant, rows = sample()
        scope = SimpleNamespace(name="fixture", node_uid="node", namespace_uid="namespace",
                                 kubectl=lambda *args: args)
        identity = {"postgres": {}, "sql": {"role": 11, "database": 22, "system": "33"}}
        intent = {"schema": "firemud.installed-fixture-entity-state/v1", "fixture": scope.name,
                  "nodeUid": scope.node_uid, "namespaceUid": scope.namespace_uid,
                  "grant": grant, "owner": identity}
        with (patch.object(cleanup, "_identity", return_value=identity),
              patch.object(cleanup, "run", side_effect=["", json.dumps(rows)]) as native,
              patch.object(cleanup, "_read_owner", side_effect=[{"closed": True, "sessions": 1, "publicSchemaUsageViaPublic": True},
                                {"closed": True, "sessions": 0, "publicSchemaUsageViaPublic": True}, {"closed": True, "sessions": 0, "publicSchemaUsageViaPublic": True}]),
              patch.object(cleanup.time, "sleep")):
            proof = cleanup.fence_entity(scope, intent, lambda cap: cap)
        self.assertEqual(proof["disposition"], "RETAINED_FENCED_ACTOR")
        self.assertIn("REPEATABLE READ READ ONLY", native.call_args.args[1])
        self.assertEqual(proof["intent"], intent)
        self.assertIs(proof["publicSchemaUsageViaPublic"], True)
        # The effective source is checked from the actual ACL, not inferred from
        # a schema name alone. Revocation leaves the public ACL untouched.
        for snippet in ("n.nspname='public'", "a.grantee=0 AND a.privilege_type='USAGE'",
                        "WHERE a.grantee=r.oid", "can_create OR (can_use AND NOT public_usage_only)",
                        "has_function_privilege(r.oid,p.oid,'EXECUTE')"):
            self.assertIn(snippet, cleanup._EFFECTIVE)
        self.assertNotIn("SCHEMA public", cleanup._FENCE)

    def test_the_fence_takes_back_exactly_what_the_writer_was_given(self):
        statements = []

        def psql(_database, sql):
            statements.append(sql)
            return "0" if "FOR UPDATE" in sql else "t"

        with tempfile.TemporaryDirectory() as directory:
            observers.provision_entity_actor_writer(psql, Path(directory))

        def rights(sql, verb, preposition):
            found = set()
            for privileges, objects in re.findall(
                    rf"\b{verb} ([A-Z][^;]*?) ON ([^;]*?) {preposition} {cleanup.ROLE};", " ".join(sql.split())):
                kind, _, rest = objects.partition(" ")
                kind, names = (kind, rest) if kind in {"SEQUENCE", "SCHEMA", "DATABASE"} else ("TABLE", objects)
                found |= {(privilege.strip(), kind, name.strip()) for name in names.split(",")
                          for privilege in re.split(r",(?![^(]*\))", privileges)}
            return found

        given = rights(statements[0], "GRANT", "TO")
        self.assertEqual(rights(cleanup._FENCE, "REVOKE", "FROM"), given)
        # V1028's trigger on the assignment table reads this one with the writer's own rights.
        self.assertIn(("SELECT (assignment_uuid)", "TABLE",
                       "entity_management_service.entity_ordinary_dev_assignment_refusals"), given)


if __name__ == "__main__":
    unittest.main()
