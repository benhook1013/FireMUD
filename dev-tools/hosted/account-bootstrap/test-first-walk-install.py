"""The first-walk install tool against fakes: order, refusals, resume and key custody. No cluster."""

import argparse
import base64
import io
import json
import shutil
import socket
import subprocess
import sys
import tempfile
import unittest
from contextlib import contextmanager, redirect_stdout
from hashlib import sha256
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch
from uuid import uuid4

sys.path.insert(0, str(Path(__file__).resolve().parent / "first-walk"))

import first_walk_attestor as attestor
import first_walk_cluster as clusters
import first_walk_coordination as coordination
import first_walk_install as installer
import first_walk_keys as keyring
import first_walk_layout as layout
import first_walk_manifests as manifests
import first_walk_migration as migration
import first_walk_operators as owners
import first_walk_proof as proof
import first_walk_registration as registrations
import first_walk_signer as signers
import first_walk_state as state
import first_walk_terms as creator_terms
import first_walk_wire as wire
from cryptography import x509
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.asymmetric import padding
from cryptography.x509.oid import ExtendedKeyUsageOID
from kind_coordination_live_readback import expected_installed_configuration

A, B, C, D, E = (f"{n}{n}{n}{n}{n}{n}{n}{n}-1111-4111-8111-111111111111" for n in "abcde")
SHA = "sha256:" + "1" * 64
JAVA_ARTIFACT = layout.REPO / (
    "services/world-management-service/src/test/resources/controlled-first-walk-installation.json")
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
        operator = x509.load_pem_x509_certificate(keys.read("operator/tls.crt"))
        with self.assertRaises(ValueError):
            operator.verify_directly_issued_by(authority)
        operator.verify_directly_issued_by(x509.load_pem_x509_certificate(keys.read("operator-ca/ca.crt")))

    def test_private_authority_never_enters_the_cluster(self):
        keys = shared_keys()
        rows = [*keys.secrets(base_config()), *keys.public_config()]
        values = {base64.b64decode(value) for row in rows for value in {**row.get("data", {}), **row.get("binaryData", {})}
                  .values() if row["kind"] == "Secret"}
        for name in ("workload-ca/ca.key", "operator-ca/ca.key", "operator/tls.key", "harness/tls.key",
                     "attestor/private.pem"):
            self.assertNotIn(keys.read(name), values)
        for password in ("postgres", "creator", "migration-redis", "migration-postgres"):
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
        rows = manifests.deployments(manifests.pinned_overlay(self.objects, self.images))
        self.assertEqual({row["spec"]["replicas"] for row in rows.values()}, {0})
        used = set().union(*(keyring.secret_references(row) for row in rows.values()))
        self.assertEqual(used, (keyring.SECRET_OWNERS.keys() | keyring.PUBLIC_SECRETS)
                         - {f"{layout.MATERIALIZER}-client"})
        flagged = {name for name, row in rows.items() if "FIREMUD_FIRST_WALK_ENABLED" in json.dumps(row)}
        self.assertEqual(flagged, set(layout.SERVICES))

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
                manifests.pinned_overlay(objects, self.images)

    def test_migration_pods_reuse_the_final_volumes_without_a_network_database(self):
        rows = manifests.deployments(manifests.pinned_overlay(self.objects, self.images))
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

    def test_secrets_travel_only_through_standard_input(self):
        keys = shared_keys()
        self.cluster.apply(keys.secrets(base_config()))
        self.cluster.admin_sql("postgres", migration.roles_sql(lambda name: keys.password(f"database/{name}")))
        registrations.RedisReader(self.cluster, keys, "redis-coord")("PING")
        argv = json.dumps([call[0] for call in self.calls])
        secrets = [value for value in json.loads(keys.read("passwords.json")).values()] + ["admin-password"]
        self.assertFalse([value for value in secrets if value in argv])
        self.assertTrue(self.calls[1][1].startswith("admin-password\n"))


class FakeOperators:
    """World's registration owner in memory."""

    def __init__(self, events):
        self.events, self.rows, self.lose_reply, self.keep_active = events, [], False, False

    def read_registration(self, wanted=""):
        rows = [row for row in self.rows if wanted in ("", row["digest"])]
        return dict(rows[-1]) if rows else None

    def register(self, artifact):
        self.events.append("register")
        self.rows.append({"revision": len(self.rows) + 1, "digest": wire.digest(artifact), "revoked": False,
                          "artifact": artifact})
        if self.lose_reply:
            raise state.OutcomeUnknown("lost")

    def revoke(self, revision, _digest):
        self.events.append("revoke")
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
            SimpleNamespace(items=lambda *_: self.world), self.operators, self.journal)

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
        self.cluster = SimpleNamespace(folder=self.folder, sql=lambda *_args, **_kw: "row")
        self.current = dict(self.binding)

    @contextmanager
    def serving(self):
        journal = SimpleNamespace(registration={"digest": SHA})
        grant = {"accountId": B, "tenantId": C, "playableStateNamespaceId": D}
        with (
            patch.object(attestor, "current_binding", lambda *_: self.current),
            patch.object(attestor, "decode_original_initial_account", lambda _raw: (self.owner, self.target, {})),
            redirect_stdout(io.StringIO()),
            attestor.serve_initial_account(self.cluster, self.keys, None, journal, grant) as serving,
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
        self.scope = None

    def apply(self, objects):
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
        if "start_session_operator_attempt" in statement:
            for state_name, operations in (("LOST", self.lost), ("PENDING", self.attempted)):
                if any(f"'first-walk-launch-{value}'" in statement for value in operations):
                    return state_name
            return ""
        return json.dumps({"pointers": [[layout.WORLD_SLUG, layout.REALM_SLUG, "OPEN", True]], "issuers": 1, "realm": [D]})


class FakeServiceOperators(FakeOperators):
    def __init__(self, events, cluster):
        super().__init__(events)
        self.cluster, self.fail_after = cluster, None

    def _event(self, name, value):
        self.events.append(name)
        if self.fail_after == name:
            self.fail_after = None
            raise state.OutcomeUnknown(name)
        return value

    def create_creator(self):
        return self._event("creator", B)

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

    def prepare(self, _receipt):
        return self._event("prepare", (reviewed_draft(), SHA))

    def commit(self, _receipt, _digest):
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

    def assign_character(self):
        return self._event("assignment", {"character": "x"})


def reviewed_draft(**changes):
    content = {**installer.reviewed_content(), **changes}
    rows = [{"region": {"name": content["region"]}}, {"zone": {"name": content["zone"], "regionId": "r"}}]
    rows += [{"aggregateId": room["name"], "room": {"zoneId": "z", **room}} for room in content["rooms"]]
    rows += [{"roomExit": {"fromRoomId": row["from"], "toRoomId": row["to"], "direction": row["direction"]}}
             for row in content["exits"]]
    return wire.canonical({"revisions": [
        {"owner": "WORLD_MANAGEMENT", "payload": json.dumps({"aggregateType": "x", "logicalRevisionId": A, **row})}
        for row in rows]})


TERMS = {
    "operatorLegalIdentity": "Example Person", "operatorIdentityVersion": 1, "publicationEvidenceReference": "file 1",
    "noticeEvidenceReference": "file 2", "effectiveAt": "2026-01-31T00:00:00Z", "adultStatement": "I am an adult.",
    "adultStatementPolicyReference": "policy 1", "adultStatementPolicyVersion": 1,
}
FULL_ORDER = [
    "keys", "create cluster", "images", "apply ConfigMap,Secret", "apply ConfigMap,Secret", "apply Overlay", "patch",
    "migrate", "start postgres", "create databases", *(f"start {name}" for name in layout.REDIS), "coordination",
    f"start {layout.ACCOUNT}", f"start {layout.GAME_DESIGN}", "signer", "creator", "read terms", "accept terms",
    "coordination", "tenant", "draft", "apply ConfigMap",
    f"start {layout.WORLD}", f"start {layout.ENTITY}", f"start {layout.AUTOMATION}", f"start {layout.GAME_LOGIC}",
    "deliver", "prepare", "commit", "publish", f"start {layout.GAME_SESSION}", "coordination", "register",
    "coordination", "claim", "launch", "coordination", "assignment", "revoke", f"start {layout.GATEWAY}",
    f"start {layout.TCP_PROXY}", "coordination", "register", "coordination", "walk",
]


class InstallOrderTest(unittest.TestCase):
    def setUp(self):
        self.folder, self.events = private_temporary(self), []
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
            (installer.FirstWalkInstall, "step_cluster", lambda _t: events.append("create cluster") or {}),
            (installer.FirstWalkInstall, "step_images", lambda _t: events.append("images") or {
                "driver": "d", "materializer": "m", "workloads": {}}),
            (installer, "trust_config", lambda *_: {"kind": "ConfigMap", "metadata": {"name": "trust"}}),
            (coordination, "refresh", lambda *_: events.append("coordination") or {"bindingId": SHA, "fence": 1}),
            (manifests, "deployments", lambda _objects: {layout.GAME_SESSION: {}}),
            (installer, "SignerLifecycle", lambda *_a, **_k: SimpleNamespace(
                establish=lambda: events.append("signer") or {"signer": "ACTIVE"})),
            (manifests, "pinned_overlay", lambda objects, _images: objects),
            (migration, "run_migration", migrate), (migration, "storage_pins", lambda _c: {}),
            (migration, "require_verified", lambda *_: None),
            (migration, "create_databases", create_databases), (migration, "require_databases", require_databases),
            (owners, "read_published_release", lambda *_: {
                "templateId": 3, "publishWorkflowId": "w", "releaseDigest": SHA}),
            (installer, "observe", lambda *_a, installation_id, artifact_id: (
                artifact_id.encode(), wire.digest(artifact_id.encode()))),
            (installer, "walking_proof", self.fake_walk),
        ):
            patcher = patch.object(target, name, value)
            patcher.start()
            self.addCleanup(patcher.stop)

        @contextmanager
        def signer(*_args):
            yield

        patcher = patch.object(installer, "serve_initial_account", signer)
        patcher.start()
        self.addCleanup(patcher.stop)

    def maybe_fail(self, name):
        if self.failing == name:
            self.failing = None
            raise state.OutcomeUnknown(name)

    def fake_walk(self, _cluster, _keys, _restart, *, first_walk):
        self.events.append("walk")
        self.maybe_fail("walk")
        return [first_walk]

    def bind(self, tool=None):
        tool = tool or self.tool
        if tool.cluster is None:
            if self.cluster is None:
                self.cluster = FakeInstallCluster(self.folder, self.events, lambda: self.tool.registration.revoke_before_change())
                self.cluster.items = lambda *_: [{"metadata": {}}]
                self.operators = FakeServiceOperators(self.events, self.cluster)
            tool.cluster, tool.operators = self.cluster, self.operators
            tool.registration = registrations.Registration(self.cluster, self.operators, tool.journal)
        return tool.cluster

    def run_tool(self, **options):
        for name, content in (("operator-terms.json", json.dumps(TERMS)), ("operator-terms.txt", "Your terms.")):
            (self.folder / name).write_text(content)
        chosen = argparse.Namespace(**{
            "accept_creator_terms": True, "new_launch": False, "creator_terms": self.folder / "operator-terms.json",
            "creator_terms_document": self.folder / "operator-terms.txt", **options})
        self.tool = installer.FirstWalkInstall(self.folder, chosen, sleep=self.sleeps.append, out=lambda _line: None)
        self.tool.keys = shared_keys()
        with patch.object(installer.FirstWalkInstall, "bind", lambda tool: self.bind(tool)):
            self.tool.install()
        return self.tool

    def test_exact_order(self):
        self.run_tool()
        self.assertEqual(self.events, FULL_ORDER)

    def test_a_finished_installation_only_walks_again(self):
        self.run_tool()
        self.events.clear()
        tool = self.run_tool()
        self.assertEqual(self.events, ["coordination", "walk"])
        self.assertEqual(tool.journal.receipt("walk"), {"sessions": [False]})

    def test_resume_after_a_lost_reply_at_each_phase(self):
        """The same operation IDs are repeated; nothing that finished earlier runs again."""
        for name in ("creator", "accept terms", "tenant", "draft", "deliver", "prepare", "commit", "publish", "launch", "assignment", "register"):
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
                resumed = {"commit": "prepare", "accept terms": "read terms"}.get(name, name)
                start = FULL_ORDER.index(resumed)
                # These three look at Coordination Redis again before they repeat anything.
                self.assertEqual(self.events, FULL_ORDER[start - (1 if name in ("tenant", "assignment") else 0):]
                                 if name != "launch" else ["coordination", *FULL_ORDER[start:]])
                self.assertEqual({**self.tool.journal._body["operations"], **before, "artifact": None},
                                 {**self.tool.journal._body["operations"], "artifact": None})

    def test_a_cut_off_step_that_cannot_repeat_stops_the_tool(self):
        self.failing = "migrate"
        for _ in range(3):
            with self.assertRaises(state.OutcomeUnknown):
                self.run_tool()
        self.assertEqual(self.events.count("migrate"), 1)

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

    def test_terms_are_shown_and_must_be_accepted(self):
        shown = []
        with self.assertRaisesRegex(RuntimeError, "--accept-creator-terms"):
            with patch.object(creator_terms, "show", lambda terms, _out: shown.append(terms["document"])):
                self.run_tool(accept_creator_terms=False)
        self.assertEqual(shown, [b"Your terms."])
        self.assertNotIn("accept terms", self.events)
        self.events.clear()
        self.run_tool(creator_terms=None, creator_terms_document=None)
        self.assertEqual(self.events, FULL_ORDER[FULL_ORDER.index("read terms"):])

    def test_a_tenant_can_never_be_discarded(self):
        self.run_tool()
        with (
            patch.object(installer, "delete_own_cluster") as delete,
            self.assertRaisesRegex(RuntimeError, "may hold a world"),
        ):
            self.tool.discard()
        delete.assert_not_called()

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

    def test_restart_revokes_first_and_registers_last(self):
        self.run_tool()
        self.events.clear()
        self.tool.restart_services()
        self.assertEqual((self.events[0], self.events[-1]), ("revoke", "register"))
        self.assertEqual(self.events.count("revoke"), 1)
        self.assertEqual([row.split()[1] for row in self.events if row.startswith("start")],
                         [layout.ACCOUNT, layout.GAME_DESIGN, layout.WORLD, layout.ENTITY, layout.AUTOMATION,
                          layout.GAME_LOGIC, layout.GAME_SESSION, *layout.INGRESS])


class InstallRefusalTest(unittest.TestCase):
    def test_only_the_reviewed_world_is_committed(self):
        installer.require_reviewed_content(reviewed_draft())
        with self.assertRaisesRegex(RuntimeError, "not the reviewed"):
            installer.require_reviewed_content(reviewed_draft(zone="Elsewhere"))
        with self.assertRaisesRegex(RuntimeError, "not the reviewed"):
            installer.require_reviewed_content(reviewed_draft(exits=[]))

    def test_the_owners_fixed_input_is_the_reviewed_world(self):
        source = (layout.REPO / "services/game-design-service/src/main/java/net/firedevops/firemud/gamedesign/draft"
                  / "PlayableDevTwoRoomWorldInput.java").read_text(encoding="utf-8")
        content = installer.reviewed_content()
        for text in (content["region"], content["zone"], *(v for room in content["rooms"] for v in room.values())):
            self.assertIn(json.dumps(text), source)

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
        folder = private_temporary(self)
        pinned = installer.pinned_node_image()
        calls = []

        def runner(argv, *_args, **_kwargs):
            calls.append(argv)
            return layout.CLUSTER + "\n"

        with self.assertRaisesRegex(RuntimeError, "already exists"):
            clusters.create_kind_cluster(folder, "/kind", pinned, A, runner=runner)
        with self.assertRaisesRegex(RuntimeError, "pinned"):
            clusters.create_kind_cluster(folder, "/kind", "kindest/node:latest", A, runner=runner)
        self.assertEqual(calls, [["/kind", "get", "clusters"]])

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
        self.assertEqual(calls[-1], ["/kind", "delete", "cluster", "--name", layout.CLUSTER, "--kubeconfig",
                                     str(folder / "kubeconfig")])

    def test_images_must_come_from_this_clean_checkout(self):
        head, answers = "f" * 40, {}
        tool = installer.FirstWalkInstall(
            private_temporary(self), None, runner=lambda argv, *_a, **_k: answers.get(argv[3 if argv[0] == "git" else 4], ""))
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
            answers["status"] = " M file"
            with self.assertRaisesRegex(RuntimeError, "uncommitted"):
                tool.step_images()


class ScriptedWorld:
    def __init__(self, room=layout.START_ROOM):
        self.room, self.lines, self.stuck = room, [], False

    @contextmanager
    def player(self, name):
        def send(line, expected, _label, _timeout):
            self.lines.append(line.split()[0] if line.startswith("LOGIN") else line)
            if line.startswith("MOVE") and not self.stuck:
                self.room = layout.FAR_ROOM if line.endswith("EAST") else layout.START_ROOM
            return (f"{expected[0]}\n\x1b[1mRoom: {self.room} (ID: 7)\x1b[0m\r\n"
                    f"Long: Between the {layout.START_ROOM} and the {layout.FAR_ROOM}.\r\n")

        yield proof.Player(name, send)

    def telnet(self, *_args):
        return self.player("telnet")

    def websocket(self, *_args):
        self.lines.append("PUBLIC SOCKET")
        return {"transport": "websocket", "refused": "CONNECT_TOKEN_MISSING"}


class WalkingProofTest(unittest.TestCase):
    def walk(self, world, restart=lambda: None, first_walk=True):
        return proof.walking_proof(None, SimpleNamespace(password=lambda _n: "secret"), restart, first_walk=first_walk,
                                   telnet=world.telnet, websocket=world.websocket)

    def test_telnet_then_websocket_then_restart(self):
        world, restarts = ScriptedWorld(), []
        sessions = self.walk(world, lambda: restarts.append(len(world.lines)))
        self.assertEqual([row["transport"] for row in sessions], ["telnet", "websocket", "telnet"])
        self.assertEqual(sessions[0]["rooms"], [layout.START_ROOM, layout.FAR_ROOM, layout.START_ROOM, layout.FAR_ROOM])
        self.assertEqual(world.lines.count("LOGIN"), 2)
        self.assertEqual(world.lines[-1], "LOGOUT")
        self.assertEqual(world.lines[:8], [
            "LOGIN", "WORLDS", "REALMS school-and-forest", "JOIN school-and-forest", "PLAY school-and-forest", "LOOK",
            "MOVE EAST", "LOOK"])
        self.assertEqual(len(restarts), 1)
        self.assertNotIn("secret", json.dumps(sessions))

    def test_a_lost_position_fails(self):
        world = ScriptedWorld()
        with self.assertRaisesRegex(RuntimeError, "did not survive"):
            self.walk(world, lambda: setattr(world, "room", layout.START_ROOM))

    def test_wrong_first_room_and_a_stuck_move_fail(self):
        with self.assertRaisesRegex(RuntimeError, "started in"):
            self.walk(ScriptedWorld(layout.FAR_ROOM))
        world = ScriptedWorld()
        world.stuck = True
        with world.player("telnet") as player, self.assertRaisesRegex(RuntimeError, "did not leave"):
            clock = iter(range(0, 1000, 5))
            player.walk(layout.START_ROOM, clock=lambda: next(clock), sleep=lambda _s: None)
        self.assertEqual(world.lines.count("MOVE EAST"), 1)


if __name__ == "__main__":
    unittest.main()
