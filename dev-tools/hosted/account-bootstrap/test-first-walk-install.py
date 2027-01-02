"""The first-walk install tool against fakes: order, refusals, resume and key custody. No cluster."""

import argparse
import base64
import io
import json
import os
import re
import shlex
import shutil
import signal
import socket
import subprocess
import sys
import tempfile
import threading
import time
import unittest
from contextlib import contextmanager, nullcontext, redirect_stdout
from hashlib import sha256
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch
from uuid import uuid4

sys.path.insert(0, str(Path(__file__).resolve().parent / "first-walk"))

import first_walk_attestor as attestor
import first_walk_cluster as clusters
import first_walk_content as world_content
import first_walk_coordination as coordination
import first_walk_install as installer
import first_walk_keys as keyring
import first_walk_layout as layout
import first_walk_manifests as manifests
import first_walk_migration as migration
import first_walk_open as opened
import first_walk_operators as owners
import first_walk_proof as proof
import first_walk_registration as registrations
import first_walk_release as releases
import first_walk_signer as signers
import first_walk_smoke as smoke
import first_walk_state as state
import first_walk_terms as creator_terms
import first_walk_wire as wire
from cryptography import x509
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import padding
from cryptography.x509.oid import ExtendedKeyUsageOID
from kind_coordination_live_readback import expected_installed_configuration
from kind_coordination_tls import REDIS_MAXMEMORY, installed_issuer_partition_key
from kind_play_check_window import RECEIPT

A, B, C, D, E = (f"{n}{n}{n}{n}{n}{n}{n}{n}-1111-4111-8111-111111111111" for n in "abcde")
SHA = "sha256:" + "1" * 64
JAVA_ARTIFACT = layout.REPO / (
    "services/world-management-service/src/test/resources/controlled-first-walk-installation.json")
ACCOUNT_TRUST = layout.REPO / "services/account-service/src/test/resources/first-walk-signer-trust.json"
MATERIALIZER_BINDING = layout.REPO / "k8s/account-jwt-materializer/src/test/resources/first-walk-binding.json"
KUBECTL = shutil.which("kubectl")


def private_temporary(test):
    holder = tempfile.TemporaryDirectory()
    test.addCleanup(holder.cleanup)
    folder = Path(holder.name).resolve()
    folder.chmod(0o700)
    return folder


def shared_keys():
    """RSA generation is slow, so read-only tests share one complete set."""
    if not hasattr(shared_keys, "value"):
        shared_keys.holder = tempfile.TemporaryDirectory()
        folder = Path(shared_keys.holder.name).resolve()
        shared_keys.value = keyring.InstallKeys(folder)
        shared_keys.value.generate()
    return shared_keys.value


def base_config():
    return (layout.REPO / "config/redis/redis.conf").read_bytes()


def draft_receipt():
    request = [""] * 25
    request[0], request[3], request[10] = "dev-initial-draft-creation-request/v2", layout.NAMESPACE, layout.NAMESPACE
    request[4] = request[11] = A
    request[6], request[7], request[13] = B, SHA, SHA
    request[14], request[15], request[16], request[17] = C, "7", "game", "NEW_GAME_ROW"
    request[21], request[22], request[23], request[24] = D, layout.TENANT_SLUG, layout.WORLD_SLUG, layout.WORLD_NAME
    target = [C, D, "9", "1", "7", "game", "NEW_GAME_ROW", "", "", ""]
    source = ["", layout.NAMESPACE, D, E, "", C, layout.TENANT_SLUG, layout.WORLD_SLUG, layout.WORLD_NAME, "7", "game",
              "NEW_GAME_ROW", SHA, A]
    return wire.frame("dev-initial-draft-creation-receipt/v2", wire.frame(*request), *target, *source)


class WaitTest(unittest.TestCase):
    def test_a_wait_that_runs_out_says_how_the_last_try_ended(self):
        def refused():
            raise RuntimeError("the door was refused")

        with self.assertRaisesRegex(RuntimeError, "waiting for the door. The last try ended with: the door was refused"):
            clusters.wait_until(refused, 0, "the door")
        with self.assertRaisesRegex(RuntimeError, "waiting for the door$"):
            clusters.wait_until(lambda: None, 0, "the door")


class WireTest(unittest.TestCase):
    def test_receipt_descriptor_and_launch_request(self):
        initial = wire.decode_initial_draft_receipt(draft_receipt())
        self.assertEqual((initial["tenantId"], initial["versionId"], initial["gameDesignVersionRowId"]), (C, D, 9))
        raw = wire.target_descriptor(initial, cluster_uid=A, namespace_uid=B)
        self.assertEqual(set(json.loads(raw)), {
            "schema", "namespace", "clusterUid", "namespaceUid", "generation", "tenantId", "versionId",
            "gameDesignVersionRowId", "tenantSlug", "worldSlug", "realmSlug", "sourceOperationId",
            "sourceEvidenceDigest", "initialReceiptDigest"})
        self.assertEqual(raw, wire.canonical(json.loads(raw)))
        published = {"templateId": 3, "publishWorkflowId": "workflow", "releaseDigest": SHA}
        operation = str(uuid4())
        parts = wire.unframe(wire.launch_request(operation, initial, published), 15)
        self.assertEqual(parts[:3], [b"ordinary-first-walk-launch-request/v1", b"playable-dev", operation.encode()])
        with self.assertRaisesRegex(RuntimeError, "its own operation ID"):
            wire.launch_request(initial["sourceOperationId"], initial, published)

    def test_altered_receipt_is_refused(self):
        raw = draft_receipt()
        with self.assertRaises(RuntimeError):
            wire.decode_initial_draft_receipt(raw.replace(b"playable-dev", b"playable-xxx", 1))
        with self.assertRaises(RuntimeError):
            wire.decode_initial_draft_receipt(raw[:-1])

    def test_protobuf_bytes_are_closed(self):
        self.assertEqual(wire.message((1, 1), (2, "ab"), (16, True)), b"\x08\x01\x12\x02ab\x80\x01\x01")
        schema = {1: ("number", int), 2: ("text", str), 3: ("nested", {1: ("raw", bytes)})}
        self.assertEqual(
            wire.fields(wire.message((1, 300), (2, "ab"), (3, wire.message((1, b"z")))), schema),
            {"number": 300, "text": "ab", "nested": {"raw": b"z"}})
        self.assertEqual(wire.fields(b"\x0a\x01\x01", schema), {"number": 1})
        self.assertEqual(wire.fields(b"\x0a\x02\xac\x02", schema), {"number": 300})
        for bad in (b"\x0a\x02\x01\x01", b"\x08\x01\x08\x01", b"\x20\x01", b"\x12\x05ab", b"\x08"):
            with self.subTest(bad=bad), self.assertRaises(RuntimeError):
                wire.fields(bad, schema)


class FolderTest(unittest.TestCase):
    def test_folder_must_be_private_and_outside_git(self):
        folder = private_temporary(self)
        open_folder = folder / "open"
        open_folder.mkdir(mode=0o755)
        open_folder.chmod(0o755)
        with self.assertRaisesRegex(RuntimeError, "0700"):
            state.private_folder(open_folder)
        (folder / "checkout/.git").mkdir(parents=True)
        with self.assertRaisesRegex(RuntimeError, "Git checkout"):
            state.private_folder(folder / "checkout/keys")
        (folder / "link").symlink_to(open_folder)
        with self.assertRaisesRegex(RuntimeError, "link"):
            state.private_folder(folder / "link")
        with self.assertRaisesRegex(RuntimeError, "absolute"):
            state.private_folder("relative")

    def test_second_changer_is_refused(self):
        folder = private_temporary(self)
        with (
            state.install_lock(folder), self.assertRaisesRegex(RuntimeError, "only allowed changer"),
            state.install_lock(folder),
        ):
            self.fail("two changers")
        with state.install_lock(folder):
            pass

    def test_operations_survive_a_restart(self):
        folder = private_temporary(self)
        value = state.Journal(folder).operation("launch")
        self.assertEqual(state.Journal(folder).operation("launch"), value)
        self.assertNotEqual(state.Journal(folder).replace_operation("launch"), value)
        self.assertEqual((folder / "journal.json").stat().st_mode & 0o777, 0o600)


    def test_successor_marker_is_read_only_from_content_to_publication(self):
        folder = private_temporary(self)
        self.assertFalse(state.successor_publication_pending(folder))
        successor = state.private_folder(folder / "successor")
        self.assertFalse(state.successor_publication_pending(folder))
        journal = state.Journal(successor)
        journal.finish("content", {})
        self.assertFalse(state.successor_publication_pending(folder))
        journal.operation("draft-operator")
        before = (successor / "journal.json").read_bytes()
        self.assertTrue(state.successor_publication_pending(folder))
        self.assertEqual((successor / "journal.json").read_bytes(), before)
        journal.operation("draft-target")
        for step in ("draft", "deliver", "review", "commit", "publish"):
            journal.finish(step, {})
        self.assertFalse(state.successor_publication_pending(folder))

    def test_unrecognized_successor_journal_requires_inspection(self):
        folder = private_temporary(self)
        successor = state.private_folder(folder / "successor")
        journal = successor / "journal.json"
        journal.write_text("{}")
        with self.assertRaisesRegex(RuntimeError, "manual inspection"):
            state.successor_publication_pending(folder)
        self.assertEqual(journal.read_text(), "{}")

    def test_unfinished_successor_holds_new_maintenance_but_not_existing_recovery(self):
        folder = private_temporary(self)
        successor = state.Journal(state.private_folder(folder / "successor"))
        successor.operation("draft-operator")
        main = state.Journal(folder)
        for command in ("backup", "restore", "update", "restart-services", "public"):
            with self.subTest(command=command), self.assertRaisesRegex(RuntimeError, "Finish publish-world"):
                state.require_maintenance_publication_idle(folder, command, main)
        for command in ("publish-world", "play", "walk", "reregister", "status", "discard"):
            state.require_maintenance_publication_idle(folder, command, main)
        main.attempt("restart")
        state.require_maintenance_publication_idle(folder, "restart-services", main)
        main.attempt("update")
        state.require_maintenance_publication_idle(folder, "update", main)

    def test_maintenance_methods_hold_new_work_before_side_effects(self):
        # Exercise only the method-entry check; no services or address changes.
        tool = Mock()
        tool.journal.state.return_value = None
        with patch.object(state, "successor_publication_pending", return_value=True):
            for method in (installer.FirstWalkInstall.restart_services, installer.FirstWalkInstall.public):
                with self.subTest(method=method.__name__), self.assertRaisesRegex(RuntimeError, "Finish publish-world"):
                    method(tool)
            tool.require_installed_checkout.assert_not_called()
            tool.bind.assert_not_called()
            tool.journal.attempt.assert_not_called()

    def test_retained_restart_can_reach_existing_recovery_entry(self):
        tool = Mock()
        tool.journal.state.return_value = "ATTEMPTED"
        tool.require_installed_checkout.side_effect = RuntimeError("fixture stop")
        with patch.object(state, "successor_publication_pending", return_value=True):
            with self.assertRaisesRegex(RuntimeError, "fixture stop"):
                installer.FirstWalkInstall.restart_services(tool)
            with self.assertRaisesRegex(RuntimeError, "Finish publish-world"):
                installer.FirstWalkInstall.public(tool)
        tool.require_installed_checkout.assert_called_once_with()
        tool.bind.assert_not_called()
        tool.journal.attempt.assert_not_called()

    def test_replacing_related_operations_writes_one_snapshot(self):
        journal = state.Journal.__new__(state.Journal)
        old = {"left": str(uuid4()), "right": str(uuid4()), "other": str(uuid4())}
        original = old.copy()
        body = {"operations": old, "steps": {"example": {"state": "DONE"}}}
        journal._body = body
        journal._write = Mock()
        left, right = uuid4(), uuid4()
        with patch.object(state, "uuid4", side_effect=[left, right]):
            journal.replace_operations("left", "right")
        journal._write.assert_called_once_with({
            **body, "operations": {**original, "left": str(left), "right": str(right)},
        })
        self.assertEqual(journal._body, body)
        self.assertIs(journal._body["operations"], old)
        self.assertEqual(old, original)


class KeysTest(unittest.TestCase):
    def test_leaves_prove_one_workload_each(self):
        keys = shared_keys()
        authority = x509.load_pem_x509_certificate(keys.read("workload-ca/ca.crt"))
        for service in layout.SERVICES:
            leaf = x509.load_pem_x509_certificate(keys.read(f"leaf/firemud-grpc-{service}/tls.crt"))
            names = leaf.extensions.get_extension_for_class(x509.SubjectAlternativeName).value
            self.assertEqual(names.get_values_for_type(x509.UniformResourceIdentifier),
                             [f"spiffe://firemud/ns/playable-dev/sa/{service}"])
            self.assertEqual(names.get_values_for_type(x509.DNSName),
                             [f"{service}.playable-dev.svc.cluster.local", "localhost"])
            usage = leaf.extensions.get_extension_for_class(x509.ExtendedKeyUsage).value
            self.assertEqual(set(usage), {ExtendedKeyUsageOID.SERVER_AUTH, ExtendedKeyUsageOID.CLIENT_AUTH})
            leaf.verify_directly_issued_by(authority)
        for name, trusted in (("", True), ("7f000001.telnet-edge.", True), ("7f000001.", False)):
            result = subprocess.run(
                ["openssl", "verify", "-CAfile", keys.root / "workload-ca/ca.crt",
                 "-verify_hostname", name + "tcp-proxy-service.playable-dev.svc.cluster.local",
                 keys.root / "leaf/playable-dev-telnet-server/tls.crt"], capture_output=True, check=False)
            self.assertEqual(result.returncode == 0, trusted, name)
        operator = x509.load_pem_x509_certificate(keys.read("operator/tls.crt"))
        with self.assertRaises(ValueError):
            operator.verify_directly_issued_by(authority)
        operator.verify_directly_issued_by(x509.load_pem_x509_certificate(keys.read("operator-ca/ca.crt")))

    def test_private_authority_never_enters_the_cluster(self):
        keys = shared_keys()
        rows = [*keys.secrets(base_config()), *keys.public_config()]
        values = set()
        for row in rows:
            data = row.get("data", {}).values()
            if row["kind"] == "Secret":
                values.update(base64.b64decode(value, validate=True) for value in data)
            else:
                self.assertEqual(row["kind"], "ConfigMap")
                values.update(value.encode() for value in data)
                values.update(base64.b64decode(value, validate=True) for value in row.get("binaryData", {}).values())
        for name in ("workload-ca/ca.key", "operator-ca/ca.key", "operator/tls.key", "harness/tls.key",
                     "attestor/private.pem"):
            self.assertNotIn(keys.read(name), values)
        for password in ("postgres", *layout.PEOPLE, "migration-redis", "migration-postgres"):
            self.assertNotIn(keys.password(password).encode(), values)
        # Account orders its signer and the materializer writes it; this tool has no signing key to apply.
        self.assertFalse({"jwt-signing-keys", "jwt-jwks"} & {row["metadata"]["name"] for row in rows})
        self.assertEqual([row.get("data") for row in keyring.lifecycle_objects()], [{}, {"jwks.json": '{"keys":[]}'}])
        public = {row["metadata"]["name"]: row for row in keys.public_config()}
        self.assertEqual(set(public["firemud-grpc-tls"]["data"]), {"ca.crt"})
        self.assertNotIn("keys", repr(keys).lower().replace("installkeys", ""))

    def test_partly_written_keys_are_refused(self):
        folder = private_temporary(self)
        keys = keyring.InstallKeys(folder)
        keys.root.mkdir(mode=0o700)
        with self.assertRaises(FileExistsError):
            keys.generate()
        self.assertFalse(keys.complete)

    def test_migration_redis_admits_only_its_observer(self):
        keys = shared_keys()
        users = keys.redis_files("redis-coord", base_config(), migration=True)["users.acl"].decode().splitlines()
        self.assertEqual([line.split()[1] for line in users], ["default", "coord_migration_observer"])
        final = keys.redis_files("redis-coord", base_config())["users.acl"].decode()
        self.assertNotIn("coord_migration_observer", final)

    def redis_with(self, member):
        """A local Redis with the installed logins of one member, and a function that runs one command there."""
        folder = private_temporary(self)
        users = shared_keys().redis_files(member, base_config())["users.acl"].decode()
        lines = "\n".join(row for row in users.splitlines() if row.split()[1] not in ("default", "coord_replica", "playable_dev_observer"))
        # Redis before 7.2 knows neither command, and no step under test uses them.
        lines = lines.replace(" +client|setinfo", "").replace(" +waitaof", "")
        (folder / "users.acl").write_text("user default on nopass ~* &* +@all\n" + lines + "\n")
        endpoint = str(folder / "redis.sock")
        server = subprocess.Popen(
            ["redis-server", "--port", "0", "--unixsocket", endpoint, "--save", "",
             "--aclfile", str(folder / "users.acl"), "--dir", str(folder)], stdout=subprocess.DEVNULL)
        self.addCleanup(server.wait, 10)
        self.addCleanup(server.terminate)

        def redis(*command, last=None):
            """``last`` is a last argument with bytes that no command line can hold."""
            return subprocess.run(["redis-cli", "-s", endpoint, *(["-x"] if last else []), *command], input=last,
                                  capture_output=True, timeout=10, check=False).stdout.decode(errors="replace").strip()

        for _ in range(100):
            if redis("PING") == "PONG":
                break
            time.sleep(0.05)
        return redis

    @unittest.skipUnless(shutil.which("redis-server") and shutil.which("redis-cli"), "Redis is not installed")
    def test_a_service_may_use_its_cache_keys_in_both_forms_that_spring_writes(self):
        redis = self.redis_with("redis-cache")
        for user, key, allowed in (
            (layout.ACCOUNT, b"session:auth:account:1:" + b"a" * 64, True), (layout.WORLD, b"room:1", True),
            (layout.GAME_SESSION, b"sessionctx:1", True), (layout.WORLD, b"session:auth:account:1:a", False),
            (layout.GAME_DESIGN, b"room:1", False), (layout.ACCOUNT, b"ratelimit:account-credential:v1:a", False),
        ):
            java = b"\xac\xed\x00\x05t" + len(key).to_bytes(2, "big") + key
            for form in (key, java):
                with self.subTest(user=user, form=form):
                    answer = redis("ACL", "DRYRUN", user, "GET", last=form)
                    self.assertEqual(answer, "OK") if allowed else self.assertIn("no permissions", answer)

    @unittest.skipUnless(shutil.which("redis-server") and shutil.which("redis-cli"), "Redis is not installed")
    def test_each_service_may_run_what_the_walk_needs_and_no_more(self):
        redis = self.redis_with("redis-coord")

        def dry_run(*command, user="gamesession_coord_app"):
            return redis("ACL", "DRYRUN", user, *command)

        # Account signs a person in, and keeps the receipt of the creator's new tenant.
        token = "session:auth:token:" + "a" * 64
        receipt = f"session:auth:creation-admission:{{{token}}}:aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
        for command in (("TIME",), ("EVALSHA", "x", "1", token), ("EVALSHA", "x", "2", token, receipt),
                        ("SET", receipt, "x"), ("PEXPIRETIME", receipt), ("INFO", "server"),
                        ("DEL", "session:auth:account:1:" + "a" * 64)):
            with self.subTest(account=command):
                self.assertEqual(dry_run(*command, user="account_coord_app"), "OK")
        # Account only reads whether Gateway takes browser tokens; Gateway keeps that record and the spent ones.
        ready = "gateway:connect-token:{gateway-connect-token-replay-v1}:readiness"
        self.assertEqual(dry_run("HGETALL", ready, user="account_coord_app"), "OK")
        self.assertIn("no permissions", dry_run("HSET", ready, "state", "OPEN", user="account_coord_app"))
        self.assertEqual(dry_run("HSET", ready, "state", "OPEN", user="gateway_coord_app"), "OK")
        self.assertEqual(dry_run("HGET", installed_issuer_partition_key(), "x", user="coord_ops_ro"), "OK")
        self.assertIn("no permissions", dry_run("GET", token, user="gateway_coord_app"))
        for command in (("DEL", token), ("DEL", "session:auth:tenant:1:" + "a" * 64),
                        ("SET", "session:auth:creation-admission:other", "x")):
            with self.subTest(account_refused=command):
                self.assertIn("no permissions", dry_run(*command, user="account_coord_app"))

        tag, one = "{g1-" + "a" * 32 + "}", "aaaaaaaa-bbbb-4ccc-8ddd-eeeeeeeeeeee"
        session, character = f"session:game:{tag}:{one}:{one}", f"session:game:index:character:{tag}:{one}:{one}"
        members = f"session:game:index:account-tenant:{tag}:{one}", f"session:game:index:tenant:{tag}"
        account = f"session:game:index:account:{one}"
        execution = f"session:game:capacity-execution:{tag}:{one}"
        region_tag = "{r1-" + "-".join(("a" * 32,) * 3) + "}"
        region = f"tick:{region_tag}:session-binding:7"
        retired_bindings = f"tick:{region_tag}:retired-session-bindings"
        retired_members = f"session:game:index:account:retired:{{{account}}}"
        lease, meta = f"tick-executor-lease:{region_tag}", f"tick:{region_tag}:meta"
        move = f"tick:{region_tag}:pending-movement"
        issuer = installed_issuer_partition_key()
        closing = session, character, *members
        for command in (
            ("EVALSHA", "x", "4", *closing), ("EVALSHA", "x", "5", *closing, execution),
            ("EVALSHA_RO", "x", "5", *closing, execution), ("SET", session, "closed"), ("DEL", character),
            *(("SREM", key, one) for key in (*members, account)), ("SISMEMBER", account, one),
            ("EVALSHA", "x", "2", account, retired_members),
            ("EVALSHA", "x", "4", lease, meta, region, retired_bindings),
            *(("SADD", key, one) for key in (retired_bindings, retired_members)),
            *(("SISMEMBER", key, one) for key in (retired_bindings, retired_members)),
            ("EVALSHA", "x", "1", region), ("HLEN", region), ("HGET", region, "session_id"), ("DEL", region),
            ("EVALSHA", "x", "1", issuer), ("HGET", issuer, "x"), ("HDEL", issuer, "x"),
            ("EVALSHA", "x", "3", lease, meta, move), ("HSET", move, "x", "1"), ("HGET", move, "x"),
            ("HLEN", move), ("DEL", move), ("HDEL", meta, "x"),
            ("DEL", f"session:game:initial-context:v1:{one}"),
        ):
            with self.subTest(command=command):
                self.assertEqual(dry_run(*command), "OK")
        for command in (("DEL", session), ("DEL", execution), ("DEL", issuer), ("SREM", issuer, one),
                        ("SREM", retired_members, one), ("SREM", retired_bindings, one),
                        ("DEL", retired_members), ("DEL", retired_bindings),
                        ("HDEL", execution, "x"), ("DEL", lease), ("DEL", meta)):
            with self.subTest(refused=command):
                self.assertIn("no permissions", dry_run(*command))

    def test_no_service_can_touch_the_cache_of_another(self):
        users = {line.split()[1]: line.split() for line in shared_keys().redis_files(
            "redis-cache", base_config())["users.acl"].decode().splitlines()}
        for name in (*layout.DATABASES, layout.GATEWAY):
            keys = [word for word in users[name] if word.startswith("~")]
            self.assertIn("resetchannels", users[name])
            self.assertNotIn("~*", keys)
            if name != layout.ACCOUNT:
                self.assertFalse([word for word in keys if word[1:].lstrip("?").startswith(("session:", "ratelimit:a", "ratelimit:*"))])
        self.assertFalse([word for name in (layout.GAME_DESIGN, layout.GAME_LOGIC) for word in users[name] if "~" in word])

    def test_coordination_redis_has_a_limit_and_never_evicts(self):
        for member in ("redis-coord", "redis-coord-replica"):
            lines = shared_keys().redis_files(member, base_config())["redis.conf"].decode().splitlines()
            self.assertEqual([line for line in lines if line.startswith("maxmemory")],
                             ["maxmemory 536870912", "maxmemory-policy noeviction"])

    def test_a_full_coordination_redis_refuses_writes_before_its_container_is_killed(self):
        import yaml
        documents = yaml.safe_load_all((layout.OVERLAY / "backing.yaml").read_text())
        workloads = {document["metadata"]["name"]: document for document in documents if document["kind"] == "Deployment"}
        for member in ("redis-coord", "redis-coord-replica"):
            container = workloads[member]["spec"]["template"]["spec"]["containers"][0]
            self.assertEqual(container["resources"]["limits"]["memory"], f"{2 * REDIS_MAXMEMORY // 1024 ** 3}Gi")

    def test_the_names_of_the_people_differ_in_every_installation(self):
        keys = shared_keys()
        own = keys.password("name/player")
        self.assertRegex(own, "^[0-9a-f]{10}$")
        self.assertEqual(keys.account("player"), ("firstwalkplayer" + own, f"player-{own}@playable-dev.invalid"))
        self.assertEqual(keys.sign_in("player"), (keys.account("player")[1], keys.password("player")))
        self.assertEqual(len({keys.password("name/" + person) for person in layout.PEOPLE}), 3)

    def test_the_walk_test_runs_with_the_installed_coordination_grants(self):
        def grants(users):
            return [re.sub(r"#\S+", "#PASSWORD_SHA256", line) for line in users.splitlines()
                    if line.split()[1] in ("account_coord_app", "gamesession_coord_app", "gateway_coord_app", "account_cache_app")]

        installed = [line for member in ("redis-coord", "redis-cache") for line in grants(
            shared_keys().redis_files(member, base_config())["users.acl"].decode())]
        tested = layout.REPO / ("services/world-management-service/src/test/crossservice-resources"
                                "/first-walk-coordination-users.acl")
        self.assertEqual(grants(tested.read_text().replace("%", "[0-9a-f]")), installed)

    def test_another_workloads_secret_is_refused(self):
        def deployment(name, secret):
            return {"metadata": {"name": name}, "spec": {"template": {"spec": {
                "containers": [{"envFrom": [{"secretRef": {"name": secret}}]}]}}}}

        keyring.require_private_custody([deployment(layout.ACCOUNT, "jwt-signing-keys")])
        for secret in ("jwt-signing-keys", "unknown", f"firemud-grpc-{layout.ACCOUNT}"):
            with self.subTest(secret=secret), self.assertRaisesRegex(RuntimeError, "may not mount"):
                keyring.require_private_custody([deployment(layout.GAME_LOGIC, secret)])


@unittest.skipUnless(KUBECTL, "kubectl is not installed")
class OverlayTest(unittest.TestCase):
    def setUp(self):
        import yaml

        raw = subprocess.check_output([KUBECTL, "kustomize", str(layout.OVERLAY)], text=True, timeout=60)
        self.objects = [row for row in yaml.safe_load_all(raw) if row]
        self.images = {name: f"docker.io/library/x@{SHA}" for name in (*layout.SERVICES, *layout.BACKING)}

    def test_everything_is_off_pinned_and_keeps_its_own_keys(self):
        rows = manifests.deployments(manifests.pinned_overlay(self.objects, self.images, 1001))
        self.assertEqual({row["spec"]["replicas"] for row in rows.values()}, {0})
        used = set().union(*(keyring.secret_references(row) for row in rows.values()))
        self.assertEqual(used, (keyring.SECRET_OWNERS.keys() | keyring.PUBLIC_SECRETS)
                         - {f"{layout.MATERIALIZER}-client"})
        flagged = {name for name, row in rows.items() if "FIREMUD_FIRST_WALK_ENABLED" in json.dumps(row)}
        self.assertEqual(flagged, set(layout.SERVICES))
        (origins,) = (row["value"] for row in rows[layout.GATEWAY]["spec"]["template"]["spec"]["containers"][0]["env"]
                      if row["name"] == "FIREMUD_FIRST_WALK_BROWSER_ORIGINS")
        self.assertIn(proof.LOCAL_ORIGIN, origins.split(","))

    def test_every_mounted_secret_key_exists(self):
        keys = shared_keys()
        data = {row["metadata"]["name"]: set(row["data"])
                for row in (*keys.secrets(base_config()), *keys.public_config(), *keyring.lifecycle_objects())
                if row["kind"] == "Secret"}
        for name, row in manifests.deployments(self.objects).items():
            for volume in row["spec"]["template"]["spec"].get("volumes", ()):
                secret = volume.get("secret")
                if secret:
                    wanted = {item["key"] for item in secret.get("items", ())}
                    self.assertLessEqual(wanted, data[secret["secretName"]], (name, volume["name"]))

    def test_unsafe_overlays_are_refused(self):
        def change(kind, name, edit):
            objects = json.loads(json.dumps(self.objects))
            edit(next(row for row in objects if row["kind"] == kind and row["metadata"]["name"] == name))
            return objects

        cases = {
            "zero replicas": change("Deployment", layout.WORLD, lambda row: row["spec"].update(replicas=1)),
            "outside playable-dev": change("Service", "postgres", lambda row: row["metadata"].update(namespace="dev")),
            "exposed outside": change("Service", layout.TCP_PROXY, lambda row: row["spec"].update(type="LoadBalancer")),
            "may not mount": change("Deployment", layout.WORLD, lambda row: row["spec"]["template"]["spec"][
                "volumes"].append({"name": "x", "secret": {"secretName": "jwt-signing-keys"}})),
            "unexpected helper": change("Deployment", layout.WORLD, lambda row: row["spec"]["template"]["spec"].update(
                initContainers=[{"name": "protected-files", "volumeMounts": []}])),
            "Kubernetes API": change("RoleBinding", layout.MATERIALIZER, lambda row: row["subjects"][0].update(
                name=layout.WORLD)),
            "exactly the first walk": [row for row in self.objects if row["metadata"]["name"] != layout.WORLD],
        }
        for message, objects in cases.items():
            with self.subTest(message=message), self.assertRaisesRegex(RuntimeError, message):
                manifests.pinned_overlay(objects, self.images, 1001)

    def test_the_helper_can_reach_the_signing_key_in_no_way(self):
        signer = layout.SIGNER_SECRET
        mounted = [{"name": "signer", "mountPath": "/x"}]
        for volume, access in (
            ({"name": "signer", "secret": {"secretName": signer}}, {"volumeMounts": mounted}),
            ({"name": "signer", "projected": {"sources": [{"secret": {"name": signer}}]}}, {"volumeMounts": mounted}),
            (None, {"envFrom": [{"secretRef": {"name": signer}}]}),
        ):
            objects = json.loads(json.dumps(self.objects))
            spec = manifests.deployments(objects)[layout.ACCOUNT]["spec"]["template"]["spec"]
            spec["volumes"] += [volume] if volume else []
            (helper,) = spec["initContainers"]
            for name, rows in access.items():
                helper[name] = [*helper.get(name, ()), *rows]
            with self.subTest(volume=volume), self.assertRaisesRegex(RuntimeError, "unexpected helper"):
                manifests.pinned_overlay(objects, self.images, 1001)

    def test_only_game_session_runs_as_the_folder_owner(self):
        rows = manifests.deployments(manifests.pinned_overlay(self.objects, self.images, 1001))
        users = {name: row["spec"]["template"]["spec"]["containers"][0].get("securityContext", {}).get("runAsUser")
                 for name, row in rows.items() if name in layout.SERVICES}
        self.assertEqual(users, {**dict.fromkeys(layout.SERVICES, 1000), layout.GAME_SESSION: 1001})
        with self.assertRaisesRegex(RuntimeError, "root"):
            manifests.pinned_overlay(self.objects, self.images, 0)

    def test_migration_pods_reuse_the_final_volumes_without_a_network_database(self):
        rows = manifests.deployments(manifests.pinned_overlay(self.objects, self.images, 1001))
        _, objects = migration.migration_objects(rows, shared_keys(), base_config(), "driver@" + SHA)
        pods = {row["metadata"]["name"]: row["spec"] for row in objects if row["kind"] == "Pod"}
        self.assertEqual(set(pods), {"postgres", "redis-coord"})
        database, driver = pods["postgres"]["containers"]
        self.assertIn("listen_addresses=", database["args"])
        self.assertEqual((driver["name"], driver["image"]), ("driver", "driver@" + SHA))
        for name, spec in pods.items():
            claims = [v["persistentVolumeClaim"]["claimName"] for v in spec["volumes"] if "persistentVolumeClaim" in v]
            self.assertEqual(claims, [f"{name}-data"])
        self.assertIn("redis-coord-migration-tls", json.dumps(pods["redis-coord"]))
        self.assertNotIn('"redis-coord-tls"', json.dumps(pods["redis-coord"]))

    def test_starting_the_migration_over_empties_the_storage_only_while_nothing_else_runs(self):
        folder, done, running = private_temporary(self), [], ["postgres", "redis-coord"]
        (folder / "migration-driver.stderr").touch()
        cluster = SimpleNamespace(
            items=lambda _kind: [{"metadata": {"name": name, "uid": name + "-uid"}} for name in running],
            delete_pod=lambda name, uid: done.append(("pod", name, uid)), scope=SimpleNamespace(root=folder),
            change=lambda *command: done.append(command), empty_node=lambda *names: done.append(("empty", *names)))
        migration.start_over(cluster)
        self.assertEqual([row[0] for row in done], ["pod", "pod", "delete", "empty"])
        self.assertEqual((done[0], done[-1]), (("pod", "postgres", "postgres-uid"), ("empty", *layout.BACKING)))
        self.assertEqual(list(folder.iterdir()), [])
        running.append(layout.GAME_SESSION)
        done.clear()
        with self.assertRaisesRegex(RuntimeError, "Another workload"):
            migration.start_over(cluster)
        self.assertEqual(done, [])


class ClusterCommandTest(unittest.TestCase):
    def setUp(self):
        self.calls, self.revocations = [], []
        scope = clusters.InstalledSmokeScope(
            Path("/x"), None, layout.CLUSTER, layout.NODE, "c" * 64, A, B, Path("/x/kubeconfig"), layout.NAMESPACE)
        self.cluster = clusters.FirstWalkCluster(
            Path("/x"), scope, C, runner=self.run_command, administrator=lambda: "admin-password",
            before_change=lambda: self.revocations.append(len(self.calls)))

    def run_command(self, argv, body=None, *, timeout=50):
        self.calls.append((list(argv), body))
        return "7\n"

    def test_every_command_names_the_dedicated_cluster_and_namespace(self):
        self.cluster.read("get", "pods")
        self.assertEqual(self.calls[0][0], [
            "kubectl", "--kubeconfig", "/x/kubeconfig", "--context", "kind-firemud-playable-dev", "--namespace",
            "playable-dev", "get", "pods"])

    def test_the_kubernetes_api_is_allowed_only_at_the_nodes_own_address(self):
        overlay = "kind: NetworkPolicy\nmetadata: {name: playable-dev-kubernetes-api}\n" \
                  "spec: {egress: [{to: [{ipBlock: {cidr: 192.0.2.1/32}}], ports: [{protocol: TCP, port: 6443}]}]}\n"
        self.cluster.address = "172.18.0.2"
        self.cluster._run = lambda *_a, **_k: overlay
        (policy,) = self.cluster.render_overlay()
        self.assertEqual(policy["spec"]["egress"], [{
            "to": [{"ipBlock": {"cidr": "172.18.0.2/32"}}], "ports": [{"protocol": "TCP", "port": 6443}]}])

        changes = []
        self.cluster.change = lambda *args, body: changes.append((args[:3], json.loads(body)))
        for live in (None, policy):
            self.cluster.find = lambda *_names, live=live: live
            self.cluster.follow_node_address()
        self.assertEqual(changes, [])
        self.cluster.address = "172.18.0.3"
        self.cluster.follow_node_address()
        self.assertEqual(changes, [(("patch", "networkpolicy", "playable-dev-kubernetes-api"), [
            {"op": "replace", "path": "/spec/egress/0/to", "value": [{"ipBlock": {"cidr": "172.18.0.3/32"}}]}])])

    def test_the_node_address_is_the_one_docker_gives_it(self):
        def node(**networks):
            return {"NetworkSettings": {"Networks": {name: {"IPAddress": value} for name, value in networks.items()}}}

        self.assertEqual(clusters._address_of(node(kind="172.18.0.2")), "172.18.0.2")
        for unclear in (node(), node(kind=""), node(kind="172.18.0.2", other="10.0.0.2")):
            with self.assertRaises(ValueError):
                clusters._address_of(unclear)

    def test_migration_fence_rechecks_the_deadline_before_each_kubernetes_read(self):
        storage = ObservedCluster(None)
        pods = [
            {"metadata": {"name": name, "uid": name}, "spec": {"nodeName": layout.NODE, "containers": [{}]},
             "status": {"phase": "Running", "containerStatuses": [
                 {"name": name, "containerID": name, "imageID": SHA, "restartCount": 0,
                  "ready": True, "state": {"running": {"startedAt": "then"}}}]}}
            for name in ("postgres", "redis-coord")
        ]
        requests = [("pods",)]
        for name in layout.BACKING:
            requests.extend([("pvc", f"{name}-data"), ("pv", f"{layout.NAMESPACE}-{name}")])
        reads = []
        now = 0

        def run(argv, _body, *, timeout):
            nonlocal now
            self.assertEqual(argv[:len(self.cluster.kube)], self.cluster.kube)
            command = argv[len(self.cluster.kube):]
            if command[0] in ("apply", "wait"):
                return ""
            self.assertEqual((command[0], command[-2:]), ("get", ["-o", "json"]))
            resource = tuple(command[1:-2])
            reads.append((resource, timeout))
            now += 1  # Each read uses one second, starting with the empty inventory before apply.
            if resource == ("pods",):
                return json.dumps({"items": [] if now == 1 else pods})
            return json.dumps(storage.get(*resource))

        def driver(*_args, require_fence, **_kwargs):
            def remaining(limit):
                if now >= deadline:
                    raise TimeoutError("migration deadline")
                return min(limit, deadline - now)

            self.assertEqual(reads, [(resource, 50) for resource in [("pods",), *requests]])
            reads.clear()
            deadline = now + 50.5
            require_fence(remaining)
            self.assertEqual(reads, [(resource, min(50, 50.5 - i)) for i, resource in enumerate(requests)])
            reads.clear()
            deadline = now + 2
            require_fence(remaining)  # Expire between the first claim and its volume.

        with (
            patch.object(self.cluster, "_run", run),
            patch.object(self.cluster, "node_empty", return_value=True),
            patch.object(migration, "migration_objects", return_value=({"ca.crt": b"fixture"}, [])),
            patch.object(migration, "_postgres_observation", return_value={"systemIdentifier": "1", "databaseOid": "2"}),
            patch.object(migration, "_redis_observation", return_value={"runId": "3"}),
            patch.object(migration, "run_fenced_migration", driver),
            self.assertRaisesRegex(TimeoutError, "migration deadline"),
        ):
            migration.run_migration(self.cluster, {}, SimpleNamespace(password=lambda _: None), None, None, str)
        self.assertEqual(reads, [(("pods",), 2), (("pvc", "postgres-data"), 1)])

    def test_changes_revoke_first_and_reads_do_not(self):
        self.cluster.read("get", "pods")
        self.assertEqual(self.cluster.sql("game_session_service", "SELECT 7;"), "7")
        self.assertEqual(self.revocations, [])
        with patch.object(self.cluster, "pod_of"):
            self.cluster.start("a", "b")
        self.cluster.stop("b")
        verbs = [call[0][7:9] for call in self.calls[2:]]
        self.assertEqual(verbs, [
            ["scale", "deployment/a"], ["scale", "deployment/b"], ["rollout", "status"], ["rollout", "status"],
            ["scale", "deployment/b"], ["wait", "--for=delete"]])
        self.assertEqual(self.revocations, [2, 3, 6])

    def test_failed_revocation_stops_the_change(self):
        def refuse():
            raise RuntimeError("World still serves the old registration")

        self.cluster._before_change = refuse
        for change in (lambda: self.cluster.apply([{}]), lambda: self.cluster.start("a"), lambda: self.cluster.stop("a"),
                       lambda: self.cluster.delete_pod("a", A), lambda: self.cluster.admin_sql("postgres", "SELECT 1;")):
            with self.assertRaisesRegex(RuntimeError, "still serves"):
                change()
        self.assertEqual(self.calls, [])

    def test_a_new_pod_without_a_status_is_only_not_ready_yet(self):
        template = {"spec": {"containers": [{"image": "i@" + SHA}]}}
        pod = {"metadata": {"ownerReferences": [{"name": "rs"}]}, "spec": dict(template["spec"]), "status": {}}
        settled = {"observedGeneration": 2, "updatedReplicas": 1}
        deployment = {"metadata": {"uid": A, "generation": 2}, "spec": {"template": template}, "status": settled}
        found = {"deployment": deployment,
                 "replicaset": {"metadata": {"ownerReferences": [{"uid": A}]}}}
        with patch.object(self.cluster, "get", lambda kind, _name: found[kind]), \
                patch.object(self.cluster, "items", lambda *_: [pod]):
            for status, node in (({}, None), ({}, layout.NODE), ({"containerStatuses": []}, layout.NODE),
                                 ({"containerStatuses": [{"ready": False}]}, layout.NODE)):
                pod["status"], pod["spec"]["nodeName"] = status, node
                if node is None:
                    del pod["spec"]["nodeName"]
                # The error that LocalPort.keep and wait_until take as "try again".
                self.assertRaisesRegex(RuntimeError, "not the ready one", self.cluster.pod_of, "tcp-proxy-service")
            pod["status"] = {"containerStatuses": [{"ready": True}]}
            self.assertIs(self.cluster.pod_of("tcp-proxy-service")[1], pod)
            # A ready Pod of the template before the last change is not the one the Deployment describes.
            for changed in ({"observedGeneration": 1, "updatedReplicas": 1}, {"observedGeneration": 2}):
                deployment["status"] = changed
                self.assertRaisesRegex(RuntimeError, "not the ready one", self.cluster.pod_of, "tcp-proxy-service")

    def test_an_interrupted_stop_cannot_start_or_confirm_a_second_game_session(self):
        live = {"spec": {"replicas": 0}}
        old = {"metadata": {}}
        pods = [old]
        with (
            patch.object(self.cluster, "get", return_value=live),
            patch.object(self.cluster, "items", return_value=pods),
        ):
            self.assertRaisesRegex(RuntimeError, "previous Game Session", self.cluster.start, layout.GAME_SESSION)
            live["spec"]["replicas"] = 1
            old["metadata"]["deletionTimestamp"] = "now"
            self.assertRaisesRegex(RuntimeError, "previous Game Session", self.cluster.start, layout.GAME_SESSION)
            pods.append({"metadata": {}})
            self.assertRaisesRegex(RuntimeError, "still stopping", self.cluster.pod_of, layout.GAME_SESSION)
            self.assertEqual(self.calls, [])
            pods.clear()
            with patch.object(self.cluster, "pod_of"):
                self.cluster.start(layout.GAME_SESSION)
            self.assertEqual(self.calls[0][0][7:10], ["scale", "deployment/game-session-service", "--replicas=1"])

    def test_secrets_travel_only_through_standard_input(self):
        keys = shared_keys()
        self.cluster.apply(keys.secrets(base_config()))
        self.cluster.admin_sql("postgres", migration.roles_sql(lambda name: keys.password(f"database/{name}")))
        registrations.RedisReader(self.cluster, keys, "redis-coord")("PING")
        argv = json.dumps([call[0] for call in self.calls])
        secrets = [value for value in json.loads(keys.read("passwords.json")).values()] + ["admin-password"]
        self.assertFalse([value for value in secrets if value in argv])
        self.assertTrue(self.calls[1][1].startswith("admin-password\n"))

    def test_the_command_operator_may_only_let_a_batch_be_sent_again(self):
        migration.create_command_operator(self.cluster)
        statement = self.calls[-1][1]
        self.assertIn("CREATE ROLE firemud_command_operator NOLOGIN NOSUPERUSER", statement)
        self.assertEqual([line for line in statement.splitlines() if line.startswith("GRANT")], [
            f"GRANT {right} TO firemud_command_operator;" for right in (
                "USAGE ON SCHEMA game_session_service",
                "SELECT ON game_session_service.gs_command_region, game_session_service.gs_command_batch",
                "UPDATE (state) ON game_session_service.gs_command_region",
                "UPDATE (retry_state) ON game_session_service.gs_command_batch")])


class LockedSessionTest(unittest.TestCase):
    """The advisory lock's session stays open for the whole change. The program stands in for kubectl and psql."""

    def cluster(self, answers):
        folder = private_temporary(self)
        program = folder / "kubectl"
        program.write_text(f"#!/bin/sh\nread -r password\nwhile read -r line; do echo \"$line\" >> {folder}/log\n"
                           f"case \"$line\" in {answers} esac; done; echo closed >> {folder}/log\n")
        program.chmod(0o700)
        cluster = object.__new__(clusters.FirstWalkCluster)
        cluster.kube, cluster.administrator = [str(program)], lambda: "admin-password"
        return cluster, folder / "log"

    def test_the_lock_is_held_until_the_change_is_done(self):
        cluster, log = self.cluster("\"SELECT 'held';\") echo held;; \"SELECT 'still held';\") echo still held;;")
        with cluster.locked_session("account_service", "lock/sha256:1"):
            self.assertIn("pg_advisory_lock(hashtextextended('lock/sha256:1', 0))", log.read_text())
            self.assertNotIn("closed", log.read_text())
        self.assertIn("closed", log.read_text())
        self.assertNotIn("admin-password", log.read_text())

    def test_no_lock_means_no_change(self):
        cluster, _ = self.cluster("*lock\\(*) exit 3;;")
        with (
            self.assertRaisesRegex(RuntimeError, "still using Coordination Redis"),
            cluster.locked_session("account_service", "lock"),
        ):
            self.fail("changed without the lock")

    def test_a_lost_session_is_not_a_success(self):
        cluster, _ = self.cluster("\"SELECT 'held';\") echo held; exit 3;;")
        with self.assertRaises((RuntimeError, OSError)), cluster.locked_session("account_service", "lock"):
            time.sleep(0.3)


    def test_a_session_that_goes_silent_is_ended(self):
        cluster, _ = self.cluster("")
        with (
            patch.object(clusters, "_SESSION_SECONDS", 0.3), self.assertRaisesRegex(RuntimeError, "does not answer"),
            cluster.locked_session("account_service", "lock", seconds=0),
        ):
            self.fail("changed without the lock")
        cluster, _ = self.cluster("\"SELECT 'held';\") echo held;;")
        with (
            patch.object(clusters, "_SESSION_SECONDS", 0.3), self.assertRaisesRegex(RuntimeError, "ended before"),
            cluster.locked_session("account_service", "lock"),
        ):
            pass


class KeptReadsTest(unittest.TestCase):
    """The program stands in for kubectl and psql: it answers every read, and repeats the marker that ends it."""

    def cluster(self, read):
        folder = private_temporary(self)
        program = folder / "kubectl"
        program.write_text(f"#!/bin/sh\necho opened >> {folder}/log\nread -r password\nwhile read -r line; do\n"
                           f"echo \"$line\" >> {folder}/log\ncase \"$line\" in\n"
                           f"'\\echo '*) echo \"${{line#??????}}\";;\n{read}\nesac; done\n")
        program.chmod(0o700)
        cluster = object.__new__(clusters.FirstWalkCluster)
        cluster.kube, cluster.administrator = [str(program)], lambda: "admin-password"
        return cluster, folder / "log"

    def test_every_read_is_its_own_transaction_in_one_session(self):
        cluster, log = self.cluster("'SELECT 1;') echo one;; 'SELECT 2;') echo two; echo more;;")
        with cluster.kept_reads("game_session_service") as sql:
            self.assertEqual([sql("SELECT 1;"), sql("SELECT 2;"), sql("SELECT 3;")], ["one", "two\nmore", ""])
        written = log.read_text()
        self.assertEqual([written.count(line) for line in ("opened", "BEGIN ISOLATION", "READ ONLY;", "COMMIT;")],
                         [1, 3, 3, 3])
        self.assertNotIn("admin-password", written)

    def test_a_failed_read_gives_no_answer_and_the_next_one_starts_again(self):
        cluster, log = self.cluster("'SELECT 1;') echo one;; 'SELECT 0;') echo partial; exit 3;;")
        with cluster.kept_reads("game_session_service") as sql:
            with self.assertRaisesRegex(RuntimeError, "ended before it answered"):
                sql("SELECT 0;")
            self.assertEqual(sql("SELECT 1;"), "one")
        self.assertEqual(log.read_text().count("opened"), 2)

    def test_a_late_answer_is_never_used_for_the_next_read(self):
        cluster, _ = self.cluster("'SELECT 1;') echo one;; 'SELECT 9;') sleep 1; echo late;;")
        with cluster.kept_reads("game_session_service") as sql:
            with self.assertRaisesRegex(RuntimeError, "did not answer in time"):
                sql("SELECT 9;", timeout=0.2)
            self.assertEqual(sql("SELECT 1;"), "one")


class FakeOperators:
    """World's registration owner in memory."""

    def __init__(self, events):
        self.events, self.rows, self.lose_reply, self.keep_active = events, [], False, False
        self.arriving = []  # Registrations World has received and not yet committed.

    def read_registration(self, wanted=""):
        rows = [row for row in self.rows if wanted in ("", row["digest"])]
        return dict(rows[-1]) if rows else None

    def register(self, artifact):
        self.events.append("register")
        self.rows.append({"revision": len(self.rows) + 1, "digest": wire.digest(artifact), "revoked": False,
                          "artifact": artifact})
        if self.lose_reply:
            raise state.OutcomeUnknown("lost")

    def revoke(self, revision, wanted):
        self.events.append("revoke")
        self.arriving, arrived = [], self.arriving
        for artifact in arrived:
            self.rows.append({"revision": len(self.rows) + 1, "digest": wire.digest(artifact), "revoked": False,
                              "artifact": artifact})
        if not any((row["revision"], row["digest"]) == (revision, wanted) for row in self.rows):
            raise owners.NotApplied("no such registration")
        if not self.keep_active:
            self.rows[revision - 1]["revoked"] = True
        if self.lose_reply:
            raise state.OutcomeUnknown("lost")


class RegistrationTest(unittest.TestCase):
    def setUp(self):
        self.events = []
        self.journal = state.Journal(private_temporary(self))
        self.operators = FakeOperators(self.events)
        self.world = [{"metadata": {}}]
        self.registration = registrations.Registration(
            SimpleNamespace(items=lambda *_: self.world), self.operators, self.journal, sleep=self.wait)

    def wait(self, seconds):
        self.assertGreater(seconds, owners.REGISTER_SECONDS)
        self.events.append("wait")

    def register(self, raw):
        return self.registration.register(raw, wire.digest(raw))

    def test_revoke_is_read_back_and_only_a_newer_artifact_restores(self):
        self.register(b"one")
        self.registration.revoke_before_change()
        self.registration.revoke_before_change()
        self.assertEqual(self.events, ["register", "revoke"])
        with self.assertRaisesRegex(RuntimeError, "was revoked"):
            self.register(b"one")
        self.assertEqual(self.register(b"two")["revision"], 2)

    def test_lost_replies_are_read_back_and_not_repeated(self):
        self.operators.lose_reply = True
        self.register(b"one")
        self.registration.revoke_before_change()
        self.assertEqual(self.events, ["register", "revoke"])
        self.assertEqual(self.journal.registration["state"], "REVOKED")

    def test_an_unrevoked_registration_blocks_the_change(self):
        self.register(b"one")
        self.operators.keep_active = True
        with self.assertRaisesRegex(RuntimeError, "nothing changed"):
            self.registration.revoke_before_change()
        with self.assertRaisesRegex(RuntimeError, "still active"):
            self.register(b"two")

    def test_crash_after_sending_still_revokes(self):
        self.operators.register(b"one")
        self.journal.registration = {"revision": 0, "digest": wire.digest(b"one"), "state": "SENT"}
        self.registration.revoke_before_change()
        self.assertEqual(self.events, ["register", "revoke"])

    def test_a_registration_that_arrives_late_is_revoked_too(self):
        self.register(b"one")
        self.registration.revoke_before_change()
        self.journal.registration = {"revision": 0, "digest": wire.digest(b"two"), "state": "SENT"}
        self.operators.arriving = [b"two"]
        self.registration.revoke_before_change()
        self.assertEqual(self.events[2:], ["wait", "revoke", "revoke"])
        self.assertEqual([row["revoked"] for row in self.operators.rows], [True, True])
        self.assertEqual((self.journal.registration["revision"], self.journal.registration["state"]), (2, "REVOKED"))

    def test_a_first_registration_that_never_arrived_leaves_nothing_to_revoke(self):
        self.journal.registration = {"revision": 0, "digest": wire.digest(b"one"), "state": "SENT"}
        self.registration.revoke_before_change()
        self.assertEqual(self.events, ["wait", "revoke"])
        self.assertIsNone(self.journal.registration)

    def test_a_world_pod_that_is_ending_still_counts(self):
        self.register(b"one")
        self.world = [{"metadata": {"deletionTimestamp": "now"}}]
        with (patch.object(registrations, "wait_until", side_effect=RuntimeError("the old World Pod")) as waits,
              self.assertRaisesRegex(RuntimeError, "old World Pod")):
            self.registration.revoke_before_change()
        ended = waits.call_args.args[0]
        self.assertFalse(ended())
        self.world = []
        self.assertTrue(ended())

    def test_no_world_process_means_nothing_is_served(self):
        self.register(b"one")
        self.world = []
        self.registration.revoke_before_change()
        self.assertEqual(self.events, ["register"])


class ObservedCluster:
    """Live facts of a healthy installation, shaped like the Kubernetes API."""

    cluster_uid, namespace_uid = A, B
    scope = SimpleNamespace(node_uid=C)

    def __init__(self, keys):
        self.keys, self.changes, self.nonempty = keys, {}, None
        self.uids = {name: (str(uuid4()), str(uuid4()), sha256(name.encode()).hexdigest())
                     for name in (*layout.SERVICES, *layout.BACKING)}
        self.volumes = {name: (str(uuid4()), str(uuid4())) for name in layout.BACKING}

    def pod_of(self, name):
        deployment, pod, container = self.uids[name]
        image = f"docker.io/library/x@sha256:{sha256(b'image' + name.encode()).hexdigest()}"
        return (
            {"metadata": {"name": name, "uid": deployment, "generation": 3},
             "spec": {"replicas": 1, "template": {"spec": {"containers": [{"name": name, "image": image}]}}}},
            {"metadata": {"name": name + "-x", "uid": pod},
             "status": {"containerStatuses": [{"containerID": "containerd://" + container}]}})

    def items(self, kind, _selector=None):
        assert kind == "deployments"
        return [{"metadata": {"name": name}} for name in (*self.uids, *self.changes.get("extra", ()))]

    def get(self, kind, name):
        backing = name.removesuffix("-data").removeprefix("playable-dev-")
        pv, pvc = self.volumes[backing]
        if kind == "pvc":
            return {"metadata": {"uid": pvc}, "spec": {"volumeName": f"playable-dev-{backing}"}, "status": {"phase": "Bound"}}
        return {"metadata": {"uid": pv, "name": f"playable-dev-{backing}"}, "status": {"phase": "Bound"}, "spec": {
            "claimRef": {"uid": pvc}, "local": {"path": f"{layout.NODE_DATA}/{backing}"},
            "persistentVolumeReclaimPolicy": "Retain"}}

    def sql(self, _database, statement):
        if "pg_control_system" in statement:
            return migration.disposition("77", "88")
        if "flyway" in statement:
            return "[1, 1, true]"
        return "1" if self.nonempty and self.nonempty in statement else "0"

    def node_stat(self, *names, style="%d:%i:%u:%g:%a"):
        return ["1:2" if style == "%d:%i" else f"1:{len(name)}:999:999:700" for name in names]

    def exec(self, name, *command, body=None):
        files = self.keys.redis_files(name, base_config()) if name in layout.REDIS else {}
        if command[0] == "sha256sum":
            return "".join(f"{sha256(files.get(Path(p).name, b'manifest')).hexdigest()}  {p}\n" for p in command[1:])
        verb = command[command.index("--user") + 2:]
        if verb == ("INFO", "server"):
            run_id = self.changes.get("run_id", sha256(name.encode()).hexdigest()[:40])
            return f"# Server\r\nredis_version:8.12.0\r\nredis_build_id:abc123\r\nrun_id:{run_id}\r\n"
        if verb == ("INFO", "replication"):
            return {"redis-cache": "role:master\nconnected_slaves:0\n", "redis-coord": "role:master\nconnected_slaves:1\n",
                    "redis-coord-replica": "role:slave\nmaster_host:redis-coord\nmaster_link_status:up\n"}[name]
        if verb[:2] == ("CONFIG", "GET"):
            settings = {**dict(expected_installed_configuration()), **self.changes.get("config", {})}
            return "".join(f"{key}\n{value}\n" for key, value in settings.items())
        assert verb == ("ACL", "GETUSER", "coord_ops_ro")
        return "flags\non\n"


class ObservationTest(unittest.TestCase):
    def setUp(self):
        self.cluster = ObservedCluster(shared_keys())

    def observe(self):
        raw, digest = registrations.observe(self.cluster, shared_keys(), base_config(), installation_id=D, artifact_id=E)
        self.assertEqual(digest, wire.digest(raw))
        return json.loads(raw)

    def test_artifact_has_exactly_the_fields_world_accepts(self):
        def shape(value):
            if isinstance(value, dict):
                return {key: shape(child) for key, child in value.items()}
            return "list" if isinstance(value, list) else type(value).__name__

        mine, java = self.observe(), json.loads(JAVA_ARTIFACT.read_text())
        self.assertEqual({k: shape(v) for k, v in mine.items()}, {k: shape(v) for k, v in java.items()})
        self.assertEqual([row["name"] for row in mine["deployments"]],
                         [row["name"] for row in java["deployments"] if row["name"] != "minio"])
        self.assertEqual({row["familyId"]: (row["state"], row.get("storeState"), row.get("gapId"), sorted(row))
                          for row in mine["families"]},
                         {row["familyId"]: (row["state"], row.get("storeState"), row.get("gapId"), sorted(row))
                          for row in java["families"]})
        self.assertEqual([row["familyId"] for row in mine["families"]], [row["familyId"] for row in java["families"]])
        self.assertEqual(mine["issuerCohort"]["layout"], java["issuerCohort"]["layout"])

    def test_a_wrong_installation_is_refused(self):
        for change, message in (
            ({"extra": ["logging-admin-service"]}, "another workload"),
            ({"config": {"appendfsync": "no"}}, "another configuration"),
            ({"run_id": "short"}, "exact run ID"),
        ):
            self.cluster.changes = change
            with self.subTest(message=message), self.assertRaisesRegex(RuntimeError, message):
                self.observe()
        self.cluster.changes = {}
        for table in ("actor_active_conditions", "gameplay_command"):
            self.cluster.nonempty = table
            with self.subTest(table=table), self.assertRaisesRegex(RuntimeError, "is not empty"):
                self.observe()

    def test_a_restart_during_observation_is_refused(self):
        original, calls = self.cluster.pod_of, []

        def moving(name):
            live, pod = original(name)
            calls.append(name)
            pod["status"]["containerStatuses"][0]["containerID"] += "" if len(calls) < 12 else "0"
            return live, pod

        with patch.object(self.cluster, "pod_of", moving), self.assertRaisesRegex(RuntimeError, "changed while"):
            self.observe()


class AttestorTest(unittest.TestCase):
    def setUp(self):
        self.folder = private_temporary(self)
        (self.folder / "owner/initial-account").mkdir(mode=0o700, parents=True)
        self.keys = shared_keys()
        self.cohort = json.loads(JAVA_ARTIFACT.read_text())["issuerCohort"]
        self.binding = attestor.binding_of(self.cohort)
        self.owner = {"originalRequestId": A, "accountId": B}
        self.target = {"workloadNamespace": layout.NAMESPACE, "tenantGameplayTag": "t", "playableStateNamespaceId": D}
        self.cluster = SimpleNamespace(folder=self.folder, kept_reads=lambda _database: nullcontext(self.sql))
        self.current, self.statements = dict(self.binding), []

    def sql(self, statement, **_options):
        self.statements.append(statement)
        return "row"

    @contextmanager
    def serving(self):
        journal = SimpleNamespace(registration={"digest": SHA})
        grants = [{"accountId": account, "tenantId": C, "playableStateNamespaceId": D} for account in (B, E)]
        with (
            patch.object(attestor, "current_binding", lambda *_: self.current),
            patch.object(attestor, "decode_original_initial_account", lambda _raw: (self.owner, self.target, {})),
            redirect_stdout(io.StringIO()),
            attestor.serve_initial_account(self.cluster, self.keys, None, journal, grants) as serving,
        ):
            yield serving

    def ask(self, **changes):
        now = attestor.InstalledInitialAccountAttestor.serve.__globals__["_now_millis"]()
        challenge = {
            **self.binding, "schema": "firemud-playable-dev-initial-account-barrier-observation-request/v1",
            "owner": self.owner, "target": self.target, "observationNonce": "n" * 43,
            "observationIssuedAtEpochMillis": now, "observationExpiresAtEpochMillis": now + 9000, **changes}
        with socket.socket(socket.AF_UNIX) as client:
            client.settimeout(10)
            client.connect(str(self.folder / "owner/initial-account/coordination.sock"))
            client.sendall(wire.canonical(challenge) + b"\n")
            return client.makefile("rb").readline()

    def test_only_this_installations_key_signs_the_exact_current_read(self):
        with self.serving():
            reply = json.loads(self.ask())
        payload = base64.b64decode(reply["payloadBase64"])
        self.keys.attestor().public_key().verify(
            base64.b64decode(reply["signatureBase64"]), payload, padding.PKCS1v15(), hashes.SHA256())
        signed = json.loads(payload)
        self.assertEqual((reply["schema"], reply["keyId"], signed["schema"]), (
            "firemud-playable-dev-initial-account-barrier-observation-response/v1", "playable_dev_initial_account",
            "firemud.gs.protected-initial-account-barrier-read/v1"))
        trust = (self.folder / "owner/initial-account/trust.json").read_bytes()
        self.assertEqual(set(json.loads(trust)), {"schema", "attestorKeyId", "attestorPublicKeySpkiBase64"})
        self.assertEqual((self.folder / "owner/initial-account/expected-digest").read_text(), wire.digest(trust) + "\n")

    def test_fixture_wire_and_changed_facts_get_no_signature(self):
        with self.serving(), patch("sys.stderr", io.StringIO()):
            self.assertEqual(self.ask(schema="firemud-kind-initial-account-barrier-observation-request/v1"), b"")
            self.assertEqual(self.ask(acceptedAttestationDigest=SHA), b"")
            self.assertEqual(self.ask(owner={**self.owner, "accountId": C}), b"")
            self.current = {**self.binding, "coordOpsRoAclDigest": SHA}
            self.assertEqual(self.ask(), b"")

    def test_each_registered_player_has_one_request_of_its_own_and_nobody_else_any(self):
        with self.serving(), patch("sys.stderr", io.StringIO()):
            self.assertNotEqual(self.ask(), b"")
            self.owner = {"originalRequestId": C, "accountId": B}
            self.assertEqual(self.ask(), b"")  # Another request of the first player.
            self.statements.clear()
            self.owner = {"originalRequestId": D, "accountId": E}
            self.assertNotEqual(self.ask(), b"")
            self.assertTrue(self.statements and all(f"\\set account '{E}'" in row for row in self.statements))
            self.owner = {"originalRequestId": A, "accountId": B}
            self.assertNotEqual(self.ask(), b"")
            self.statements.clear()
            self.owner = {"originalRequestId": A, "accountId": A}
            self.assertEqual(self.ask(), b"")
            self.assertEqual(self.statements, [])
        with self.assertRaisesRegex(RuntimeError, "account once"):
            attestor.FirstWalkInitialAccountAttestor(self.cluster, [], None, "k", None, None, None)

    def test_one_play_is_checked_in_full_when_it_starts_and_ends(self):
        checks = []

        def binding(*_args):
            checks.append("binding")
            return self.current

        with self.serving() as serving, patch.object(serving, "read_current_binding", binding):
            with serving.play():
                first = len(checks), self.ask(), len(self.statements)
                for _ in range(4):
                    self.assertNotEqual(self.ask(), b"")
                self.assertNotEqual(first[1], b"")
                self.assertEqual((first[0], len(checks)), (1, 2))  # At the start, then for the first answer only.
                self.assertEqual(len(self.statements), first[2] + 4)
            self.assertEqual(len(checks), 4)
            with self.assertRaisesRegex(RuntimeError, "changed"), serving.play():
                self.assertNotEqual(self.ask(), b"")
                self.current = {**self.binding, "coordOpsRoAclDigest": SHA}
            with self.assertRaisesRegex(RuntimeError, "installation changed"), serving.play():
                self.fail("played on another installation")

    def test_a_failed_play_is_not_followed_by_another(self):
        with self.serving() as serving:
            with self.assertRaisesRegex(ValueError, "refused"), serving.play():
                raise ValueError("refused")
            with self.assertRaisesRegex(RuntimeError, "did not close"), serving.play():
                self.fail("played after a failure")

    def test_a_play_typed_by_hand_is_checked_in_full_and_may_come_at_any_time(self):
        checks, asked = [], []

        def binding(*_args):
            checks.append("binding")
            return self.current

        def stopped(_seconds):
            """Two players play in one check window; later the first one comes back with a new request."""
            before, step = len(checks), len(asked)
            if step == 3:
                return True
            if step == 1:
                self.owner = {"originalRequestId": D, "accountId": E}
            if step == 2:
                self.owner = {"originalRequestId": C, "accountId": B}
            self.assertNotEqual(self.ask(), b"")
            self.assertNotEqual(self.ask(), b"")
            asked.append(len(checks) - before)
            if step == 1:
                serving._last_answer -= attestor._QUIET_SECONDS
            return False

        with self.serving() as serving, patch.object(serving, "read_current_binding", binding):
            serving.keep_answering(stopped)
            self.assertEqual(asked, [1, 1, 1])  # One complete check for each player's first answer.
            self.assertEqual(len(checks), 3 + 2 * 3)  # And one at each start; each end checks the answers too.
            receipt = json.loads((self.folder / RECEIPT).read_text())
            self.assertEqual(len(receipt["windows"]), 1)  # However long the game stays open.
            with self.assertRaisesRegex(RuntimeError, "installation changed"):
                self.current = {**self.binding, "coordOpsRoAclDigest": SHA}
                serving.keep_answering(stopped)

    def test_a_new_request_may_come_as_soon_as_the_next_window_is_open(self):
        """The first moment another thread can ask is when the window opens; nothing may be reset after that."""
        with self.serving() as serving:
            with serving.play(new_players=True):
                self.assertNotEqual(self.ask(), b"")
            serving._last_answer -= attestor._QUIET_SECONDS
            opening = serving.window.open

            def opened_window():
                opening()
                self.assertEqual(serving._answered, {})
                self.assertLess(time.monotonic() - serving._last_answer, attestor._QUIET_SECONDS)

            with patch.object(serving.window, "open", opened_window), serving.play(new_players=True):
                self.owner = {"originalRequestId": C, "accountId": B}
                self.assertNotEqual(self.ask(), b"")
                self.assertNotEqual(self.ask(), b"")

    def test_a_player_who_left_may_come_back_in_the_same_window(self):
        with self.serving() as serving, patch("sys.stderr", io.StringIO()):
            with serving.play(new_players=True):
                self.assertNotEqual(self.ask(), b"")
                self.owner = {"originalRequestId": C, "accountId": B}
                self.assertNotEqual(self.ask(), b"")
                self.assertNotEqual(self.ask(), b"")
            with serving.play():
                self.assertNotEqual(self.ask(), b"")
                self.owner = {"originalRequestId": D, "accountId": B}
                self.assertEqual(self.ask(), b"")  # A play of the walk itself keeps to one request.

    def test_a_trust_file_that_was_cut_off_is_written_again(self):
        real, trust = attestor.write_private, self.folder / "owner/initial-account/trust.json"

        def cut_off(path, contents):
            real(path, contents[:10])
            raise OSError("disk full")

        with patch.object(attestor, "write_private", cut_off), self.assertRaises(OSError), self.serving():
            self.fail("served without a trust file")
        self.assertFalse(trust.exists())
        attestor.require_no_fixture_owner(self.folder)
        with self.serving():
            self.assertEqual(trust.stat().st_mode & 0o777, 0o444)
        self.assertEqual({entry.name for entry in trust.parent.iterdir()} - {"coordination.sock", "expected-digest"},
                         {"trust.json"})

    def test_restarted_signer_keeps_its_trust_and_refuses_another(self):
        with self.serving():
            pass
        trust = self.folder / "owner/initial-account/trust.json"
        before = trust.read_bytes()
        with self.serving():
            self.assertEqual(trust.read_bytes(), before)
        attestor.require_no_fixture_owner(self.folder)
        trust.unlink()
        trust.write_bytes(b'{"schema":"firemud-kind-initial-account-barrier-observation-trust/v1"}')
        with self.assertRaisesRegex(RuntimeError, "fixture trust"):
            attestor.require_no_fixture_owner(self.folder)
        with self.assertRaisesRegex(RuntimeError, "another key"), self.serving():
            self.fail("fixture key accepted")
        (trust.parent / "issuer-private.pem").write_bytes(b"x")
        with self.assertRaisesRegex(RuntimeError, "foreign files"):
            attestor.require_no_fixture_owner(self.folder)


class OpenForPlayersTest(unittest.TestCase):
    def setUp(self):
        self.folder, self.ports = private_temporary(self), []
        self.keys = SimpleNamespace(root=self.folder / "keys", sign_in=lambda person: (person + "@x", f"secret-of-{person}"))
        self.cluster = SimpleNamespace(folder=self.folder)
        with socket.socket() as probe:
            probe.bind(("127.0.0.1", 0))
            self.free = probe.getsockname()[1]

    def server(self, port=None):
        port = port or self.free
        return opened.LocalPort("The page", port, lambda: [
            sys.executable, "-m", "http.server", str(port), "--bind", "127.0.0.1"], self.folder / "log", cwd=self.folder)

    def test_a_port_that_ended_is_opened_again_and_stops_with_the_tool(self):
        port = self.server()
        self.addCleanup(port.stop)
        port.start()
        first = port._process
        port.keep()
        self.assertIs(port._process, first)
        first.kill()
        first.wait()
        port.keep()
        self.assertTrue(port._answers())
        port.stop()
        self.assertFalse(port._answers())

    def test_a_port_waits_for_a_replaced_pod_but_not_for_ever(self):
        port = self.server()
        self.addCleanup(port.stop)
        port.start()
        command = port._command

        def unready():
            raise RuntimeError("The tcp-proxy-service Pod is not the ready one")

        port._process.kill()
        port._process.wait()
        port._command = unready
        self.assertFalse(port.keep())
        self.assertFalse(port.keep())
        self.assertFalse(port._answers())
        port._command = command
        self.assertTrue(port.keep())
        self.assertTrue(port.keep())
        self.assertTrue(port._answers())
        port._process.kill()
        port._process.wait()
        port._command = unready
        port.keep()
        port._ended -= opened._REOPEN_SECONDS
        self.assertRaisesRegex(RuntimeError, "not the ready one", port.keep)

    def test_a_port_in_use_or_a_program_that_ends_is_named(self):
        with socket.socket() as taken:
            taken.bind(("127.0.0.1", 0))
            taken.listen()
            with self.assertRaisesRegex(RuntimeError, "is in use.*The page"):
                self.server(taken.getsockname()[1]).start()
        broken = opened.LocalPort("The page", self.free, lambda: [sys.executable, "-c", ""], self.folder / "log")
        with self.assertRaisesRegex(RuntimeError, "did not open port"):
            broken.start()

    def test_the_start_rooms_are_given_up_after_the_ports_open_and_before_any_answer(self):
        self.open(lambda _stopped: self.ports.append("answering"), before_play=lambda: self.ports.append("given up"))
        self.assertEqual(self.ports[:4], ["start Telnet", "start The Gateway", "given up", "answering"])
        self.ports.clear()

        def taken(_folder):
            return SimpleNamespace(port=5173, start=Mock(side_effect=RuntimeError("in use")), stop=lambda: None)

        with patch.object(opened, "instructions", lambda *_: ""), self.assertRaisesRegex(RuntimeError, "in use"):
            self.open(lambda _stopped: None, taken, before_play=lambda: self.ports.append("given up"))
        self.assertNotIn("given up", self.ports)

    def open(self, answering, page=lambda _folder: None, **options):
        shown = []

        def pod_port(_cluster, _deployment, name, _port):
            port = SimpleNamespace(start=lambda: self.ports.append(f"start {name}"), keep=lambda: None,
                                   stop=lambda: self.ports.append(f"stop {name}"))
            return port

        with patch.object(opened, "pod_port", pod_port):
            opened.keep_open(self.cluster, self.keys, SimpleNamespace(keep_answering=answering),
                             out=shown.append, page=page, **options)
        return "\n".join(shown)

    def test_the_screen_never_shows_a_password_and_ctrl_c_closes_everything(self):
        def answering(stopped):
            self.assertFalse(stopped(0))
            lines = (self.folder / "sign-ins.txt").read_text()
            self.assertEqual(lines, "LOGIN player@x secret-of-player\n"
                                    "LOGIN second-player@x secret-of-second-player\n")
            self.assertEqual((self.folder / "sign-ins.txt").stat().st_mode & 0o777, 0o600)
            os.kill(os.getpid(), signal.SIGINT)
            self.assertTrue(stopped(5))

        shown = self.open(answering)
        self.assertNotIn("secret-of", shown)
        self.assertIn("npm ci", shown)
        self.assertEqual(self.ports, ["start Telnet", "start The Gateway", *["stop The Gateway", "stop Telnet"] * 2])
        self.assertFalse((self.folder / "sign-ins.txt").exists())
        self.assertIs(signal.getsignal(signal.SIGINT), signal.default_int_handler)

    def test_the_browser_instructions_use_the_configured_origin(self):
        sign_ins = self.folder / "sign-ins.txt"
        local = opened.instructions(self.keys, sign_ins, object())
        self.assertIn("Browser: open http://localhost:5173/play,", local)
        self.assertIn("npm ci", opened.instructions(self.keys, sign_ins, None))

        for page in (None, object()):
            with self.subTest(page=page):
                public = opened.instructions(self.keys, sign_ins, page, "https://game.example:8443")
                self.assertIn("Browser: open https://game.example:8443/play,", public)
                self.assertNotIn("http://localhost:5173/play", public)
                self.assertNotIn("npm ci", public)

    def test_the_shown_commands_work_in_a_folder_with_a_space(self):
        text = opened.instructions(SimpleNamespace(root=Path("/tmp/first walk/keys")), Path("/tmp/first walk/s.txt"), None)
        shown = text.replace("\\\n", " ").splitlines()
        self.assertIn(["cat", "/tmp/first walk/s.txt"], [shlex.split(line) for line in shown if "cat " in line])
        (telnet,) = (shlex.split(line) for line in shown if "openssl" in line)
        self.assertEqual(telnet[telnet.index("-CAfile") + 1:], ["/tmp/first walk/keys/workload-ca/ca.crt"])

    def test_a_failed_check_closes_everything_too(self):
        def answering(_stopped):
            raise RuntimeError("Coordination Redis restarted")

        with self.assertRaisesRegex(RuntimeError, "Redis restarted"):
            self.open(answering)
        self.assertEqual(self.ports[-1], "stop Telnet")
        self.assertFalse((self.folder / "sign-ins.txt").exists())


class InteractivePagePortTest(unittest.TestCase):
    def test_only_private_play_opens_the_local_page(self):
        folder = Path("/not-used-by-fake-ports")
        cluster = SimpleNamespace(folder=folder)
        stop = threading.Event()
        stop.set()
        for origin in (None, "https://game.example:8443"):
            with self.subTest(origin=origin):
                telnet, gateway, web = object(), object(), object()
                page = Mock(return_value=web)
                with patch.object(opened, "PublicAddress", return_value=SimpleNamespace(origin=origin)), \
                     patch.object(opened, "pod_port", side_effect=[telnet, gateway]), \
                     patch.object(opened, "_open_ports", return_value=nullcontext(None)) as open_ports, \
                     patch.object(Path, "unlink"):
                    opened.keep_open(cluster, None, None, signals=lambda: nullcontext(stop),
                                     page=page, out=lambda _: None)
                expected_ports = [telnet, gateway, web] if origin is None else [telnet, gateway]
                open_ports.assert_called_once_with(cluster, expected_ports, stop, public=origin is not None)
                if origin is None:
                    page.assert_called_once_with(folder)
                else:
                    page.assert_not_called()


class LoopbackOperatorTest(unittest.TestCase):
    def test_real_mutual_tls_and_no_blind_repeat(self):
        try:
            import grpc
        except ImportError:
            self.skipTest("grpcio is not installed")
        from concurrent.futures import ThreadPoolExecutor

        keys, seen = shared_keys(), []

        def handle(request, context):
            seen.append((request, context.auth_context()["x509_subject_alternative_name"]))
            if request == b"lost":
                context.abort(grpc.StatusCode.UNAVAILABLE, "secret text")
            if request == b"denied":
                context.abort(grpc.StatusCode.PERMISSION_DENIED, "secret text")
            return b"ok:" + request

        server = grpc.server(ThreadPoolExecutor(1))
        server.add_generic_rpc_handlers((grpc.method_handlers_generic_handler("t.T", {
            "Go": grpc.unary_unary_rpc_method_handler(handle)}),))
        leaf = f"leaf/firemud-grpc-{layout.WORLD}"
        port = server.add_secure_port("127.0.0.1:0", grpc.ssl_server_credentials(
            [(keys.read(f"{leaf}/tls.key"), keys.read(f"{leaf}/tls.crt"))], keys.read("operator-ca/ca.crt"), True))
        server.start()
        self.addCleanup(lambda: server.stop(None).wait())
        self.assertEqual(owners.call(port, keys, "t.T/Go", b"x", timeout=10), b"ok:x")
        self.assertEqual(seen[0][1], [layout.OPERATOR_URI.encode()])
        with self.assertRaises(state.OutcomeUnknown) as lost:
            owners.call(port, keys, "t.T/Go", b"lost", timeout=10)
        with self.assertRaises(owners.Refused) as denied:
            owners.call(port, keys, "t.T/Go", b"denied", timeout=10)
        self.assertEqual(len(seen), 3)
        self.assertNotIn("secret text", str(lost.exception) + str(denied.exception))


class FakeInstallCluster:
    cluster_uid, namespace_uid = A, B

    def __init__(self, folder, events, before_change):
        self.folder, self.events, self._before = folder, events, before_change
        self.target, self.attempted, self.databases, self.lost = None, set(), False, set()
        self.ended, self.world_active = set(), False
        self.scope, self.moved = None, False

    def apply(self, objects, *, force=False):
        self._before()
        self.events.append("apply " + ",".join(sorted({row["kind"] for row in objects})))
        for row in objects:
            if row["metadata"]["name"] == "playable-dev-target":
                self.target = row

    def change(self, verb, *_args, **_kwargs):
        self._before()
        self.events.append(verb)

    def read(self, *_args, **_kwargs):
        return ""

    def follow_node_address(self):
        if self.moved:
            self.moved = False
            self.change("follow the node")

    def render_overlay(self):
        return [{"kind": "Overlay", "metadata": {"name": "overlay"}}]

    def get(self, kind, name):
        if name == "kube-root-ca.crt":
            return {"data": {"ca.crt": "api ca"}}
        return self.target if name == "playable-dev-target" else {"metadata": {"uid": A}, "spec": {"template": {"spec": {
            "containers": [{"image": "x@" + SHA}]}}}}

    def find(self, _kind, name):
        return self.target if name == "playable-dev-target" else None

    def first_walk_up(self, _name):
        return True

    def start(self, *names):
        for name in names:
            self._before()
            self.events.append("start " + name)

    def stop(self, *names):
        for name in names:
            self._before()
            self.events.append("stop " + name)

    def sql(self, _database, statement):
        if "FROM world_instance" in statement:
            return str(int(self.world_active))
        if "start_session_operator_attempt" in statement:
            for state_name, operations in (("LOST", self.lost), ("ENDED", self.ended), ("PENDING", self.attempted)):
                if any(f"'first-walk-launch-{value}'" in statement for value in operations):
                    return state_name
            return ""
        return json.dumps({"pointers": [[layout.WORLD_SLUG, layout.REALM_SLUG, "OPEN", True]], "issuers": 1, "realm": [D]})


class FakeServiceOperators(FakeOperators):
    def __init__(self, events, cluster):
        super().__init__(events)
        self.cluster, self.fail_after, self.refuse_players = cluster, None, False
        self.refuse_content = False
        self.browser_open = False

    def _event(self, name, value):
        self.events.append(name)
        if self.fail_after == name:
            self.fail_after = None
            raise state.OutcomeUnknown(name)
        return value

    def register_person(self, person):
        return self._event(person, {"creator": B, "player": E, "second-player": A}[person])

    def read_creator_terms(self, _creator):
        return self._event("read terms", {**TERMS, "document": b"Your terms.", "documentDigest": SHA,
                                          "creatorPartyId": C, "adultStatementDigest": SHA})

    def accept_creator_terms(self, _terms):
        return self._event("accept terms", {"creatorPartyId": C, "evidenceId": D})

    def create_tenant(self, _creator, party):
        assert party == C
        return self._event("tenant", b"draft-request")

    def create_initial_draft(self, _request):
        return self._event("draft", draft_receipt())

    def deliver(self, _receipt):
        return self._event("deliver", b"identity")

    def prepare(self, _receipt, content):
        if self.refuse_content:
            self.refuse_content = False
            raise owners.ContentRefused("room schoolroom: name is missing")
        self.prepared = content
        return self._event("prepare", (prepared_draft(json.loads(content)), SHA))

    def commit(self, _receipt, content, _digest):
        assert content == self.prepared
        return self._event("commit", A)

    def publish(self, _receipt):
        return self._event("publish", A)

    def claim_launch(self, _receipt, operation, _request):
        self.claimed = operation
        return self._event("claim", {"outcome": "HELD", "validBefore": 1})

    def launch(self, operation):
        self.cluster.attempted.add(operation)
        self.launched = operation
        return self._event("launch", {"operation": operation})

    def read_browser_admission(self):
        return {"open": self.browser_open, "fence": 4, "quarantineUntil": 1}

    def open_browser_admission(self, fence):
        assert fence == 4
        self.browser_open = True
        return self._event("open browser", {"open": True, "fence": 4, "quarantineUntil": 1})

    def assign_character(self, person, account, name):
        assert (account, name) == {"player": (E, "Ash"), "second-player": (A, "Bryn")}[person]
        if self.refuse_players:
            self.refuse_players = False
            raise owners.PlayerNotEligible("not joined")
        self.journal.operation(f"assignment-{person}")
        return self._event(f"assign {person}", {"character": "x"})


def example_world():
    return json.loads(world_content.EXAMPLE.read_bytes())


def prepared_draft(content):
    return wire.canonical({"world": {"sourceDigest": world_content.source_digest(content)}})


TERMS = {
    "operatorLegalIdentity": "Example Person", "operatorIdentityVersion": 1, "publicationEvidenceReference": "file 1",
    "noticeEvidenceReference": "file 2", "effectiveAt": "2026-01-31T00:00:00Z", "adultStatement": "I am an adult.",
    "adultStatementPolicyReference": "policy 1", "adultStatementPolicyVersion": 1,
}
FULL_ORDER = [
    "keys", "create cluster", "images", "apply ConfigMap,Secret", "apply ConfigMap,Secret", "apply Overlay", "patch",
    "migrate", "start postgres", "create databases", *(f"start {name}" for name in layout.REDIS), "coordination",
    f"start {layout.ACCOUNT}", f"start {layout.GAME_DESIGN}", "signer", "creator", "read terms", "accept terms",
    "player", "second-player", "coordination", "tenant", "draft", "apply ConfigMap",
    f"start {layout.WORLD}", f"start {layout.ENTITY}", f"start {layout.AUTOMATION}", f"start {layout.GAME_LOGIC}",
    "deliver", "prepare", "commit", "publish", f"start {layout.GAME_SESSION}", "command operator",
    "coordination", "register",
    "coordination", "claim", "launch", "revoke", f"start {layout.GATEWAY}", f"start {layout.TCP_PROXY}",
    "coordination", "register", "open browser", "coordination", "join player", "join second-player",
    "coordination", "assign player", "assign second-player", "coordination", "walk",
]


class PublishWorldTest(unittest.TestCase):
    def setUp(self):
        temporary = tempfile.TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.folder = Path(temporary.name)
        self.path = self.folder / "revision.json"
        self.path.write_bytes(world_content.EXAMPLE.read_bytes())
        self.options = installer.arguments(["publish-world", "--folder", str(self.folder),
                                            "--world-content", str(self.path)])
        self.events, self.requests = [], []
        self.cluster = FakeInstallCluster(self.folder, self.events, self.fail)
        self.operators = FakeServiceOperators(self.events, self.cluster)
        self.operators.create_initial_draft = self.draft
        journal = state.Journal(self.folder)
        journal.finish_together({"assignment": {}, "draft": {"receipt": draft_receipt().hex()},
                                 "launch": {"operation": C}, "publish": {"releaseDigest": SHA}})
        self.original = (self.folder / "journal.json").read_bytes()

    def draft(self, request):
        self.requests.append(request)
        fields = wire.unframe(draft_receipt(), 26)
        fields[1], fields[3], fields[4] = request, E, "10"
        return self.operators._event("draft", wire.frame(*fields))

    def publish(self):
        tool = installer.FirstWalkInstall(self.folder, self.options, out=lambda _: None)
        tool.cluster = self.cluster
        with patch.object(owners, "Operators", return_value=self.operators):
            tool.publish_world()
        self.assertEqual((self.folder / "journal.json").read_bytes(), self.original)

    def test_lost_replies_resume_the_same_order_without_changing_the_live_journal(self):
        for step in ("draft", "deliver", "prepare", "commit", "publish"):
            self.operators.fail_after = step
            with self.assertRaisesRegex(state.OutcomeUnknown, step):
                self.publish()
            self.options.world_content = None
        self.publish()
        self.publish()
        self.assertEqual(self.requests[0], self.requests[1])
        request = wire.unframe(self.requests[0], 26)
        self.assertEqual(request[-1].decode(), D)
        self.assertEqual(request[21].decode(), D)
        self.assertEqual(self.events, ["draft", "draft", "deliver", "deliver", "prepare", "prepare",
                                      "commit", "commit", "publish", "publish"])
        self.assertEqual(state.Journal(self.folder / "successor").state("publish"), "DONE")
        self.path.write_bytes(b"{}")
        self.options.world_content = self.path
        with self.assertRaisesRegex(RuntimeError, "not the world"):
            self.publish()

    def test_content_can_be_corrected_only_before_commit(self):
        self.operators.refuse_content = True
        with self.assertRaisesRegex(RuntimeError, "Correct the file"):
            self.publish()
        self.path.write_bytes(self.path.read_bytes() + b" ")
        self.publish()
        self.assertEqual(self.events, ["draft", "deliver", "prepare", "commit", "publish"])

    def test_only_play_after_startup_can_share_with_one_publisher(self):
        with state.install_lock(self.folder) as allow:
            with self.assertRaises(RuntimeError), state.install_lock(self.folder, publishing=True):
                self.fail()
            allow()
            with (
                state.install_lock(self.folder, publishing=True),
                self.assertRaises(RuntimeError),
                state.install_lock(self.folder, publishing=True),
            ):
                self.fail()
            with self.assertRaises(RuntimeError), state.install_lock(self.folder):
                self.fail()
        with (
            state.install_lock(self.folder, publishing=True),
            self.assertRaises(RuntimeError),
            state.install_lock(self.folder),
        ):
            self.fail()

    def test_changed_creator_answer_never_reaches_delivery(self):
        self.operators.create_initial_draft = lambda request: draft_receipt()
        with self.assertRaisesRegex(RuntimeError, "different update"):
            self.publish()
        self.assertFalse(self.events)


class InstallOrderTest(unittest.TestCase):
    def setUp(self):
        self.folder, self.events = private_temporary(self), []
        self.git = {"rev-parse": "f" * 40, "status": ""}
        self.cluster = self.operators = None
        self.sleeps = []
        events = self.events

        def migrate(*_args):
            events.append("migrate")
            self.maybe_fail("migrate")
            return {}

        def create_databases(cluster, _keys):
            events.append("create databases")
            cluster.databases = True
            self.maybe_fail("create databases")

        def require_databases(cluster):
            if not cluster.databases:
                raise RuntimeError("not exact")

        def fake_keys(tool):
            events.append("keys")
            return {"complete": True}

        self.failing = None
        for target, name, value in (
            (installer.FirstWalkInstall, "bind", self.bind),
            (installer.FirstWalkInstall, "step_keys", fake_keys),
            (installer.FirstWalkInstall, "prepare_cluster", lambda _t: self.maybe_fail("look for a cluster")),
            (installer.FirstWalkInstall, "step_cluster", lambda _t: events.append("create cluster") or {}),
            (installer.FirstWalkInstall, "step_images", lambda _t: events.append("images") or {
                "head": self.git["rev-parse"], "driver": "d", "materializer": "m", "workloads": {}}),
            (installer, "trust_config", lambda *_: {"kind": "ConfigMap", "metadata": {"name": "trust"}}),
            (coordination, "refresh", lambda *_: events.append("coordination") or {"bindingId": SHA, "fence": 1}),
            (coordination, "require_whole", lambda *_: None),
            (manifests, "deployments", lambda _objects: {layout.GAME_SESSION: {}}),
            (installer, "SignerLifecycle", lambda *_a, **_k: SimpleNamespace(
                establish=lambda: events.append("signer") or {"signer": "ACTIVE"})),
            (manifests, "pinned_overlay", lambda objects, _images, _owner: objects),
            (migration, "run_migration", migrate), (migration, "storage_pins", lambda _c: {}),
            (migration, "require_verified", lambda *_: None),
            (migration, "create_databases", create_databases), (migration, "require_databases", require_databases),
            (migration, "create_command_operator", lambda _cluster: events.append("command operator")),
            (owners, "read_published_release", lambda *_: {
                "templateId": 3, "publishWorkflowId": "w", "releaseDigest": SHA}),
            (installer, "observe", lambda *_a, installation_id, artifact_id: (
                artifact_id.encode(), wire.digest(artifact_id.encode()))),
            (installer, "walking_proof", self.fake_walk), (installer, "join_world", self.fake_join),
        ):
            patcher = patch.object(target, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)

        @contextmanager
        def signer(*_args):
            self.granted = _args[-1]
            yield SimpleNamespace(play=None)

        patcher = patch.object(installer, "serve_initial_account", signer)
        patcher.start()
        self.addCleanup(patcher.stop)

    def maybe_fail(self, name):
        if self.failing == name:
            self.failing = None
            raise state.OutcomeUnknown(name)

    def fake_join(self, _cluster, _keys, person):
        self.events.append("join " + person)
        self.maybe_fail("join " + person)

    def fake_walk(self, _cluster, _keys, _restart, *, route, topics, unchecked, checked, playing):
        self.assertEqual((route.start, route.far, topics), ("Schoolroom", "Forest Clearing", {"clearing": "The forest clearing"}))
        self.events.append("walk")
        self.maybe_fail("walk before the first look")
        for person in unchecked:
            checked(person)
            self.maybe_fail(f"walk of {person}")
        self.maybe_fail("walk")
        return list(unchecked)

    def bind(self, tool=None):
        tool = tool or self.tool
        if tool.cluster is None:
            if self.cluster is None:
                self.cluster = FakeInstallCluster(self.folder, self.events, lambda: self.tool.registration.revoke_before_change())
                self.cluster.items = lambda *_: [{"metadata": {}}]
                self.operators = FakeServiceOperators(self.events, self.cluster)
            tool.cluster, tool.operators = self.cluster, self.operators
            tool.operators.journal = tool.journal
            tool.registration = registrations.Registration(
                self.cluster, self.operators, tool.journal, sleep=self.sleeps.append)
        return tool.cluster

    def run_tool(self, last="walk", **options):
        for name, content in (("operator-terms.json", json.dumps(TERMS)), ("operator-terms.txt", "Your terms.")):
            (self.folder / name).write_text(content)
        chosen = argparse.Namespace(service=False, **{
            "accept_creator_terms": True, "new_launch": False, "creator_terms": self.folder / "operator-terms.json",
            "creator_terms_document": self.folder / "operator-terms.txt", "world_content": None, "characters": ["Ash", "Bryn"], **options})
        self.tool = installer.FirstWalkInstall(
            self.folder, chosen, runner=lambda argv, _: self.git[argv[3]], sleep=self.sleeps.append, out=lambda _line: None)
        self.tool.keys = shared_keys()
        with patch.object(installer.FirstWalkInstall, "bind", lambda tool: self.bind(tool)):
            self.tool.install(last)
        return self.tool

    def test_resume_uses_the_clean_checkout_that_supplied_the_images(self):
        self.run_tool(last="images")
        self.events.clear()
        for head, dirty, reason in (("a" * 40, "", "checkout"), ("f" * 40, " M file", "uncommitted")):
            self.git = {"rev-parse": head, "status": dirty}
            with self.assertRaisesRegex(RuntimeError, reason):
                self.run_tool(last="manifests")
            self.assertIsNone(self.tool.journal.state("manifests"))
            self.assertEqual(self.events, [])
        self.git = {"rev-parse": "f" * 40, "status": ""}
        self.run_tool(last="manifests")
        self.assertEqual(self.tool.journal.state("manifests"), "DONE")

    def test_checkout_is_checked_before_recovering_a_restart(self):
        self.run_tool()
        self.tool.journal.attempt("restart")
        self.events.clear()
        self.git["status"] = "M  file"
        for resume in (self.run_tool, self.tool.play, self.tool.restart_services, self.tool.reregister):
            with self.assertRaisesRegex(RuntimeError, "uncommitted"):
                resume()
            self.assertEqual(self.tool.journal.state("restart"), "ATTEMPTED")
            self.assertEqual(self.events, [])

    def test_a_refused_content_file_is_replaced_and_a_published_one_is_not(self):
        source = self.folder / "mine.json"
        source.write_bytes(world_content.EXAMPLE.read_bytes())
        self.run_tool(world_content=source, last="deliver")
        self.operators.refuse_content = True
        with self.assertRaisesRegex(RuntimeError, r"mine\.json was refused: room schoolroom: name is missing\. Nothing"):
            self.run_tool()
        self.assertNotIn("commit", self.events)
        with self.assertRaisesRegex(RuntimeError, "again with --world-content"):
            self.run_tool()
        source.write_bytes(source.read_bytes() + b"\n")
        self.run_tool(world_content=source)
        self.assertEqual(self.operators.prepared, source.read_bytes())
        self.events.clear()
        with self.assertRaisesRegex(RuntimeError, "Nothing was changed"):
            self.run_tool(world_content=world_content.EXAMPLE)
        self.assertEqual(self.events, [])

    def test_a_lost_prepare_or_commit_reply_keeps_the_content_it_was_for(self):
        self.run_tool(last="deliver")
        other = self.folder / "other.json"
        other.write_bytes(world_content.EXAMPLE.read_bytes() + b"\n")
        operation = self.tool.journal.operation("draft-commit")
        for lost in ("prepare", "commit"):
            self.operators.fail_after = lost
            self.assertRaises(state.OutcomeUnknown, self.run_tool)
            self.events.clear()
            with self.assertRaisesRegex(RuntimeError, "Nothing was changed"):
                self.run_tool(world_content=other)
            self.assertEqual(self.events, [])
        self.run_tool()
        self.assertEqual(self.operators.prepared, world_content.EXAMPLE.read_bytes())
        self.assertEqual(self.tool.journal.operation("draft-commit"), operation)

    def test_a_different_room_key_stops_before_commit_even_if_the_display_is_unchanged(self):
        self.run_tool(last="deliver")
        other = example_world()
        other["rooms"]["grove"] = other["rooms"].pop("forest-clearing")
        other["rooms"]["schoolroom"]["exits"]["east"] = "grove"
        with (patch.object(sys.modules[__name__], "prepared_draft", return_value=prepared_draft(other)),
              self.assertRaisesRegex(RuntimeError, "not the world in your content file")):
            self.run_tool()
        self.assertNotIn("commit", self.events)
        self.assertNotIn("publish", self.events)

    def test_exact_order(self):
        self.run_tool()
        self.assertEqual(self.events, FULL_ORDER)
        # The INITIAL signer answers for the two players, never for the creator.
        self.assertEqual([grant["accountId"] for grant in self.granted], [E, A])

    def test_after_a_machine_restart_world_is_up_before_the_first_change(self):
        self.run_tool()
        self.events.clear()
        starting = {layout.WORLD: 2, "redis-coord": 1}

        def pod_of(name):
            # What Kubernetes shows is still from before the restart until a command ran in the Pod.
            self.assertIn(name, reached)
            if starting.get(name, 0):
                starting[name] -= 1
                raise RuntimeError(f"The {name} Pod is not the ready one")
            self.events.append("ready " + name)
            return name

        unknown, reached = {"redis-coord-replica", layout.WORLD}, set()

        def run_in(name, *command):
            if name in unknown:
                unknown.remove(name)
                raise RuntimeError("Scoped kubectl operation failed (1)")  # The node doesn't know the Pod yet.
            reached.add(name)
            return ""

        api = iter([RuntimeError("Scoped kubectl operation failed (1)")])

        def bind(tool):
            for refused in api:
                raise refused
            return self.bind(tool)

        self.cluster.pod_of, self.cluster.exec = pod_of, run_in
        with patch.object(installer.FirstWalkInstall, "bind", bind), \
                patch.object(self.tool, "refresh_coordination", side_effect=lambda: self.cluster.change("coordination")), \
                patch.object(self.tool, "_require_listeners"), patch.object(clusters.time, "sleep"):
            self.tool.reregister()
        first_change = min(self.events.index("coordination"), self.events.index("revoke"))
        for name in (*layout.BACKING, layout.WORLD):
            self.assertLess(self.events.index("ready " + name), first_change)
        self.assertEqual(self.events.count("register"), 1)

    def test_players_join_again_after_account_refuses_one(self):
        original = self.bind

        def refusing(tool=None):
            fresh = self.operators is None
            result = original(tool)
            if fresh:
                self.operators.refuse_players = True
            return result

        self.bind = refusing
        with self.assertRaisesRegex(RuntimeError, "Nothing was ordered"):
            self.run_tool()
        self.assertEqual(self.events[-1], "coordination")
        self.events.clear()
        self.run_tool()
        self.assertEqual(self.events, FULL_ORDER[FULL_ORDER.index("join player") - 1:])

    def test_a_lost_join_is_made_again_before_anything_is_assigned(self):
        self.failing = "join second-player"
        with self.assertRaises(state.OutcomeUnknown):
            self.run_tool()
        self.assertEqual(self.events, FULL_ORDER[:FULL_ORDER.index("join second-player") + 1])
        self.events.clear()
        self.run_tool()
        self.assertEqual(self.events, FULL_ORDER[FULL_ORDER.index("join player") - 1:])

    def test_a_finished_installation_only_walks_again(self):
        self.run_tool()
        self.events.clear()
        tool = self.run_tool()
        self.assertEqual(self.events, ["coordination", "walk"])
        self.assertEqual(tool.journal.receipt("walk"), {"sessions": []})  # Both players' first room was checked before.

    def test_resume_after_a_lost_reply_at_each_phase(self):
        """The same operation IDs are repeated; nothing that finished earlier runs again."""
        for name in ("creator", "accept terms", "player", "second-player", "tenant", "draft", "deliver", "prepare",
                     "commit", "publish", "launch", "assign player", "assign second-player", "register"):
            with self.subTest(lost=name):
                self.setUp()
                original = self.bind

                def failing(tool=None, *, original=original, name=name):
                    fresh = self.operators is None
                    result = original(tool)
                    if fresh:
                        self.operators.fail_after = name
                        self.operators.lose_reply = name == "register"
                    return result

                self.bind = failing
                if name == "register":
                    self.run_tool()  # A lost registration reply is read back, not repeated.
                    self.assertEqual(self.events, FULL_ORDER)
                    continue
                with self.assertRaises(state.OutcomeUnknown):
                    self.run_tool()
                before = dict(self.tool.journal._body["operations"])
                split = self.events.index(name) + 1
                self.assertEqual(self.events, FULL_ORDER[:split])
                self.events.clear()
                self.run_tool()
                resumed = {"commit": "prepare", "accept terms": "read terms", "second-player": "player",
                           "assign second-player": "assign player"}.get(name, name)
                start = FULL_ORDER.index(resumed)
                # These three look at Coordination Redis again before they repeat anything.
                self.assertEqual(self.events, FULL_ORDER[start - (1 if name in ("tenant", "assign player", "assign second-player") else 0):]
                                 if name != "launch" else ["coordination", *FULL_ORDER[start:]])
                self.assertEqual({**self.tool.journal._body["operations"], **before, "artifact": None},
                                 {**self.tool.journal._body["operations"], "artifact": None})

    def test_a_migration_that_was_cut_off_starts_over(self):
        self.failing = "migrate"
        with self.assertRaises(state.OutcomeUnknown):
            self.run_tool()
        self.events.clear()
        with patch.object(migration, "start_over", lambda _cluster: self.events.append("empty storage")):
            self.run_tool()
        self.assertEqual(self.events, ["empty storage", *FULL_ORDER[FULL_ORDER.index("migrate"):]])

    def test_a_check_that_fails_before_a_once_only_step_can_be_repeated(self):
        self.failing = "look for a cluster"
        self.assertRaises(state.OutcomeUnknown, self.run_tool)
        self.assertIsNone(self.tool.journal.state("cluster"))
        with patch.object(FakeInstallCluster, "start", side_effect=RuntimeError("timed out")):
            self.assertRaisesRegex(RuntimeError, "timed out", self.run_tool)
        self.assertIsNone(self.tool.journal.state("databases"))
        self.assertNotIn("create databases", self.events)
        self.run_tool()
        self.assertEqual([self.events.count(name) for name in ("create cluster", "migrate", "create databases")], [1, 1, 1])

    def test_databases_are_accepted_only_when_exact(self):
        self.failing = "create databases"
        with self.assertRaises(state.OutcomeUnknown):
            self.run_tool()
        self.cluster.databases = False
        with self.assertRaises(state.OutcomeUnknown):
            self.run_tool()
        self.cluster.databases = True
        self.run_tool()
        self.assertEqual(self.events.count("create databases"), 1)

    def test_a_refused_draft_asks_again_with_new_operations_for_the_same_tenant(self):
        original, requests = self.bind, []

        def refusing(tool=None):
            fresh = self.operators is None
            result = original(tool)
            if fresh:
                created = self.operators.create_initial_draft
                self.operators.create_initial_draft = lambda request: requests.append(request) or (
                    created(request) if len(requests) > 1 else None)
            return result

        self.bind = refusing
        with self.assertRaisesRegex(RuntimeError, "never will create one"):
            self.run_tool()
        with patch.object(installer, "delete_own_cluster") as deleted:
            with self.assertRaisesRegex(RuntimeError, "has a tenant"):
                installer.FirstWalkInstall(self.folder, SimpleNamespace(kind="kind")).discard()
            deleted.assert_not_called()
        self.run_tool()
        self.assertEqual((len(requests), self.events.count("tenant"), self.events.count("draft")), (2, 2, 1))

    def test_lost_launch_permission_is_a_named_stop(self):
        original = self.bind

        def failing(tool=None):
            fresh = self.operators is None
            result = original(tool)
            if fresh:
                self.operators.fail_after = "launch"
            return result

        self.bind = failing
        with self.assertRaises(state.OutcomeUnknown):
            self.run_tool()
        lost = self.operators.launched
        self.cluster.lost = {lost}
        self.events.clear()
        for _ in range(2):
            with self.assertRaisesRegex(RuntimeError, "LAUNCH_AUTHORIZATION_LOST.*--new-launch"):
                self.run_tool()
        self.assertEqual(self.events, ["coordination"] * 2)
        self.run_tool(new_launch=True)
        self.assertNotEqual(self.operators.launched, lost)
        self.assertEqual(self.operators.claimed, self.operators.launched)

    def test_a_launch_that_ran_out_of_time_is_a_named_stop(self):
        original = self.bind

        def failing(tool=None):
            result = original(tool)
            self.operators.fail_after = "launch"
            return result

        self.bind = failing
        with self.assertRaises(state.OutcomeUnknown):
            self.run_tool()
        ended = self.operators.launched
        self.cluster.ended = {ended}
        for active, name in ((False, "LAUNCH_ENDED"), (True, "LAUNCH_HELD")):
            self.cluster.world_active = active
            with self.assertRaisesRegex(RuntimeError, name):
                self.run_tool()
            # The same launch is repeated; a new one never starts beside it.
            self.assertEqual((self.operators.launched, self.events.count("claim")), (ended, 1))

    def test_terms_are_shown_and_must_be_accepted(self):
        shown = []
        with (
            patch.object(creator_terms, "show", lambda terms, _out: shown.append(terms["document"])),
            self.assertRaisesRegex(RuntimeError, "--accept-creator-terms"),
        ):
            self.run_tool(accept_creator_terms=False)
        self.assertEqual(shown, [b"Your terms."])
        self.assertNotIn("accept terms", self.events)
        self.events.clear()
        self.run_tool(creator_terms=None, creator_terms_document=None, characters=None)
        self.assertEqual(self.events, FULL_ORDER[FULL_ORDER.index("read terms"):])

    def test_a_tenant_can_never_be_discarded(self):
        self.run_tool()
        with (
            patch.object(installer, "delete_own_cluster") as delete,
            self.assertRaisesRegex(RuntimeError, "may hold a world"),
        ):
            self.tool.discard()
        delete.assert_not_called()

    def test_an_unconfirmed_tenant_can_be_discarded(self):
        """Without a finished tenant there is no Draft, so no world can be lost."""
        original = self.bind

        def failing(tool=None):
            result = original(tool)
            self.operators.fail_after = "tenant"
            return result

        self.bind = failing
        with self.assertRaises(state.OutcomeUnknown):
            self.run_tool()
        self.tool.options.kind = Path("/kind")
        with (
            patch.object(self.tool.journal, "receipt", return_value={"containerId": "own"}),
            patch.object(installer, "delete_own_cluster", return_value=True) as delete,
        ):
            self.tool.discard()
        self.assertEqual(delete.call_args.kwargs["created"], "own")

    def test_unused_claim_lapses_before_a_new_operation(self):
        original = self.bind

        def failing(tool=None):
            fresh = self.operators is None
            result = original(tool)
            if fresh:
                self.operators.fail_after = "claim"
            return result

        self.bind = failing
        with self.assertRaises(state.OutcomeUnknown):
            self.run_tool()
        first = self.operators.claimed
        self.run_tool()
        self.assertEqual(self.sleeps, [installer._HOLD_SECONDS])
        self.assertNotEqual(self.operators.claimed, first)
        self.assertEqual(self.operators.claimed, self.operators.launched)

    def test_the_first_room_counts_only_once_it_was_seen(self):
        """A walk that stops before its first look, or between the players, leaves the rest to be checked."""
        for stops, left in (("walk before the first look", list(layout.PLAYERS)),
                            (f"walk of {layout.PLAYERS[0]}", [layout.PLAYERS[1]])):
            self.failing = stops
            self.assertRaises(state.OutcomeUnknown, self.run_tool)
            self.assertEqual([person for person in layout.PLAYERS
                              if self.tool.journal.state(f"start-room-{person}") is None],
                             left)
        self.run_tool()
        self.assertEqual(self.tool.journal.receipt("walk"), {"sessions": [layout.PLAYERS[1]]})

    def test_after_playing_by_hand_the_first_room_is_no_longer_expected(self):
        self.failing = "walk before the first look"
        self.assertRaises(state.OutcomeUnknown, self.run_tool)
        with patch.object(installer, "keep_open", side_effect=RuntimeError("Port 5173 is in use")):
            self.assertRaises(RuntimeError, self.tool.play)
        self.assertIsNone(self.tool.journal.state("start-room-player"))
        with patch.object(installer, "keep_open", lambda *_a, before_play, **_k: before_play()):
            self.tool.play()
        self.run_tool()
        self.assertEqual(self.tool.journal.receipt("walk"), {"sessions": []})
        self.assertRaises(RuntimeError, self.tool.journal.receipt, "start-room-player")

    def test_another_target_descriptor_is_refused(self):
        original = self.bind

        def with_target(tool=None):
            result = original(tool)
            self.cluster.target = {"data": {"target.json": "{}"}, "immutable": True}
            return result

        self.bind = with_target
        with self.assertRaisesRegex(RuntimeError, "Another target"):
            self.run_tool()
        self.assertNotIn(f"start {layout.WORLD}", self.events)

    def test_a_restarted_node_with_another_address_can_be_called_before_account_is_needed(self):
        self.run_tool()
        self.cluster.pod_of = lambda name: self.events.append("ready " + name) or True
        self.cluster.exec = lambda *_: ""
        for resume, needed in ((self.tool.reregister, "ready " + layout.ACCOUNT),
                               (self.tool.restart_services, "start " + layout.ACCOUNT), (self.run_tool, "walk")):
            self.cluster.moved = True
            self.events.clear()
            with self.subTest(needed=needed):
                resume()
                self.assertLess(self.events.index("follow the node"), self.events.index(needed))
                self.assertLess(self.events.index("revoke"), self.events.index("follow the node"))

    def test_restart_revokes_first_and_registers_last(self):
        self.run_tool()
        self.events.clear()
        self.tool.restart_services()
        self.assertEqual((self.events[0], self.events[-1]), ("revoke", "register"))
        self.assertEqual(self.events.count("revoke"), 1)
        self.assertEqual([row.split()[1] for row in self.events if row.startswith("start")],
                         [layout.ACCOUNT, layout.GAME_DESIGN, layout.WORLD, layout.ENTITY, layout.AUTOMATION,
                          layout.GAME_LOGIC, layout.GAME_SESSION, *layout.INGRESS])

    def test_a_restart_first_undoes_an_update_that_was_cut_off(self):
        self.run_tool()
        self.tool.journal.attempt("update")
        self.events.clear()

        def undone(tool):
            self.assertNotEqual(tool.journal.state("restart"), "ATTEMPTED")
            self.events.append("put back")
            tool.journal.finish("update", {"putBack": True})

        with patch.object(installer.updates, "put_back", undone):
            self.tool.restart_services()
        self.assertEqual((self.events[0], self.events[-1]), ("put back", "register"))

    def test_a_restart_that_was_cut_off_is_finished_by_the_next_command(self):
        self.run_tool()
        start = self.cluster.start

        def cut_off(*_names):
            raise KeyboardInterrupt

        for resume in (self.run_tool, lambda: self.tool.play(), lambda: self.tool.reregister()):
            self.cluster.start = cut_off
            self.assertRaises(KeyboardInterrupt, self.tool.restart_services)
            self.cluster.start = start
            self.events.clear()
            self.cluster.pod_of = self.cluster.exec = lambda *_: True
            with patch.object(installer, "keep_open", lambda *_a, **_k: self.events.append("open")):
                resume()
            last_start = self.events.index("start " + layout.INGRESS[-1])
            self.assertLess(self.events.index("stop " + layout.GAME_SESSION), last_start)
            self.assertLess(last_start, self.events.index("register"))
            self.assertEqual(self.tool.journal.state("restart"), "DONE")
            self.events.clear()
            with patch.object(installer, "keep_open", lambda *_a, **_k: None):
                self.tool.play()
            self.assertFalse([row for row in self.events if row.startswith(("start", "stop"))])


class InstallRefusalTest(unittest.TestCase):
    def test_item_counts_have_the_same_digest_as_the_prepared_world(self):
        raw = (layout.REPO / "services/common-platform-core/src/test/resources/first-walk-things.json").read_bytes()
        expected = "sha256:44db88b842a8e3042d5acef216b9ebf4fae51f2889c4082b316f0b4c71d630ff"
        draft = wire.canonical({"world": {"sourceDigest": expected}})
        world_content.require_prepared(draft, raw)
        world_content.require_prepared(draft, raw.replace(b"1.0", b"1").replace(b"5e0", b"5"))
        with self.assertRaisesRegex(RuntimeError, "not the world"):
            world_content.require_prepared(draft, raw.replace(b"1.0", b"1.5"))

    def test_placement_and_responses_are_part_of_the_reviewed_world(self):
        raw = (layout.REPO / "services/common-platform-core/src/test/resources/first-walk-things.json").read_bytes()
        world = json.loads(raw)
        world["people"]["guide"]["talk"] = [{"say": "Here.", "give": {"tile": 1.0}}]
        draft = prepared_draft(world)
        world["people"]["guide"]["talk"][0]["give"]["tile"] = 1
        world_content.require_prepared(draft, json.dumps(world).encode())
        for change in (
            lambda w: w["people"]["guide"].update(room="study"),
            lambda w: w["people"]["guide"]["talk"][0]["give"].update(tile=2),
            lambda w: w["things"]["clock"].update(room="hall"),
            lambda w: w["things"]["tile"]["examine"][0].update(say="A green tile."),
            lambda w: w["defaults"].update(unknown_topic="Another time."),
        ):
            changed = json.loads(json.dumps(world))
            change(changed)
            with self.assertRaisesRegex(RuntimeError, "not the world"):
                world_content.require_prepared(draft, json.dumps(changed).encode())

    def test_json_examples_in_prose_are_not_revisions_or_template_configurations(self):
        world = example_world()
        world["rooms"]["schoolroom"]["description"] = '{"aggregateType":"room","logicalRevisionId":"example"}'
        world["topics"]["clearing"]["body"] = '{"supportedSettings":[],"content":{"topics":{}}}'
        world_content.require_prepared(prepared_draft(world), json.dumps(world).encode())

    def test_only_the_world_in_the_content_file_is_committed(self):
        raw = world_content.EXAMPLE.read_bytes()
        # WorldContentTest expects the same value from the owner's own code.
        self.assertEqual(world_content.source_digest(example_world()),
                         "sha256:d35a5f3138ec9579656edac8e3158a1a658653e7805237df7e46be5c31ac604c")
        world_content.require_prepared(prepared_draft(example_world()), raw)
        for change in (
            lambda world: world["zones"].update(school="Elsewhere"),
            lambda world: world["rooms"]["schoolroom"].update(description="Another."),
            lambda world: world["rooms"]["schoolroom"].update(exits={}),
            lambda world: world["rooms"].update(attic={**world["rooms"]["schoolroom"], "name": "Attic", "exits": {}}),
            lambda world: world.update(start="forest-clearing"),
            lambda world: world.update(topics={}),
            lambda world: world.pop("things"),
            lambda world: world["things"]["chalk"].update(starts={"schoolroom": 7}),
        ):
            world = example_world()
            change(world)
            with self.assertRaisesRegex(RuntimeError, "not the world in your content file"):
                world_content.require_prepared(prepared_draft(world), raw)

    def test_walk_stays_in_the_starting_region_and_can_return(self):
        source = layout.REPO / "services/common-platform-core/src/test/resources/first-walk-regions.json"
        raw = source.read_bytes()
        world = json.loads(raw)
        self.assertEqual(world_content.source_digest(world),
                         "sha256:d073c5239fa27fb84dc1900a9cabe070225dc0c49ef81fe25ed38dda178393d0")
        self.assertEqual(world_content.route(raw), ("Hall", "NORTH", "Gate", "SOUTH"))
        folder, edited = private_temporary(self), private_temporary(self) / "edited.json"
        crossing = json.loads(raw)
        crossing["regions"] = {"hills": {"name": "Hills", "zones": ["ridge", "yard"]}}
        world["rooms"]["gate"]["exits"] = {}
        for refused in (crossing, world):
            edited.write_text(json.dumps(refused))
            with self.assertRaisesRegex(RuntimeError, "same region"):
                world_content.retain(folder, edited)
            self.assertFalse((folder / "world-content.json").exists())

    def test_the_content_file_is_copied_once_and_none_of_its_text_is_shown(self):
        folder, source = private_temporary(self), private_temporary(self) / "step-1.json"
        source.write_bytes(world_content.EXAMPLE.read_bytes())
        retained = world_content.retain(folder, source)
        self.assertEqual(retained, {
            "sha256": wire.digest(source.read_bytes()), "commit": None, "file": str(source)})
        self.assertEqual((folder / "world-content.json").stat().st_mode & 0o777, 0o600)
        source.unlink()
        raw = world_content.read(folder, retained)
        self.assertEqual(world_content.route(raw), ("Schoolroom", "EAST", "Forest Clearing", "WEST"))
        (folder / "world-content.json").write_bytes(raw + b" ")
        self.assertRaisesRegex(RuntimeError, "was changed", world_content.read, folder, retained)

        alone = example_world()
        alone["rooms"]["schoolroom"]["exits"] = {}
        broken = example_world()
        broken["rooms"]["schoolroom"]["exits"] = {"east": "Secret Attic"}
        for written, refusal in (
            (b"\xff", "not UTF-8 JSON"), (b"Secret Attic", "not UTF-8 JSON"), (b"[]", "not a built world"),
            (json.dumps(broken).encode(), "can't be read"), (json.dumps(alone).encode(), "walking proof"),
            (b" " * (2 * 1024 * 1024 + 1), "larger than 2 MiB"),
        ):
            source.write_bytes(written)
            with self.assertRaisesRegex(RuntimeError, refusal) as refused:
                world_content.retain(folder, source)
            self.assertNotIn("Secret", str(refused.exception))
        source.unlink()
        self.assertRaisesRegex(RuntimeError, "can't be read", world_content.retain, folder, source)
        self.assertRaisesRegex(RuntimeError, "--world-content", world_content.retain, folder, None)

    def test_the_walk_needs_a_room_whose_name_differs_as_telnet_shows_it(self):
        for text, shown in (
            ("Plain caf\xe9\n", "Plain caf\xe9\n"), ("cafe\u0301", "caf\xe9"), ("\u201cIt\u2019s\u201d \u2014 wait\u2026", '"It\'s" - wait...'),
            ("\u0141\xf3d\u017a, C\u0153ur, \u0150r", "L\xf3dz, Coeur, Or"), ("\xff", "y"), ("a\u200bb\ufe0f", "ab"),
            ("\u6e21\u3057 \U0001f98a", "?? ?"),
        ):
            self.assertEqual(world_content.telnet_text(text), shown)
        world = example_world()
        world["rooms"]["schoolroom"].update(name="\u6e21", exits={"east": "forest-clearing", "north": "attic"})
        world["rooms"]["forest-clearing"]["name"] = "\u5ddd"
        attic = world["rooms"]["attic"] = {**world["rooms"]["forest-clearing"], "name": "\u5c71", "exits": {"south": "schoolroom"}}
        self.assertRaisesRegex(RuntimeError, "as Telnet shows it", world_content.route, json.dumps(world).encode())
        attic["name"] = "\u5c71\u5c71"
        self.assertEqual(world_content.route(json.dumps(world).encode()), ("\u6e21", "NORTH", "\u5c71\u5c71", "SOUTH"))

    def test_the_walk_prefers_a_room_whose_name_no_other_room_has(self):
        world = example_world()
        rooms = world["rooms"]
        rooms["schoolroom"]["exits"] = {"east": "forest-clearing", "north": "attic"}
        zone = rooms["schoolroom"]["zone"]
        rooms["attic"] = {"name": "Attic", "zone": zone, "exits": {"south": "schoolroom"}}
        # Another pair with the same names and directions: a player there would seem to walk the first one.
        rooms["old-school"] = {"name": "Schoolroom", "zone": zone, "exits": {"east": "old-forest"}}
        rooms["old-forest"] = {"name": "Forest Clearing", "zone": zone, "exits": {"west": "old-school"}}
        self.assertEqual(world_content.route(json.dumps(world).encode()), ("Schoolroom", "NORTH", "Attic", "SOUTH"))
        rooms["loft"] = {"name": "Attic", "zone": zone, "exits": {}}  # Names may repeat, so a world without such a room is still accepted.
        self.assertEqual(world_content.route(json.dumps(world).encode()), ("Schoolroom", "EAST", "Forest Clearing", "WEST"))

    def test_a_content_file_in_git_is_named_by_its_commit_only_while_unchanged(self):
        checkout = private_temporary(self)

        def git(*command):
            return subprocess.run(["git", "-C", str(checkout), "-c", "user.name=t", "-c", "user.email=t@example.invalid",
                                   "-c", "commit.gpgsign=false", *command], check=True, capture_output=True, text=True).stdout.strip()

        git("init", "--quiet")
        source = checkout / "world.json"
        source.write_bytes(world_content.EXAMPLE.read_bytes())
        self.assertIsNone(world_content.retain(private_temporary(self), source)["commit"])
        git("add", "world.json")
        git("commit", "--quiet", "-m", "world")
        self.assertEqual(world_content.retain(private_temporary(self), source)["commit"], git("rev-parse", "HEAD"))
        source.write_bytes(source.read_bytes() + b"\n")
        self.assertIsNone(world_content.retain(private_temporary(self), source)["commit"])

    def test_clean_git_content_with_normalized_line_endings_has_no_exact_commit(self):
        checkout = private_temporary(self)

        def git(*command):
            return subprocess.run(["git", "-C", str(checkout), "-c", "user.name=t", "-c", "user.email=t@example.invalid",
                                   "-c", "commit.gpgsign=false", *command], check=True, capture_output=True, text=True).stdout.strip()

        git("init", "--quiet")
        git("config", "core.autocrlf", "false")
        (checkout / ".gitattributes").write_text("*.json text eol=crlf\n", encoding="utf-8")
        source = checkout / "worlds" / "world.json"
        source.parent.mkdir()
        committed = world_content.EXAMPLE.read_bytes().replace(b"\r\n", b"\n")
        source.write_bytes(committed)
        git("add", ".gitattributes", "worlds/world.json")
        git("commit", "--quiet", "-m", "world")
        raw = committed.replace(b"\n", b"\r\n")
        self.assertNotEqual(raw, committed)
        source.unlink()
        git("checkout", "--", "worlds/world.json")
        self.assertEqual(source.read_bytes(), raw)
        self.assertEqual(git("status", "--porcelain", "--", "worlds/world.json"), "")
        folder = private_temporary(self)
        retained = world_content.retain(folder, source)
        self.assertIsNone(retained["commit"])
        self.assertEqual(retained["sha256"], wire.digest(raw))
        self.assertEqual(world_content.read(folder, retained), raw)

    def test_interrupted_content_replacement_keeps_the_original_copy(self):
        folder = private_temporary(self)
        raw = world_content.EXAMPLE.read_bytes()
        source = private_temporary(self) / "world.json"
        source.write_bytes(raw)
        retained = world_content.retain(folder, source)
        copy = folder / "world-content.json"
        with patch.object(world_content, "write_private", side_effect=OSError("write interrupted")):
            self.assertRaisesRegex(OSError, "write interrupted", world_content.retain, folder, copy)
        self.assertEqual(world_content.read(folder, retained), raw)
        self.assertEqual(list(folder.iterdir()), [copy])
        self.assertEqual(copy.stat().st_mode & 0o777, 0o600)
        self.assertEqual(world_content.read(folder, world_content.retain(folder, copy)), raw)
        self.assertEqual(list(folder.iterdir()), [copy])
        self.assertEqual(copy.stat().st_mode & 0o777, 0o600)

    def test_first_run_needs_its_tools(self):
        folder = private_temporary(self)
        with patch("sys.stderr", io.StringIO()) as errors:
            self.assertEqual(installer.main(["install", "--folder", str(folder / "a")]), 1)
        self.assertIn("--kind", errors.getvalue())
        self.assertEqual(list((folder / "a").glob("keys")), [])

    def test_another_kind_node_is_refused(self):
        node = {"State": {"Running": True}, "Id": "2" * 64,
                "Config": {"Labels": {"io.x-k8s.kind.cluster": layout.CLUSTER}}}
        with self.assertRaisesRegex(RuntimeError, "not the one this folder created"):
            clusters.FirstWalkCluster.bind(Path("/x"), {"containerId": "1" * 64}, before_change=None, container=lambda _n: node)

    def test_existing_cluster_and_unpinned_node_are_refused(self):
        pinned = installer.pinned_node_image()
        calls = []

        def runner(argv, *_args, **_kwargs):
            calls.append(argv)
            return layout.CLUSTER + "\n"

        with self.assertRaisesRegex(RuntimeError, "already exists"):
            clusters.require_no_kind_cluster("/kind", pinned, runner=runner)
        with self.assertRaisesRegex(RuntimeError, "pinned"):
            clusters.require_no_kind_cluster("/kind", "kindest/node:latest", runner=runner)
        self.assertEqual(calls, [[*clusters._KIND_ENVIRONMENT, "/kind", "get", "clusters"]])

    def test_only_this_folders_own_cluster_is_deleted(self):
        folder, calls = private_temporary(self), []
        nodes = [""]

        def runner(argv, *_args, **_kwargs):
            calls.append([str(value) for value in argv])
            return nodes[0] if "ps" in argv else ""

        clusters.create_kind_cluster(folder, "/kind", installer.pinned_node_image(), A, runner=lambda argv, *_a, **_k: (
            (folder / "kubeconfig").touch() if "create" in argv else None) or "other\n")
        node = {"Id": "1" * 64, "Config": {"Labels": {"io.x-k8s.kind.cluster": layout.CLUSTER}}, "Mounts": [
            {"Type": "bind", "Source": str(folder / "owner"), "Destination": layout.NODE_OWNER, "RW": False}]}

        def delete(marker=A, created=None, **changes):
            return clusters.delete_own_cluster(
                folder, "/kind", marker, created=created, runner=runner, container=lambda _n: {**node, **changes})

        self.assertFalse(delete())
        nodes[0] = "1" * 64 + "\n"
        foreign = [{**node["Mounts"][0], "Source": "/another/owner"}]
        for changes in ({"marker": B}, {"created": "2" * 64}, {"Mounts": []}, {"Mounts": foreign}, {"Id": "2" * 64}):
            with self.subTest(changes=changes), self.assertRaisesRegex(RuntimeError, "nothing was deleted"):
                delete(**changes)
        nodes[0] += "2" * 64 + "\n"
        with self.assertRaisesRegex(RuntimeError, "nothing was deleted"):
            delete()
        self.assertFalse([call for call in calls if "delete" in call])
        nodes[0] = "1" * 64 + "\n"
        self.assertTrue(delete(created="1" * 64))
        self.assertEqual(calls[-1], [*clusters._KIND_ENVIRONMENT, "/kind", "delete", "cluster", "--name", layout.CLUSTER, "--kubeconfig",
                                     str(folder / "kubeconfig")])

    def test_untracked_source_refuses_import_even_when_git_hides_it(self):
        checkout = private_temporary(self)
        git = ["git", "-C", str(checkout)]
        subprocess.run([*git, "init", "-q"], check=True)
        subprocess.run([*git, "-c", "user.name=Fixture", "-c", "user.email=fixture@example.invalid",
                        "commit", "--allow-empty", "--no-gpg-sign", "-qm", "fixture"], check=True)
        subprocess.run([*git, "config", "status.showUntrackedFiles", "no"], check=True)
        tool = installer.FirstWalkInstall(private_temporary(self), None)
        with patch.object(layout, "REPO", checkout):
            self.assertEqual(tool.clean_checkout(), subprocess.check_output([*git, "rev-parse", "HEAD"], text=True).strip())
            (checkout / "Extra.java").write_text("class Extra {}")
            with self.assertRaisesRegex(RuntimeError, "uncommitted"):
                tool.clean_checkout()

    def test_images_must_come_from_this_clean_checkout(self):
        head, answers = "f" * 40, {}
        tool = installer.FirstWalkInstall(
            private_temporary(self), argparse.Namespace(release=None), runner=lambda argv, *_a, **_k: answers.get(argv[3 if argv[0] == "git" else 4], ""))
        answers["rev-parse"] = head
        with (
            patch.object(installer, "local_backing_image") as tagged,
            patch.object(installer, "install_smoke_image", side_effect=lambda _s, ref, _h, repository: {
                "runtimeRef": f"{repository}@sha256:{sha256(ref.encode()).hexdigest()}"}),
        ):
            tool.cluster = SimpleNamespace(scope=None)
            with self.assertRaisesRegex(RuntimeError, "not built from this checkout"):
                tool.step_images()
            tagged.assert_not_called()
            answers["inspect"] = head
            receipt = tool.step_images()
            self.assertEqual(set(receipt["workloads"]), {*layout.SERVICES, *layout.BACKING})
            # Account's sign-in limits need another exact Redis version than Coordination.
            self.assertEqual(len({receipt["workloads"][name] for name in layout.REDIS}), 2)
            self.assertEqual(receipt["workloads"]["redis-coord"], receipt["workloads"]["redis-coord-replica"])
            # Published images are found by digest and imported under a local name.
            named = {name: f"ghcr.io/x/{name}@{SHA}" for name in releases.IMAGES}
            for commit, stops in ((head, nullcontext()), ("e" * 40, self.assertRaisesRegex(RuntimeError, "not on the commit"))):
                tool.options.release = tool.folder / "release.json"
                tool.options.release.write_text(json.dumps(
                    {"schema": releases.SCHEMA, "commit": commit, "images": named}), encoding="utf-8")
                with stops:
                    imported = tool.import_images()
                    self.assertEqual(imported["local"][layout.WORLD], f"firemud-playable-dev-{layout.WORLD}:{head}")
                    self.assertEqual(imported["release"], named)
            tool.options.release = None
            answers["status"] = " M file"
            with self.assertRaisesRegex(RuntimeError, "uncommitted"):
                tool.step_images()


class SmokeTest(unittest.TestCase):
    def main(self, environment, install):
        folder, lines = private_temporary(self), []
        with (
            patch.dict(os.environ, environment, clear=True),
            patch.object(smoke.SmokeInstall, "install", install),
            patch.object(smoke, "StepClock", lambda: lines.append),
        ):
            return smoke.main(["--folder", str(folder), "--kind", "/kind"]), folder, lines

    def test_it_accepts_test_terms_only_in_ci(self):
        def install(tool):
            options = tool.options
            creator_terms.validate(options.creator_terms.read_bytes(), options.creator_terms_document.read_bytes())
            self.assertTrue(options.accept_creator_terms)
            installer.character_names(options.characters)
            self.assertIsNone(options.release)
            tool.journal.finish("walk", {"sessions": []})

        with self.assertRaisesRegex(RuntimeError, "only in CI"):
            self.main({}, install)
        self.assertEqual(self.main({"GITHUB_ACTIONS": "true"}, install)[0], 0)

    def test_its_walk_uses_the_install_tools_own_signer(self):
        tool, attestor = object.__new__(smoke.SmokeInstall), SimpleNamespace(play=object())
        tool.cluster, tool.keys = object(), object()
        with (patch.object(smoke.SmokeInstall, "ensure_registered") as registered,
              patch.object(smoke.SmokeInstall, "answering", lambda _tool: nullcontext(attestor)),
              patch.object(smoke.SmokeInstall, "_content", lambda _tool: world_content.EXAMPLE.read_bytes()),
              patch.object(smoke, "smoke_proof", return_value=["walked"]) as walked):
            self.assertEqual(tool.step_walk(), {"sessions": ["walked"]})
        registered.assert_called_once_with()
        walked.assert_called_once_with(
            tool.cluster, tool.keys, route=("Schoolroom", "EAST", "Forest Clearing", "WEST"), playing=attestor.play)

    def test_a_failure_shows_classes_but_no_message(self):
        log = ("2026-12-26T13:49:48.048Z  WARN 1 --- [game-session-service] [main] n.f.f.g.Driver : secret-1\n"
               "java.lang.IllegalStateException: secret-2\n\tat x.Y\nCaused by: io.grpc.StatusRuntimeException: secret-3\n")

        def install(tool):
            tool.cluster = SimpleNamespace(read=lambda *args, **_: log if args[0] == "logs" else json.dumps({"items": [{
                "metadata": {"name": "pod"}, "status": {"containerStatuses": [
                    {"ready": False, "restartCount": 1, "state": {"running": {}}}]}}]}))
            raise RuntimeError("Timed out")

        result, _, lines = self.main({"GITHUB_ACTIONS": "true"}, install)
        self.assertEqual((result, lines[0]), (1, "Smoke failed: Timed out"))
        self.assertEqual(len(lines), 1 + len(layout.BACKING) + len(layout.SERVICES))
        for name in ("n.f.f.g.Driver", "java.lang.IllegalStateException", "io.grpc.StatusRuntimeException"):
            self.assertIn(name, lines[-1])
        self.assertNotIn("secret", "".join(lines))


class SignerCluster:
    """Kubernetes, the materializer Job, Account's rows and the clock of one first signer."""

    cluster_uid, namespace_uid = A, B
    scope = SimpleNamespace(node_uid=C)

    def __init__(self):
        self.now, self.events, self.objects = 1_800_000_000, [], {}
        # The first pass records the key, then ends as denied: Account refuses the promotion it asks for next.
        self.outcomes, self.generated = ["denied", "denied", "private_promotion_receipt_recorded"], False
        self.plan_row, self.verified, self.up, self.pod_uids, self.offered = None, False, False, {}, False

    def pod_of(self, name):
        other = name == layout.GAME_SESSION
        return ({"metadata": {"uid": C if other else D}, "spec": {"selector": {"matchLabels": {"app": name}}, "template": {"spec": {
            "containers": [{"image": f"docker.io/library/{name}@{SHA}"}]}}}},
            {"metadata": {"uid": self.pod_uids.get(name, B if other else E), "ownerReferences": [{"name": f"{name}-abc"}]},
             "status": {"podIP": "10.244.0.9" if other else "10.244.0.8"}})

    def apply(self, objects, *, force=False):
        for row in objects:
            self.objects[row["kind"], row["metadata"]["name"]] = row
            if row["kind"] in ("Job", "Deployment"):
                self.events.append("apply " + row["metadata"]["name"])

    def find(self, kind, name):
        return self.objects.get(({"job": "Job", "configmap": "ConfigMap"}[kind], name))

    def get(self, kind, _name):
        return {"job": {"status": {"succeeded": 1}}, "serviceaccount": {"metadata": {"uid": D}},
                "configmap": {"data": {"ca.crt": "api ca\n"}}}[kind]

    def change(self, verb, kind, name, *_options, **_kwargs):
        self.objects.pop(("Job", name))
        self.events.append(f"{verb} {kind}")

    def read(self, verb, *_args, **_kwargs):
        if verb != "logs":
            return ""
        outcome = self.outcomes.pop(0) if len(self.outcomes) > 1 else self.outcomes[0]
        self.generated = True
        if self.offered:  # Account sees its mounted keys during a pass, and plans once it also sees both validators.
            self.plan_row = self.plan_row or {"operation": A, "digest": "1" * 64, "notBefore": self.now + 300,
                                              "expires": self.now + 600, "complete": True}
        if outcome == "private_promotion_receipt_recorded":
            self.up = True
        return json.dumps({"schemaVersion": 1, "outcome": outcome}, separators=(",", ":")) + "\n"

    def exec(self, _name, *command):
        assert command[-1].endswith("validator-inventory.json")
        row = self.objects.get(("ConfigMap", "playable-dev-account-readiness"))
        if row is None:
            raise RuntimeError("no file")
        self.offered = True
        return row["data"]["validator-inventory.json"]

    def sql(self, _database, statement):
        if "FROM account_jwt_readiness_probe_plans" in statement:
            return json.dumps(self.plan_row) if self.plan_row else ""
        if "account_jwt_signer_generation_results" in statement:
            return str(int(self.generated))
        return '["account-service", "game-session-service"]|0' if self.verified else "|2"

    def first_walk_up(self, _name):
        return self.up

    def stop(self, name):
        self.events.append("stop " + name)

    @contextmanager
    def forward(self, name, port):
        assert (name, port) == (layout.ACCOUNT, 6565)
        yield SimpleNamespace(port=1)

    def sleep(self, seconds):
        self.now += seconds


def verifier_config():
    """The exact settings text of Account and Game Session in the checked-in overlay."""
    values = re.findall(r"- name: FIREMUD_JWT_VERIFIER_CONFIG\n\s+value: '([^']+)'",
                        (layout.OVERLAY / "service-inputs.yaml").read_text())
    return {f"verifier-{name}": value for name, value in zip((layout.ACCOUNT, layout.GAME_SESSION), values, strict=True)}


def game_session_deployment():
    env = [{"name": name, "value": "true"} for name in (
        "SERVICE_SCHEMA", "FIREMUD_FIRST_WALK_ENABLED", "FIREMUD_GAME_SESSION_ACCOUNT_PUBLIC_JWKS_ENABLED",
        "FIREMUD_GAMEPLAY_AUTHENTICATED_LISTENER_ENABLED", "FIREMUD_JWT_VERIFIER_CONFIG")]
    return {"kind": "Deployment", "metadata": {"name": layout.GAME_SESSION}, "spec": {"replicas": 0, "template": {
        "spec": {"containers": [{"env": env, "readinessProbe": {"httpGet": {"path": "/actuator/health/firstWalk"}}}]}}}}


class SignerTest(unittest.TestCase):
    def setUp(self):
        self.cluster, self.sent = SignerCluster(), []
        self.keys = SimpleNamespace(spki=lambda leaf: sha256(leaf.encode()).hexdigest())

    def establish(self, reply=None):
        def send(_port, _keys, method, request, *, timeout, identity):
            self.sent.append((method.rsplit("/", 1)[1], wire.fields(request, {1: ("plan", str)})["plan"], identity))
            self.cluster.verified = reply is None or reply == "lost"
            if reply is not None:
                raise state.OutcomeUnknown("lost")
            return b""

        return signers.SignerLifecycle(
            self.cluster, self.keys, send, image="m@" + SHA, game_session=game_session_deployment(),
            sleep=self.cluster.sleep, clock=lambda: self.cluster.now, timer=lambda: self.cluster.now, out=lambda _line: None).establish()

    def test_order_waits_for_the_plan_and_restores_game_session(self):
        started = self.cluster.now
        self.assertEqual(self.establish(), {"signer": "ACTIVE"})
        self.assertEqual(self.sent, [("DeliverCurrentPlan", f"{A}:{'1' * 64}", "harness")])
        self.assertGreaterEqual(self.cluster.now - started, 300)
        job, session = f"apply {layout.MATERIALIZER}", f"apply {layout.GAME_SESSION}"
        self.assertEqual(self.cluster.events, [
            job, session, "delete job", job, "delete job", job, f"stop {layout.GAME_SESSION}", session, "delete job"])
        self.assertEqual(self.cluster.objects["Deployment", layout.GAME_SESSION], game_session_deployment())
        self.cluster.events.clear()
        self.establish()  # An active signer is never touched again.
        self.assertEqual(self.cluster.events, [f"stop {layout.GAME_SESSION}", session])
        self.assertEqual(len(self.sent), 1)

    def test_a_wait_counts_the_time_its_checks_take(self):
        read, started = self.cluster.read, self.cluster.now

        def slow(verb, *args, **options):
            self.cluster.now += 60 if verb == "logs" else 0
            return read(verb, *args, **options)

        self.cluster.read, self.cluster.sql = slow, lambda *_: ""
        with patch.object(signers.SignerLifecycle, "_generated", lambda signer: signer._materialize() and False), \
                self.assertRaisesRegex(RuntimeError, "order its signer key"):
            self.establish()
        self.assertLessEqual(self.cluster.now - started, 240 + 60)

    def test_an_inner_wait_ends_with_the_outer_one(self):
        signer = signers.SignerLifecycle(
            self.cluster, self.keys, None, image="m", game_session=None, sleep=self.cluster.sleep,
            timer=lambda: self.cluster.now)
        started = self.cluster.now
        with self.assertRaisesRegex(RuntimeError, "the inner"):
            signer._until(lambda: signer._until(lambda: False, 150, "the inner"), 20, "the outer")
        self.assertEqual(self.cluster.now - started, 20)
        with self.assertRaisesRegex(RuntimeError, "the next"):
            signer._until(lambda: False, 30, "the next")
        self.assertEqual(self.cluster.now - started, 50)

    def test_a_lost_delivery_is_read_back(self):
        self.establish("lost")
        self.assertEqual(len(self.sent), 1)

    def test_an_unproven_or_expired_plan_stops(self):
        with self.assertRaisesRegex(state.OutcomeUnknown, "not fully proven"):
            self.establish("refused")
        self.cluster.now += 600
        self.assertRaisesRegex(RuntimeError, "expired unused.*discard", self.establish)
        self.assertEqual(len(self.sent), 1)

    def test_an_unreadable_validator_list_can_be_retried_but_a_missing_validator_stops(self):
        self.assertRaises(state.OutcomeUnknown, self.establish, "refused")
        with patch.object(self.cluster, "exec", side_effect=RuntimeError("internal command output")), \
                self.assertRaises(RuntimeError) as failure:
            self.establish()
        self.assertEqual(str(failure.exception), "Could not read Account's validator list. Run the same command again.")
        with patch.object(self.cluster, "exec", return_value='{"validators": []}'):
            self.assertRaisesRegex(RuntimeError, "lost its validators.*discard", self.establish)
        self.assertEqual(len(self.sent), 1)

    def test_a_restarted_validator_stops_before_delivery(self):
        self.assertRaises(state.OutcomeUnknown, self.establish, "refused")
        self.cluster.pod_uids[layout.GAME_SESSION] = A
        self.assertRaisesRegex(RuntimeError, "game-session-service restarted", self.establish)
        self.assertEqual(len(self.sent), 1)

    def test_readiness_mode_cannot_play(self):
        (container,) = signers.readiness_only(game_session_deployment())["spec"]["template"]["spec"]["containers"]
        self.assertEqual([row["name"] for row in container["env"]], [
            "SERVICE_SCHEMA", "FIREMUD_JWT_VERIFIER_CONFIG", "FIREMUD_GAME_SESSION_ACCOUNT_SIGNER_READINESS_ENABLED"])

    def test_the_materializer_mounts_only_its_own_inputs(self):
        _, job = signers.materializer_objects(self.cluster, self.keys, "ca", D, "m@" + SHA)
        spec = job["spec"]["template"]["spec"]
        self.assertEqual(job["spec"]["backoffLimit"], 0)
        self.assertEqual(keyring.secret_references({"spec": {"template": {"spec": spec}}}),
                         {f"{layout.MATERIALIZER}-client"})
        self.assertNotIn("jwt-signing-keys", json.dumps(job))

    def test_generated_files_are_the_ones_the_java_readers_check(self):
        """AccountFirstWalkSignerTrustFilesTest and FirstWalkBindingTest parse exactly these committed bytes."""
        trust = signers.trust_config(self.cluster, self.keys, "api ca\n")["data"]
        pods = {name: self.cluster.pod_of(name) for name in (layout.ACCOUNT, layout.GAME_SESSION)}
        readiness = signers.readiness_config(self.cluster, self.keys, "api ca\n", pods, now=1_800_000_000)["data"]
        binding, _ = signers.materializer_objects(self.cluster, self.keys, "api ca\n", D, "m")
        for path, wanted in ((ACCOUNT_TRUST, {**trust, **readiness, **verifier_config()}),
                             (MATERIALIZER_BINDING, json.loads(binding["data"]["binding.json"]))):
            self.assertEqual(json.loads(path.read_text()), wanted, f"{path.name} differs from what the tool writes")


class CoordinationTest(unittest.TestCase):
    def setUp(self):
        self.cluster = ObservedCluster(shared_keys())
        self.written, self.locks, self.held, self.account, self.stale = {}, [], False, True, 0
        self.cluster.find = lambda _kind, _name: self.written.get("row")
        self.cluster.apply = lambda rows: self.written.update(row=rows[0], locked=self.held)
        self.cluster.running = lambda _name: self.account
        original = self.cluster.exec

        def execute(name, *command, **kwargs):
            if command[0] != "cat":
                return original(name, *command, **kwargs)
            if self.stale:
                self.stale -= 1
                return "the binding before"
            return self.written["row"]["data"]["binding.json"]

        self.cluster.exec = execute

        @contextmanager
        def locked(database, lock):
            self.locks.append((database, lock))
            self.held = True
            try:
                yield
            finally:
                self.held = False

        self.cluster.locked_session = locked

    def refresh(self):
        return coordination.refresh(self.cluster, shared_keys(), lambda check, *_: self.assertTrue(check()))

    def test_first_binding_is_the_one_game_session_derives_later(self):
        receipt = self.refresh()
        raw, _ = registrations.observe(self.cluster, shared_keys(), base_config(), installation_id=D, artifact_id=E)
        self.assertEqual(receipt, {"bindingId": attestor.binding_of(json.loads(raw)["issuerCohort"])[
            "acceptedAttestationDigest"], "fence": 1})
        binding = json.loads(self.written["row"]["data"]["binding.json"])
        self.assertEqual(set(binding), {"schema", "bindingId", "fence", "primaryRunId"})
        self.assertEqual(self.locks, [])

    def test_a_run_that_was_cut_off_still_waits_until_account_sees_the_binding(self):
        first = self.refresh()
        self.stale = 2
        waited = []
        self.assertEqual(coordination.refresh(
            self.cluster, shared_keys(), lambda check, *_: waited.append([check(), check()])), first)
        self.assertEqual((waited, len(self.locks)), ([[False, True]], 1))

    def test_a_new_redis_process_raises_the_fence_under_accounts_lock(self):
        first = self.refresh()
        self.assertEqual(self.refresh(), first)
        self.assertEqual(self.locks, [])
        self.cluster.changes = {"run_id": "f" * 40}
        for self.account in (True, False):
            self.cluster.changes = {"run_id": ("e" if self.account else "d") * 40}
            self.refresh()
        self.assertEqual(json.loads(self.written["row"]["data"]["binding.json"])["fence"], 3)
        self.assertTrue(self.written["locked"])
        self.assertEqual(self.locks[0], (
            "account_service", f"firemud-first-walk-account-coordination/{first['bindingId']}"))

    def test_other_storage_is_refused(self):
        self.refresh()
        self.cluster.volumes["redis-coord"] = (str(uuid4()), str(uuid4()))
        with self.assertRaisesRegex(RuntimeError, "other volumes"):
            self.refresh()


class WholeCoordinationTest(unittest.TestCase):
    OLD, NOW, NEXT = A, B, C

    def check(self, held, *known, **options):
        """``known`` is what PostgreSQL says each time it is asked; the last answer stays."""
        answers, asked = list(known), []

        def execute(name, *command, body=None, **_):
            asked.append((name, command[command.index("--user") + 1:], body))
            return held + "\n"

        cluster = SimpleNamespace(exec=execute, sql=lambda *_: answers.pop(0) if len(answers) > 1 else answers[0])
        coordination.require_whole(cluster, shared_keys(), sleep=lambda _seconds: None, **options)
        return asked

    def test_redis_holds_the_revision_that_postgresql_confirmed_or_noted(self):
        asked = self.check(self.NOW, self.NOW)
        self.assertEqual(asked, [("redis-coord", ("coord_ops_ro", "HGET", installed_issuer_partition_key(),
                                                  "!issuer-partition-mutation-revision/v1"),
                                  shared_keys().password("coord/coord_ops_ro") + "\n")])
        self.check(self.NOW, f"{self.NOW} {self.NEXT}")
        self.check(self.NEXT, f"{self.NOW} {self.NEXT}")

    def test_an_empty_or_older_store_is_lost(self):
        for held, known in (("", self.NOW), (self.OLD, self.NOW), (self.OLD, f"{self.NOW} {self.NEXT}"),
                            (self.NOW, self.OLD), (self.NOW, "")):
            with self.subTest(held=held, known=known), self.assertRaisesRegex(coordination.CoordinationLost, "restore"):
                self.check(held, known)

    def test_a_change_during_the_check_is_looked_at_again(self):
        self.assertEqual(len(self.check(self.NEXT, self.NOW, f"{self.NOW} {self.NEXT}", self.NEXT)), 2)
        changing = (str(uuid4()) for _ in range(20))
        with self.assertRaisesRegex(RuntimeError, "all the time") as failure:
            self.check(self.NOW, *changing)
        self.assertNotIsInstance(failure.exception, coordination.CoordinationLost)

    def test_a_redis_that_does_not_answer_is_not_called_lost(self):
        with self.assertRaisesRegex(RuntimeError, "can't be read") as failure:
            self.check("LOADING Redis is loading the dataset in memory", self.NOW)
        self.assertNotIsInstance(failure.exception, coordination.CoordinationLost)

    def test_lost_data_closes_the_world_and_registers_nothing(self):
        folder, calls = private_temporary(self), []
        tool = installer.FirstWalkInstall(folder, SimpleNamespace())
        tool.registration = SimpleNamespace(revoke_before_change=lambda: calls.append("revoke"))
        with (patch.object(tool, "bind"), patch.object(tool, "refresh_coordination", lambda: self.fail("went on")),
              patch.object(coordination, "require_whole", side_effect=coordination.CoordinationLost("lost")) as looked):
            tool.require_whole_coordination()
            looked.assert_not_called()
            tool.journal.finish("issuer", {})
            with self.assertRaises(coordination.CoordinationLost):
                tool.ensure_registered()
        self.assertEqual(calls, ["revoke"])


class CharacterNamesTest(unittest.TestCase):
    def test_two_different_names_that_others_can_type(self):
        self.assertLess(installer.STEPS.index("characters"), installer.STEPS.index("cluster"))
        self.assertEqual(installer.character_names(["Ash", "Bryn"]), {"player": "Ash", "second-player": "Bryn"})
        for names, message in ((None, "--characters"), (["Ash", "aSH"], "own name"), (["Ash", "First Walker"], "one word"),
                               (["Ash", "Me"], "one word"), (["A", "Bryn"], "one word"), (["Ash\n", "Bryn"], "one word"),
                               (["Ash", "Brÿn"], "one word")):
            with self.subTest(names), self.assertRaisesRegex(RuntimeError, message):
                installer.character_names(names)

    def test_account_refuses_the_same_words(self):
        rule = (layout.REPO / "services/account-service/src/main/java/net/firedevops/firemud/accountservice/service/session/"
                "AccountDevFirstWalkAssignmentOwner.java").read_text(encoding="utf-8")
        self.assertIn('"[A-Za-z]{2,20}"', rule)
        words = re.search(r"RESERVED =\s*Set\.of\(([^)]*)\)", rule).group(1)
        self.assertEqual(set(re.findall(r"[a-z]+", words)), installer._RESERVED_NAMES)


class CreatorTermsTest(unittest.TestCase):
    def test_wording_comes_only_from_the_operator(self):
        folder = private_temporary(self)
        (folder / "in.json").write_text(json.dumps(TERMS))
        (folder / "in.txt").write_text("Your terms.\n")
        options = argparse.Namespace(creator_terms=folder / "in.json", creator_terms_document=folder / "in.txt")
        journal = state.Journal(folder)
        receipt = creator_terms.retain(folder, options, journal.operation)
        self.assertEqual(creator_terms.retain(folder, options, journal.operation), receipt)
        cluster = SimpleNamespace(cluster_uid=A, namespace_uid=B)
        row = creator_terms.configuration(folder, receipt, cluster, journal.operation)
        written = json.loads(row["data"]["terms.json"])
        self.assertEqual({name: written[name] for name in TERMS}, TERMS)
        self.assertEqual(set(written) - set(TERMS), {"schema", "publicationRequestId", "bindingRequestId", "hostedScopeId"})
        self.assertNotEqual(written["publicationRequestId"], written["bindingRequestId"])
        self.assertEqual(base64.b64decode(row["binaryData"]["document"]), b"Your terms.\n")
        self.assertEqual(json.loads(row["data"]["environment.json"])["namespaceUid"], B)
        (folder / "terms/document").write_text("Other terms.\n")
        with self.assertRaisesRegex(RuntimeError, "were changed"):
            creator_terms.configuration(folder, receipt, cluster, journal.operation)

    def test_missing_or_malformed_terms_stop_before_a_cluster_exists(self):
        self.assertLess(installer.STEPS.index("terms"), installer.STEPS.index("cluster"))
        with self.assertRaisesRegex(RuntimeError, "--creator-terms FILE"):
            creator_terms.retain(Path("/x"), argparse.Namespace(creator_terms=None, creator_terms_document=None), None)
        for changes, message in (
            ({"adultStatement": ""}, "adultStatement"), ({"operatorIdentityVersion": "1"}, "operatorIdentityVersion"),
            ({"effectiveAt": "2999-01-01T00:00:00Z"}, "past UTC"),
            ({"effectiveAt": "2026-01-31 00:00:00Z"}, "past UTC"), ({"effectiveAt": "2026-13-31T00:00:00Z"}, "past UTC"), ({"extra": 1}, "exactly these fields"),
        ):
            with self.subTest(message=message), self.assertRaisesRegex(RuntimeError, message):
                creator_terms.validate(json.dumps({**TERMS, **changes}).encode(), b"x")
        with self.assertRaisesRegex(RuntimeError, "repeats"):
            creator_terms.validate(b'{"a":1,"a":1}', b"x")
        with self.assertRaisesRegex(RuntimeError, "empty"):
            creator_terms.validate(json.dumps(TERMS).encode(), b" ")


    def test_terms_effective_at_preserves_account_microsecond_precision(self):
        for fraction in ("", ".1", ".123456", ".1234560", ".12345600", ".123456000", ".000000000"):
            with self.subTest(fraction=fraction):
                effective_at = f"2020-01-31T00:00:00{fraction}Z"
                validated = creator_terms.validate(json.dumps({**TERMS, "effectiveAt": effective_at}).encode(), b"x")
                self.assertEqual(validated["effectiveAt"], effective_at)
        for fraction in (".1234567", ".12345601", ".123456001", ".000000001", ".1234560000"):
            with self.subTest(fraction=fraction), self.assertRaisesRegex(RuntimeError, "past UTC"):
                creator_terms.validate(json.dumps({**TERMS, "effectiveAt": f"2020-01-31T00:00:00{fraction}Z"}).encode(), b"x")


class OperatorCallsTest(unittest.TestCase):
    def setUp(self):
        self.journal, self.replies, self.calls = state.Journal(private_temporary(self)), [], []

        @contextmanager
        def forward(_service, port):
            yield SimpleNamespace(port=port)

        def send(port, _keys, method, request, *, timeout):
            self.calls.append((port, method.rsplit("/", 1)[1], request))
            reply = self.replies.pop(0)
            if isinstance(reply, BaseException):
                raise reply
            return reply

        self.now = 1_800_000_000
        self.operators = owners.Operators(
            SimpleNamespace(forward=forward), SimpleNamespace(
                password=lambda name: f"secret of {name}", account=lambda name: (name, name + "@x")), self.journal,
            send=send, sleep=self.wait, clock=lambda: self.now)

    def wait(self, seconds):
        self.now += seconds

    def answer(self, outcome):
        return wire.message((1, 1), (2, self.journal.operation("assignment-player")), (3, outcome), (4, b"r"), (5, SHA))

    def assign(self):
        return self.operators.assign_character("player", E, "Ash")

    def sign_ins(self):
        """The request and context IDs of every phase call."""
        found = []
        for _, _, request in self.calls:
            primary = wire.fields(request, {1: ("v", int), 2: ("primary", bytes), 3: ("a", bytes), 4: ("b", bytes),
                                            5: ("c", bytes)})["primary"]
            row = wire.fields(primary, {1: ("request", str), 2: ("context", str), 3: ("email", str), 4: ("secret", str)})
            found.append((row["request"], row["context"]))
        return found

    def test_an_interrupted_publication_is_continued_by_the_same_sign_in(self):
        publish = self.journal.operation("draft-publish")
        name = f"playable-dev-publish-{publish}"
        unresolved = wire.message((1, 1), (2, publish), (3, "UNRESOLVED"), (4, name))
        self.replies = [unresolved, state.OutcomeUnknown("lost"), KeyboardInterrupt()]
        self.assertRaises(KeyboardInterrupt, self.operators.publish, b"receipt")
        self.operators.journal = state.Journal(self.journal._path.parent)  # The command is run again.
        self.replies = [wire.message((1, 1), (2, publish), (3, "PUBLISHED"), (4, name))]
        self.assertEqual(self.operators.publish(b"receipt"), name)
        self.assertEqual((len(self.calls), len(set(self.sign_ins()))), (4, 1))

    def test_clock_rollback_stops_publication_without_replacing_the_saved_sign_in(self):
        publish = self.journal.operation("draft-publish")
        original = self.journal.sign_in("draft-publish", self.now, owners._SAME_SIGN_IN_SECONDS)
        before = self.journal._path.read_bytes()
        self.replies = [wire.message((1, 1), (2, publish), (3, "PUBLISHED"), (4, "name"))]
        self.now -= 1
        with self.assertRaisesRegex(RuntimeError, "clock"):
            self.operators.publish(b"receipt")
        self.assertEqual(self.calls, [])
        self.assertEqual(self.journal._path.read_bytes(), before)

        self.now += 1
        self.operators.journal = state.Journal(self.journal._path.parent)
        self.assertEqual(self.operators.publish(b"receipt"), "name")
        self.assertEqual(self.sign_ins(), [original])

    def test_a_publication_is_not_repeated_after_its_sign_in_and_later_uses_a_new_one(self):
        publish = self.journal.operation("draft-publish")
        self.journal.operation("draft-commit")
        self.journal.sign_in("draft-publish", self.now, owners._SAME_SIGN_IN_SECONDS)
        before = self.journal._path.read_bytes()
        self.replies = [state.OutcomeUnknown("lost")] * 100
        started = self.now
        self.assertRaises(state.OutcomeUnknown, self.operators.publish, b"receipt")
        self.assertEqual(self.journal._path.read_bytes(), before)
        self.assertEqual((self.now - started, len(set(self.sign_ins()))), (owners._SAME_SIGN_IN_SECONDS, 1))
        self.replies = [wire.message((1, 1), (2, publish), (3, "PUBLISHED"), (4, "name"))]
        self.operators.publish(b"receipt")
        self.assertEqual(len(set(self.sign_ins())), 2)
        self.replies = [wire.message((1, 1), (2, publish), (3, "ABORTED"), (4, "name"))]
        self.assertRaisesRegex(RuntimeError, "ABORTED", self.operators.publish, b"receipt")
        self.assertEqual(self.replies, [])

    def test_a_publication_has_its_own_name_and_a_commit_has_a_uuid(self):
        publish, commit = self.journal.operation("draft-publish"), self.journal.operation("draft-commit")
        name = f"playable-dev-publish-{publish}"
        self.replies = [wire.message((1, 1), (2, publish), (3, "PUBLISHED"), (4, name)),
                        wire.message((1, 1), (2, commit), (3, "COMMITTED"), (4, B)),
                        wire.message((1, 1), (2, commit), (3, "COMMITTED"), (4, name))]
        self.assertEqual(self.operators.publish(b"receipt"), name)
        self.assertEqual(self.operators.commit(b"receipt", b"{}", SHA), B)
        self.assertRaises(RuntimeError, self.operators.commit, b"receipt", b"{}", SHA)

    def test_the_release_is_read_by_the_commit_the_owner_named(self):
        asked = []
        cluster = SimpleNamespace(sql=lambda _service, sql: asked.append(sql) or '{"templateId": 1}')
        self.assertEqual(owners.read_published_release(cluster, {"tenantId": A, "versionId": E}, B), {"templateId": 1})
        self.assertIn(f"p.source_commit_id='{B}'", asked[0])

    def test_each_person_repeats_only_their_own_operation(self):
        sent = {}
        for person, account in zip(layout.PEOPLE, (B, E, A), strict=True):
            operation = self.journal.operation(person)
            self.calls[:] = []
            self.replies = [state.OutcomeUnknown("lost"), wire.message((1, 1), (2, operation), (3, account))]
            self.assertRaises(state.OutcomeUnknown, self.operators.register_person, person)
            self.assertEqual(self.operators.register_person(person), account)
            self.assertEqual(self.calls[0], self.calls[1])
            sent[person] = wire.fields(self.calls[0][2], {1: ("v", int), **{n: (n, str) for n in (2, 3, 4, 5)}})
            self.assertEqual((sent[person][2], sent[person][5]), (operation, f"secret of {person}"))
        for field in (2, 3, 4, 5):
            self.assertEqual(len({row[field] for row in sent.values()}), 3)
        self.assertNotIn("secret", json.dumps(self.journal._body))
        self.replies = [owners.NotApplied("full")]
        with self.assertRaisesRegex(RuntimeError, "eight accounts") as refused:
            self.operators.register_person("player")
        self.assertNotIsInstance(refused.exception, state.OutcomeUnknown)

    def test_assignment_is_ordered_executed_and_read_back(self):
        done = wire.message((1, 1), (2, self.journal.operation("assignment-player")), (3, b"r"), (4, SHA))
        self.replies = [state.OutcomeUnknown("unsettled"), self.answer("HELD"), done, self.answer("COMMITTED")]
        self.assertEqual(self.assign()["receiptDigest"], SHA)
        self.assertEqual([row[:2] for row in self.calls], [
            (17669, "ReadPreseededReceipt"), (17669, "AssignPreseeded"), (17678, "AssignPreseededOperation"),
            (17669, "ReadPreseededReceipt")])
        # The creator signs in; the player is only named.
        order = wire.fields(self.calls[1][2], {1: ("v", int), **{n: (n, str) for n in (2, 3, 4, 5, 6)}})
        self.assertEqual((order[3], order[4], order[5], order[6]), ("Ash", "creator@x", "secret of creator", E))
        self.replies, self.calls[:] = [self.answer("COMMITTED")], []
        self.assign()
        self.assertEqual([row[1] for row in self.calls], ["ReadPreseededReceipt"])

    def test_only_a_final_refusal_of_the_order_retires_its_operation(self):
        first, other = (self.journal.operation(f"assignment-{person}") for person in layout.PLAYERS)
        self.replies = [owners.NotApplied("not settled"), state.OutcomeUnknown("lost")]
        self.assertRaises(state.OutcomeUnknown, self.assign)
        self.assertEqual(self.journal.operation("assignment-player"), first)
        self.replies = [owners.NotApplied("not settled"), owners.NotApplied("final")]
        self.assertRaisesRegex(RuntimeError, "uses a new operation", self.assign)
        self.assertNotEqual(self.journal.operation("assignment-player"), first)
        self.assertEqual(self.journal.operation("assignment-second-player"), other)

    def test_a_player_who_has_not_joined_is_told_apart_from_an_unknown_result(self):
        operation = self.journal.operation("assignment-player")
        refusal = (1, 1), (2, operation), (6, 1)
        self.replies = [state.OutcomeUnknown("unsettled"), wire.message(*refusal)]
        self.assertRaises(owners.PlayerNotEligible, self.assign)
        self.assertEqual(self.journal.operation("assignment-player"), operation)
        for unclear in (wire.message((1, 1), (2, operation)), wire.message(*refusal, (3, "HELD")),
                        wire.message((1, 1), (2, operation), (6, 3))):
            self.replies = [state.OutcomeUnknown("unsettled"), unclear]
            self.assertRaises(state.OutcomeUnknown, self.assign)
        self.assertEqual({row[1] for row in self.calls}, {"ReadPreseededReceipt", "AssignPreseeded"})

    def test_a_taken_name_ordered_nothing(self):
        operation = self.journal.operation("assignment-player")
        self.replies = [state.OutcomeUnknown("unsettled"), wire.message((1, 1), (2, operation), (6, 2))]
        with self.assertRaisesRegex(RuntimeError, "already has that name") as refused:
            self.assign()
        self.assertNotIsInstance(refused.exception, state.OutcomeUnknown)
        self.assertEqual(self.journal.operation("assignment-player"), operation)

    def test_a_draft_reply_is_a_receipt_a_final_refusal_or_unknown(self):
        self.replies = [wire.message((1, 1), (2, b"receipt")), wire.message((1, 1), (3, 1))]
        self.assertEqual(self.operators.create_initial_draft(b"request"), b"receipt")
        self.assertIsNone(self.operators.create_initial_draft(b"request"))
        for unclear in (wire.message((1, 1)), wire.message((1, 1), (2, b"receipt"), (3, 1)),
                        wire.message((1, 1), (3, 2))):
            self.replies = [unclear]
            self.assertRaises(state.OutcomeUnknown, self.operators.create_initial_draft, b"request")

    def test_accepted_terms_echo_exactly_what_was_shown(self):
        shown = {"creatorPartyId": C, "termsVersionId": D, "documentDigest": SHA, "operatorLegalIdentity": "Example",
                 "operatorIdentityVersion": 3, "adultStatementDigest": SHA}
        self.replies = [wire.message((1, 1), (2, self.journal.operation("creator-terms-acceptance")), (3, E), (4, C))]
        self.assertEqual(self.operators.accept_creator_terms(shown)["creatorPartyId"], C)
        sent = wire.fields(self.calls[0][2], {1: ("v", int), 2: ("p", bytes), 10: ("confirms", int), 11: ("accepts", int),
                                             8: ("version", int), **{n: (str(n), str) for n in (3, 4, 5, 6, 7, 9)}})
        self.assertEqual((sent["4"], sent["5"], sent["6"], sent["7"], sent["version"], sent["9"], sent["confirms"],
                          sent["accepts"]), (C, D, SHA, "Example", 3, SHA, 1, 1))


class ProtectedFilesTest(unittest.TestCase):
    def test_copies_are_plain_read_only_and_follow_the_projection(self):
        root, script = private_temporary(self), layout.OVERLAY / "protected-files.sh"
        env = {"PATH": f"{root}:/usr/bin:/bin", "PROTECTED_FILES_ROOT": str(root)}
        (root / "install").write_text(
            "#!/bin/bash\n"
            f"if [[ -e {root}/failing && ${{!#}} == */token ]]; then : >\"${{!#}}\"; touch {root}/failed; exit 1; fi\n"
            'exec /usr/bin/install "$@"\n')
        (root / "install").chmod(0o755)
        for folder in ("source/trust", "source/readiness", "source/token", "protected/etc", "protected/token"):
            (root / folder).mkdir(parents=True)

        def project(folder, generation, files):
            target = root / "source" / folder / f"..{generation}"
            target.mkdir()
            for name, content in files.items():
                (target / name).write_text(content)
            (root / "source" / folder / "..new").symlink_to(target.name)
            (root / "source" / folder / "..new").rename(root / "source" / folder / "..data")

        def ready():
            return subprocess.run(["bash", str(script), "check"], env=env, check=False).returncode == 0

        def wait(check):
            deadline = time.monotonic() + 40
            while not check():
                self.assertLess(time.monotonic(), deadline)
                time.sleep(0.1)

        self.assertFalse(ready())
        project("trust", "1", {"binding.json": "{}", "serving-ca.pem": "ca", "materializer.properties": "a=b"})
        project("token", "1", {"token": "one"})
        # Its own process group, so that its sleep ends with it.
        process = subprocess.Popen(["bash", str(script)], env=env, start_new_session=True)
        self.addCleanup(process.wait)
        self.addCleanup(lambda: os.killpg(process.pid, signal.SIGKILL))
        wait(ready)
        token = root / "protected/token/token"
        binding = root / "protected/etc/account-jwt-api/binding.json"
        self.assertEqual((binding.lstat().st_mode & 0o7777, binding.is_symlink()), (0o440, False))
        # Account refuses a file whose directory anybody may write to, root included.
        self.assertEqual(binding.parent.stat().st_mode & 0o777, 0o555)
        self.assertEqual((token.read_text(), token.stat().st_mode & 0o7777), ("one", 0o440))
        self.assertFalse((root / "protected/etc/account-jwt-readiness/binding.properties").exists())
        # A copy that fails leaves the published token alone, and a later round repairs it.
        (root / "failing").touch()
        project("token", "2", {"token": "two"})
        wait((root / "failed").exists)
        time.sleep(0.5)
        self.assertEqual(token.read_text(), "one")
        (root / "failing").unlink()
        project("readiness", "1", {"readiness.properties": "c=d", "validator-inventory.json": "{}"})
        wait(lambda: token.read_text() == "two"
             and (root / "protected/etc/account-jwt-api/validator-inventory.json").exists())


class OverlayAgainstSourcesTest(unittest.TestCase):
    """Every setting, mount and port of the overlay must be one that the Java sources really read."""

    @classmethod
    def setUpClass(cls):
        import yaml

        if not KUBECTL:
            raise unittest.SkipTest("kubectl is not installed")
        raw = subprocess.check_output([KUBECTL, "kustomize", str(layout.OVERLAY)], text=True, timeout=60)
        cls.objects = [row for row in yaml.safe_load_all(raw) if row]
        cls.ports_source = (layout.REPO / "services/common-security/src/main/java/net/firedevops/firemud/common/firstwalk"
                            / "FirstWalkPorts.java").read_text()
        text = "\n".join(
            path.read_text(encoding="utf-8") for folder in ("services", "libs") if (layout.REPO / folder).is_dir()
            for path in (layout.REPO / folder).glob("*/src/main/**/*") if path.suffix in (".java", ".yml", ".properties"))
        cls.text = text

        def env(name):
            return name.replace("-", "_").replace(".", "_").upper()

        # Spring reads a setting's dashes as underscores, or as nothing.
        names = set(re.findall(r"firemud(?:\.[a-z0-9-]+)+", text))
        cls.settings = {env(name) for name in names} | {env(name.replace("-", "")) for name in names}
        # A name put together from two literals, such as "firemud.first-walk." and "pod-ip".
        literals = set(re.findall(r'"([a-z0-9]+(?:[.-][a-z0-9]+)*)"', text))
        cls.starts = {env(name) + "_" for name in re.findall(
            r'(?:prefix\s*=\s*"|")(firemud(?:\.[a-z0-9-]+)+)\.?"', text)}
        cls.ends = {env(name) for name in literals} | {env(name.replace("-", "")) for name in literals}
        cls.settings |= set(re.findall(r"\b[A-Z][A-Z0-9]*(?:_[A-Z0-9]+)+\b", text))
        # Bound classes: their prefix is a literal, their fields are not.
        cls.prefixes = tuple(env(name) + "_" for name in re.findall(
            r'@ConfigurationProperties\(\s*(?:prefix\s*=\s*)?"([a-z0-9.-]+)"', text))

    def settle(self, missing, what):
        self.assertFalse(sorted(missing), f"{what} that no Java source reads")

    def test_settings_without_a_default_are_supplied(self):
        """A service does not start while a ${NAME} in its application.yml has neither a value nor a default."""
        shared = {row["metadata"]["name"]: set(row.get("data", ())) for row in self.objects if row["kind"] == "ConfigMap"}
        for name, item in manifests.deployments(self.objects).items():
            if name not in layout.SERVICES:
                continue
            (container,) = item["spec"]["template"]["spec"]["containers"]
            supplied = {row["name"] for row in container["env"]}
            for source in container.get("envFrom") or ():
                supplied |= shared.get(source.get("configMapRef", {}).get("name"), set())
            needed = set()
            for path in (layout.REPO / "services" / name / "src/main/resources").glob("application*.yml"):
                needed |= set(re.findall(r"\$\{([A-Z][A-Z0-9_]*)\}", path.read_text(encoding="utf-8")))
            self.assertFalse(sorted(needed - supplied), f"{name} needs settings that the overlay does not supply")

    def test_settings(self):
        used = {row["name"] for name, item in manifests.deployments(self.objects).items() if name in layout.SERVICES
                for row in item["spec"]["template"]["spec"]["containers"][0].get("env", ())
                if not row["name"].startswith(("SPRING_", "MANAGEMENT_"))}  # Spring's own.
        used.add("FIREMUD_GAME_SESSION_ACCOUNT_SIGNER_READINESS_ENABLED")  # Set by the signer step alone.
        self.settle({name for name in used if name not in self.settings and not name.startswith(self.prefixes)
                     and not any(name.startswith(start) and name.removeprefix(start) in self.ends
                                 for start in self.starts)}, "Settings")

    def test_mounts(self):
        containers = [item["spec"]["template"]["spec"]["containers"][0]
                      for name, item in manifests.deployments(self.objects).items() if name in layout.SERVICES]
        # A path that a setting names is covered by test_settings.
        named = {row.get("value") for container in containers for row in container.get("env", ())}
        used = {mount["mountPath"] for container in containers for mount in container["volumeMounts"]
                if "/firemud" in mount["mountPath"]} - named
        self.settle({path for path in used if path not in self.text and f'"{path.rsplit("/", 1)[1]}' not in self.text},
                    "Mounts")

    def test_private_ports(self):
        known = {int(port): name for name, port in re.findall(r"int ([A-Z_]+) = (17\d{3});", self.ports_source)}
        operators = {port for port, name in known.items() if name.endswith("OPERATOR")}
        opened = {}
        for row in self.objects:
            if row["kind"] == "Service":
                opened.update({port["port"]: row["metadata"]["name"] for port in row["spec"]["ports"]
                               if 17600 <= port["port"] < 17700})
        self.assertFalse(opened.keys() & ({*layout.OPERATOR_PORTS.values(), layout.ASSIGNMENT_OPERATOR_PORT} | operators))
        self.assertLessEqual(operators, {*layout.OPERATOR_PORTS.values(), layout.ASSIGNMENT_OPERATOR_PORT})
        for port in opened.keys() & known.keys():
            self.assertTrue(known[port].startswith(opened[port].removesuffix("-service").split("-management")[0].split(
                "-scripting")[0].replace("-", "_").upper()), (port, known[port]))
        self.assertFalse(sorted(known.keys() - opened.keys() - operators), "Private listeners without a Service port")
        self.settle({str(port) for port in opened.keys() - known.keys()}, "Ports")


ROUTE = world_content.route(world_content.EXAMPLE.read_bytes())


def proof_route(start, far):
    world = example_world()
    world["rooms"]["schoolroom"]["name"], world["rooms"]["forest-clearing"]["name"] = start, far
    return world_content.route(json.dumps(world).encode())


class ScriptedWorld:
    """Members and positions of each account, as typed over one connection per player."""

    def __init__(self, room=None, route=ROUTE, title="The clearing"):
        self.route, self.title, room = route, title, room or route.start
        self.rooms = dict.fromkeys(layout.PLAYERS, room)
        self.lines, self.stuck, self.members, self.together = [], False, set(), 0
        self.playing, self.brackets = set(), 0

    @contextmanager
    def player(self, name, person=None):
        who = [person]
        shown = world_content.telnet_text if name == "telnet" else str

        def send(line, expected, _label, _timeout):
            verb = line.split()[0]
            if verb == "LOGIN":
                (who[0],) = (row for row in layout.PEOPLE if line == f"LOGIN {row}@x secret of {row}")
            self.lines.append(f"{who[0]}: {verb if verb == 'LOGIN' else line}")
            if verb == "JOIN":
                self.members.add(who[0])
            elif verb == "PLAY":
                assert who[0] in self.members
                self.playing.add(who[0])
                self.together = max(self.together, len(self.playing))
            elif verb == "LOGOUT":
                self.playing.discard(who[0])
                assert expected == ["OK LOGOUT", *(["DISCONNECT logout"] if name == "telnet" else [])]
            elif verb == "MOVE" and not self.stuck:
                self.rooms[who[0]] = self.route.far if line.endswith("EAST") else self.route.start
            elif verb == "HELP":
                topic = "HELP CLEARING" if line == "HELP" else shown(self.title)
                assert topic in expected
            return (f"{expected[0]}\n\x1b[1mRoom: {shown(self.rooms.get(who[0], ''))} (ID: 7)\x1b[0m\r\n"
                    f"Long: Between the {self.route.start} and the {self.route.far}.\r\nRoom: Pantry\r\n")

        yield proof.Player(name, send)

    def telnet(self, *_args):
        return self.player("telnet")

    def browser(self, *_args):
        return self.player("websocket")

    def websocket(self, *_args):
        self.lines.append("PUBLIC SOCKET")
        return {"transport": "websocket", "refused": "CONNECT_TOKEN_MISSING"}


class WalkingProofTest(unittest.TestCase):
    keys = SimpleNamespace(sign_in=lambda name: (name + "@x", f"secret of {name}"))

    def test_a_room_in_the_description_cannot_replace_a_wrong_or_missing_header(self):
        for header in ("Room: Elsewhere (ID: 9)", "Short: A door"):
            with self.assertRaisesRegex(RuntimeError, "LOOK"):
                answer = f"OK LOOK\n{header}\nLong: A sign\nOK LOOK\nRoom: {ROUTE.start}\n"
                proof.Player("telnet", lambda *_, answer=answer: answer).look(ROUTE)

    def walk(self, world, restart=lambda: None, unchecked=layout.PLAYERS):
        @contextmanager
        def playing():
            before = len(world.playing)
            yield
            self.assertEqual(len(world.playing), before + 1)
            world.brackets += 1

        return proof.walking_proof(None, self.keys, restart, unchecked=unchecked, route=world.route, topics={"clearing": world.title},
                                   checked=lambda person: world.lines.append(f"{person}: CHECKED"),
                                   telnet=world.telnet, browser=world.browser, websocket=world.websocket, playing=playing)

    def test_joining_never_plays(self):
        world = ScriptedWorld()
        proof.join_world(None, self.keys, "second-player", telnet=world.telnet)
        self.assertEqual(world.lines, [f"second-player: {line}" for line in (
            "LOGIN", "WORLDS", "REALMS first-walk/school-and-forest", "JOIN first-walk/school-and-forest", "LOGOUT")])
        self.assertEqual(world.members, {"second-player"})

    def test_two_players_then_a_browser_then_restart(self):
        world, restarts = ScriptedWorld(), []
        sessions = self.walk(world, lambda: restarts.append(len(world.lines)))
        self.assertEqual([(row["transport"], row.get("player")) for row in sessions], [
            ("telnet", "player"), ("telnet", "second-player"), ("websocket", "second-player"), ("websocket", None),
            ("telnet", "player"), ("websocket", "second-player")])
        for row in sessions[:2]:
            self.assertEqual(row["rooms"], [ROUTE.start, ROUTE.far, ROUTE.start, ROUTE.far])
        self.assertEqual(sessions[2]["rooms"], [ROUTE.far, ROUTE.start, ROUTE.far])
        self.assertEqual((world.together, world.playing, world.brackets), (2, set(), 5))
        self.assertEqual(sum(line.endswith("LOGIN") for line in world.lines), 5)
        # Each MOVE by the second player, including both browser moves, must be observed before the next one.
        moves = [i for i, line in enumerate(world.lines) if line.startswith("second-player: MOVE ")]
        self.assertEqual(len(moves), 5)
        for index in moves:
            self.assertEqual(world.lines[index + 1:index + 3], ["second-player: LOOK", "player: LOOK"])
        self.assertEqual(world.lines.count("player: LOOK"), 11)
        self.assertEqual(world.lines[restarts[0]:][:1], ["player: LOGIN"])
        self.assertEqual([line for line in world.lines if line.startswith("player: ")][:11], [f"player: {line}" for line in (
            "LOGIN", "WORLDS", "REALMS first-walk/school-and-forest", "JOIN first-walk/school-and-forest", "PLAY first-walk/school-and-forest", "HELP",
            "HELP CLEARING", "LOOK",
            "CHECKED", "MOVE EAST", "LOOK")])
        self.assertEqual([line for line in world.lines if "CHECKED" in line], [
            f"{person}: CHECKED" for person in layout.PLAYERS])
        self.assertFalse(any(line.startswith("creator") for line in world.lines))
        self.assertEqual(len(restarts), 1)
        self.assertNotIn("secret", json.dumps(sessions))

    def test_a_return_from_a_third_room_checks_both_players_before_any_move(self):
        for person in layout.PLAYERS:
            world = ScriptedWorld(ROUTE.far)
            world.rooms[person] = "Pantry"
            before = world.rooms.copy()
            with self.subTest(person=person), self.assertRaisesRegex(RuntimeError, f"play.*{person}.*{ROUTE.start}.*{ROUTE.far}"):
                self.walk(world, unchecked=[])
            self.assertEqual(world.rooms, before)
            self.assertEqual([line for line in world.lines if line.endswith("LOOK")], [f"{p}: LOOK" for p in layout.PLAYERS])
            self.assertFalse(any("MOVE" in line or "CHECKED" in line for line in world.lines))

    def test_a_version_is_accepted_only_when_every_player_sees_a_room(self):
        def check(telnet):
            proof.still_there(None, self.keys, lambda: nullcontext(SimpleNamespace(play=nullcontext)), out=lambda _: None,
                              telnet=telnet, tries=1)

        world = ScriptedWorld("Pantry")  # Whoever played may have left the two rooms of the walk.
        check(world.telnet)
        self.assertEqual([line for line in world.lines if line.endswith("LOOK")], [f"{p}: LOOK" for p in layout.PLAYERS])

        @contextmanager
        def without_a_room(*_args):
            yield proof.Player("telnet", lambda _line, expected, _label, _timeout: f"{expected[0]}\nLong: Fog.\r\n")

        with self.assertRaisesRegex(RuntimeError, "did not show a room"):
            check(without_a_room)

    def test_names_and_titles_may_hold_characters_that_telnet_shows_in_another_form(self):
        route = proof_route("The Heron\u2019s Ford", "\u0141\xf3d\u017a \u2014 Quay \u6e21")
        world = ScriptedWorld(route=route, title="\u201cThe clearing\u201d")
        sessions = self.walk(world)
        self.assertEqual({row["transport"] for row in sessions[:3]}, {"telnet", "websocket"})
        for row in sessions[:3]:
            self.assertLessEqual(set(row["rooms"]), {route.start, route.far})

    def test_smoke_walks_once_on_each_connection_and_never_restarts(self):
        world = ScriptedWorld()

        def prove():
            return proof.smoke_proof(None, self.keys, route=ROUTE, telnet=world.telnet, browser=world.browser, websocket=world.websocket)

        self.assertEqual([(row["transport"], row.get("rooms")) for row in prove()], [
            ("telnet", [ROUTE.start, ROUTE.far]), ("websocket", [ROUTE.start, ROUTE.far]),
            ("websocket", None)])
        self.assertEqual((world.together, world.playing), (2, set()))
        for person in layout.PLAYERS:
            self.assertEqual(world.lines.count(f"{person}: MOVE EAST"), 1)
        with self.assertRaisesRegex(RuntimeError, "started in Forest"):
            prove()

    @staticmethod
    @contextmanager
    def connected(transport, answers):
        """The real reader of each connection, with a server that sends these answers."""
        ours, theirs = socket.socketpair()
        with ours, theirs, patch("builtins.print"):
            if transport == "telnet":
                def serve():
                    for answer in answers:
                        theirs.recv(4096)
                        theirs.sendall(answer.replace("\n", "\r\n").encode("iso-8859-1"))

                thread = threading.Thread(target=serve, daemon=True)
                thread.start()
                cluster = SimpleNamespace(forward=lambda *_: nullcontext(SimpleNamespace(port=0)))
                with (patch.object(proof, "open_telnet_socket", return_value=ours),
                      proof.telnet_player(cluster, SimpleNamespace(root=Path("/none"))) as player):
                    yield player
                thread.join(5)
            else:
                left, waiting = iter(answers), []

                def receive():
                    if waiting:
                        return waiting.pop()
                    raise TimeoutError

                player = proof.BrowserPlayer(0)
                player.socket = SimpleNamespace(
                    sock=ours, settimeout=lambda _seconds: None, recv=receive, send=lambda _line: waiting.append(next(left)))
                yield player

    def test_authored_text_that_looks_like_a_failure_is_only_text(self):
        body = "ERROR 7 is on the brass plate.\nDISCONNECT the lamp first."
        for transport in ("telnet", "websocket"):
            with self.subTest(transport), self.connected(transport, (
                "OK HELP\nCommands:\n- LOOK: See.\nTopics:\n- HELP LAMP: The lamp\n\n",
                f"OK HELP\nThe lamp\n\n{body}\n\n",
                f"OK LOOK\nRoom: {ROUTE.start} (ID: R-7)\nShort: {body}\nLong: {body}\n\n",
                f"OK MOVE\nYou move east.\nRoom: {ROUTE.far} (ID: R-8)\nShort: {body}\nLong: {body}\n\n",
                f"OK LOOK\nRoom: {ROUTE.far} (ID: R-8)\nShort: {body}\nLong: {body}\n\n",
            )) as player:
                player.help({"lamp": "The lamp"})
                self.assertEqual(player.look(ROUTE), ROUTE.start)
                self.assertEqual(player.walk(ROUTE.start, ROUTE), ROUTE.far)
            for failure in ("ERROR UNAVAILABLE Try again.\n", "DISCONNECT idle\n", f"ERROR UNAVAILABLE\nOK LOOK\nRoom: {ROUTE.start}\n"):
                with (self.subTest(transport, failure=failure), self.connected(transport, (failure,)) as player,
                      self.assertRaisesRegex(RuntimeError, "failed explicitly")):
                    player.look(ROUTE)
            # The other commands' answers hold no authored text.
            with (self.subTest(transport, line="REALMS"), self.connected(transport, ("OK REALMS\nERROR UNAVAILABLE\n",)) as player,
                  self.assertRaisesRegex(RuntimeError, "failed explicitly")):
                player.say("REALMS x", "OK REALMS", "REALMS")

    def test_a_browser_command_sets_one_deadline_across_control_frames(self):
        player = proof.BrowserPlayer(0)
        with (
            patch.object(proof, "time", SimpleNamespace(monotonic=lambda: 100)),
            patch.object(proof, "send_websocket_command_and_expect") as send,
        ):
            player.say("LOOK", "OK LOOK", "LOOK", 20)
        send.assert_called_once()
        self.assertEqual(send.call_args.kwargs["monotonic_deadline"], 120)

    def test_a_browser_signs_in_through_gateway_and_never_shows_its_token(self):
        seen = []

        class Gateway(BaseHTTPRequestHandler):
            def do_GET(self):
                size = int(self.headers.get("Content-Length") or 0)
                path = self.path.removeprefix("/api/account/auth")
                seen.append((self.command, path, self.headers.get("Origin"), self.headers.get("Authorization"),
                             json.loads(self.rfile.read(size)) if size else None))
                data = {"/player-bootstrap": {"bootstrapToken": "t0ken"},
                        "/bootstrap/worlds": [{"tenantSlug": "first-walk", "worldSlug": layout.WORLD_SLUG}],
                        "/connect-token": {}}.get(path, [{"connectScopeId": A}])
                self.send_response(200)
                if path == "/connect-token":
                    self.send_header("Set-Cookie", "Firemud-Connect-Token=once; Secure; HttpOnly")
                self.end_headers()
                self.wfile.write(json.dumps({"data": data}).encode())

            do_POST = do_GET

            def log_message(self, *_args):
                pass

        server = ThreadingHTTPServer(("127.0.0.1", 0), Gateway)
        threading.Thread(target=server.serve_forever, daemon=True).start()
        self.addCleanup(server.server_close)
        self.addCleanup(server.shutdown)
        player = proof.BrowserPlayer(server.server_port)
        opened, typed = [], []
        fake = SimpleNamespace(create_connection=lambda url, **options: opened.append((url, options)))
        with (patch.dict(sys.modules, {"websocket": fake}),
              patch.object(proof, "send_websocket_command_and_expect",
                           lambda _ws, _seen, line, expected, *_a, **_k: typed.append(line) or expected[0])):
            player.enter(("second@playable-dev.invalid", "secret"))
        self.assertEqual([(row[0], row[1]) for row in seen], [
            ("POST", "/player-bootstrap"), ("GET", "/bootstrap/worlds"),
            ("GET", f"/bootstrap/worlds/{layout.WORLD_SLUG}/realms?tenantSlug=first-walk"), ("POST", "/connect-token")])
        self.assertEqual({row[2] for row in seen}, {proof.LOCAL_ORIGIN})
        self.assertEqual([row[3] for row in seen], [None, *["Bearer t0ken"] * 3])
        self.assertEqual(seen[3][4]["connectScopeId"], A)
        self.assertEqual(opened, [(f"ws://127.0.0.1:{server.server_port}/ws/game", {
            "timeout": 30, "origin": proof.LOCAL_ORIGIN, "cookie": "Firemud-Connect-Token=once",
            "subprotocols": ["firemud.play", seen[3][4]["requestId"]]})])
        self.assertEqual(typed, ["LOGIN", f"PLAY first-walk/{layout.WORLD_SLUG}"])
        self.assertNotRegex(json.dumps(player.log), "t0ken|once|secret")

    def test_a_lost_position_of_either_player_fails(self):
        for person in layout.PLAYERS:
            world = ScriptedWorld()
            with self.assertRaisesRegex(RuntimeError, f"of the {person} did not survive"):
                self.walk(world, lambda world=world, person=person: world.rooms.update({person: ROUTE.start}))

    def test_wrong_first_room_and_a_stuck_move_fail(self):
        with self.assertRaisesRegex(RuntimeError, "started in"):
            self.walk(ScriptedWorld(ROUTE.far))
        world = ScriptedWorld()
        world.stuck = True
        with world.player("telnet", "player") as player, self.assertRaisesRegex(RuntimeError, "did not leave"):
            clock = iter(range(0, 1000, 5))
            player.walk(ROUTE.start, ROUTE, clock=lambda: next(clock), sleep=lambda _s: None)
        self.assertEqual(world.lines.count("player: MOVE EAST"), 1)


if __name__ == "__main__":
    unittest.main()
