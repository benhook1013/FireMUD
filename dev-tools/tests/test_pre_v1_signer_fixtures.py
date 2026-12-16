"""Read-only signer fixture preflight checks, without a Compose stack."""

import contextlib
import copy
import importlib.util
import io
import json
import os
import stat
import subprocess
import tempfile
import unittest
from pathlib import Path
from threading import Lock
from unittest.mock import Mock, patch

SMOKE = Path(__file__).resolve().parents[1] / "smoke"
SPEC = importlib.util.spec_from_file_location("signer_fixtures", SMOKE / "pre-v1-signer-fixtures.py")
fixtures = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(fixtures)
KUBE_SPEC = importlib.util.spec_from_file_location("kube_api", SMOKE / "pre-v1-kube-api-standin.py")
kube_api = importlib.util.module_from_spec(KUBE_SPEC)
KUBE_SPEC.loader.exec_module(kube_api)


def receiver(validator_id, pin):
    return {
        "validatorId": validator_id,
        "replicas": 1,
        "receiverServiceUri": f"spiffe://firemud/ns/dev/sa/{validator_id}",
        "receiverPort": 6565,
        "receiverPods": [{
            "leafSpkiSha256": pin,
            "podIp": "172.30.0.21" if validator_id == "account-service" else "172.30.0.20",
        }],
    }


class SignerPreflightTest(unittest.TestCase):
    def test_world_inventory_bind_allows_container_traversal_under_private_umask(self):
        with tempfile.TemporaryDirectory() as root:
            previous_umask = os.umask(0o077)
            try:
                for compose, expected in ((False, 0o700), (True, 0o755)):
                    with self.subTest(compose=compose):
                        out = fixtures.create_output_directory(Path(root) / str(compose), compose)
                        private = out / "private-sibling"
                        private.mkdir()
                        world = fixtures.create_world_inventory_directory(out, compose)
                        self.assertEqual(stat.S_IMODE(world.stat().st_mode), expected)
                        self.assertEqual(stat.S_IMODE(private.stat().st_mode), 0o700)
            finally:
                os.umask(previous_umask)

    def test_receiver_topology_accepts_compose_and_explicit_standalone_addresses(self):
        inventory = {"validators": [
            receiver("account-service", "account-pin"),
            receiver("game-session-service", "session-pin"),
        ]}
        fixtures.validate_receiver_topology(inventory, fixtures.COMPOSE_VALIDATOR_IP)
        with self.assertRaisesRegex(ValueError, "expected topology"):
            fixtures.validate_receiver_topology(inventory, "192.0.2.20")
        inventory["validators"][1]["receiverPods"][0]["podIp"] = "192.0.2.20"
        fixtures.validate_receiver_topology(inventory, "192.0.2.20")

    def test_inventory_uid_retries_until_account_compatible(self):
        reserved = "00000000-1234-4abc-8def-0123456789ab"
        valid = "12345678-1234-4abc-8def-0123456789ab"
        with patch.object(fixtures.uuid, "uuid4", side_effect=[reserved, valid]) as generate:
            self.assertEqual(fixtures.new_compose_inventory_uid(), valid)
            self.assertEqual(generate.call_count, 2)

    def test_retained_inventory_requires_complete_compose_matrix(self):
        uids = [f"{n:08d}-0000-4000-8000-000000000000" for n in range(1, 7)]
        inventory = {
            "version": "account-jwt-validator-inventory-binding/v2",
            "enabled": "true",
            "configRevision": "pre-v1-compose-1",
            "environmentId": fixtures.ENVIRONMENT_ID,
            "clusterId": fixtures.CLUSTER_ID,
            "namespace": fixtures.NAMESPACE,
            "expectedClusterIncarnationUid": uids[0],
            "expectedNamespaceUid": uids[1],
            "apiBindingRevision": "pre-v1-compose-1",
            "apiBindingDigest": "e" * 64,
            "validators": [
                {
                    **fixtures.compose_validator_fields(validator_id),
                    "deploymentUid": uids[n + 2],
                    "receiverPods": [{
                        "podUid": uids[n + 4],
                        "podIp": f"172.30.0.{21 - n}",
                        "leafSpkiSha256": str(n + 1) * 64,
                    }],
                }
                for n, validator_id in enumerate(("account-service", "game-session-service"))
            ],
        }
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / "inventory.json"

            def read(value):
                path.write_text(json.dumps({
                    **value, "bindingDigest": fixtures.sha256_hex(fixtures.canonical_json(value))
                }))
                return fixtures.read_retained_inventory(path)

            self.assertEqual(read(inventory)["validators"], inventory["validators"])
            with self.assertRaisesRegex(ValueError, "retained inventory fields"):
                read({**inventory, "configRevision": "bad revision"})
            for change in (
                lambda items: items.pop(),
                lambda items: items.append({**items[1], "validatorId": "extra"}),
                lambda items: items.__setitem__(1, items[0]),
                lambda items: items[1].update(replicas=2),
                lambda items: items[1].update(receiverPods=[]),
                lambda items: items[1].update(receiverPort=6566),
                lambda items: items[1].update(receiverServiceUri=items[0]["receiverServiceUri"]),
                lambda items: items[1]["receiverPods"][0].update(podIp=items[0]["receiverPods"][0]["podIp"]),
                lambda items: items[0]["profiles"].pop(),
                lambda items: items[1]["profiles"][0].update(audience="incorrect"),
                lambda items: items[0].pop("deploymentUid"),
                lambda items: items[1].update(selector={}),
                lambda items: items[1]["receiverPods"][0].pop("podUid"),
                lambda items: items[1]["receiverPods"][0].update(podIp="not-an-address"),
                lambda items: items[1]["receiverPods"][0].update(
                    podUid=items[0]["receiverPods"][0]["podUid"]
                ),
                lambda items: items[1]["receiverPods"][0].update(
                    leafSpkiSha256=items[0]["receiverPods"][0]["leafSpkiSha256"]
                ),
            ):
                invalid = copy.deepcopy(inventory)
                change(invalid["validators"])
                with self.assertRaises(ValueError):
                    read(invalid)

    def test_inventory_accepts_both_current_workload_pins(self):
        self.check_inventory_pins([(["account-pin", "session-pin"], True)])

    def test_inventory_requires_both_current_workload_pins(self):
        self.check_inventory_pins([(["regenerated", "session-pin"], False),
                                   (["account-pin", "regenerated"], False)])

    def check_inventory_pins(self, cases):
        with tempfile.TemporaryDirectory() as root:
            out = Path(root)
            api = out / "account-jwt-api"
            api.mkdir()
            inventory = api / "validator-inventory.json"
            inventory.write_text("parser seam placeholder\n")
            # The generated-fixture integration test exercises the real v2 parser.
            parsed = {"validators": [
                receiver("account-service", "account-pin"),
                receiver("game-session-service", "session-pin"),
            ]}
            account, session = Path("account"), Path("session")
            original = inventory.read_bytes()
            for pins, matches in cases:
                with self.subTest(pins=pins), patch.object(fixtures, "spki_sha256", side_effect=pins), \
                        patch.object(fixtures, "read_retained_inventory", return_value=parsed) as read, \
                        patch.object(fixtures, "run") as openssl, \
                        patch.object(fixtures, "validate_login_keyring"), \
                        patch.object(fixtures, "validate_mounted_tls") as mounted_tls:
                    if matches:
                        fixtures.validate_retained_fixtures(out, out, account, session)
                        read.assert_called_once_with(inventory)
                        self.assertEqual(
                            [call.args[:4] for call in openssl.call_args_list],
                            [("openssl", "verify", "-purpose", "sslserver"),
                             ("openssl", "verify", "-purpose", "sslclient")],
                        )
                        self.assertEqual(
                            openssl.call_args_list[0].args[4:6],
                            ("-verify_hostname", "pre-v1-kube-api"),
                        )
                        for call in openssl.call_args_list:
                            self.assertEqual(call.args[-3:-1], ("-trusted", str(out / "ca.crt")))
                        self.assertEqual(
                            [call.args[-1] for call in openssl.call_args_list],
                            [str(out / "kube/tls.crt"), str(out / "materializer/tls.crt")],
                        )
                        mounted_tls.assert_called_once_with(out, out / "ca.crt", parsed)
                    else:
                        with self.assertRaisesRegex(ValueError, "pin mismatch"):
                            fixtures.validate_retained_fixtures(out, out, account, session)
                        openssl.assert_not_called()
                        mounted_tls.assert_not_called()
            self.assertEqual(inventory.read_bytes(), original)

    def test_generation_rejects_noncanonical_ipv4_before_outputs(self):
        for invalid in ("172.30.0.2000", "172.30.00.20", "::ffff:172.30.0.20", "172.30.0", " 172.30.0.20"):
            with self.subTest(invalid=invalid), tempfile.TemporaryDirectory() as root:
                out = Path(root) / "signer"
                argv = ["fixtures", str(out), "sentinel-ca", "--account-leaf", "sentinel-account",
                        "--validator-leaf", "sentinel-session", "--validator-ip", invalid]
                stderr = io.StringIO()
                with patch("sys.argv", argv), contextlib.redirect_stderr(stderr), \
                        patch.object(fixtures, "leaf") as leaf, self.assertRaises(SystemExit) as failure:
                    fixtures.main()
                self.assertEqual(failure.exception.code, 2)
                self.assertIn("must be a canonical IPv4 address", stderr.getvalue())
                leaf.assert_not_called()
                self.assertFalse(out.exists())

    def test_generation_rejects_duplicate_receiver_ip_before_outputs(self):
        with tempfile.TemporaryDirectory() as root:
            out = Path(root) / "signer"
            argv = ["fixtures", str(out), "sentinel-ca", "--account-leaf", "sentinel-account",
                    "--validator-leaf", "sentinel-session", "--validator-ip", "172.30.0.21"]
            stderr = io.StringIO()
            with patch("sys.argv", argv), contextlib.redirect_stderr(stderr), \
                    patch.object(fixtures, "leaf") as leaf, self.assertRaises(SystemExit) as failure:
                fixtures.main()
            self.assertEqual(failure.exception.code, 2)
            self.assertIn("must differ from the Account receiver IP", stderr.getvalue())
            leaf.assert_not_called()
            self.assertFalse(out.exists())

    def test_retained_json_recursion_failure_uses_fresh_claim_guidance(self):
        argv = ["fixtures", "synthetic-output", "synthetic-ca", "--account-leaf", "synthetic-account",
                "--validator-leaf", "synthetic-session", "--check-retained"]
        stderr = io.StringIO()
        with patch("sys.argv", argv), contextlib.redirect_stderr(stderr), \
                patch.object(fixtures, "read_bounded_fixture", return_value=b"{}"), \
                patch.object(fixtures.json, "loads", side_effect=RecursionError("synthetic parse failure")), \
                patch.object(fixtures, "create_output_directory") as create, \
                self.assertRaises(SystemExit) as failure:
            fixtures.main()
        self.assertEqual(failure.exception.code, 1)
        self.assertIn("start a fresh claimed run", stderr.getvalue())
        self.assertNotIn("synthetic parse failure", stderr.getvalue())
        create.assert_not_called()

    def test_preflight_rejects_invalid_either_leaf_with_fresh_claim_guidance(self):
        for statuses in ([subprocess.CalledProcessError(2, "openssl")],
                         [None, subprocess.CalledProcessError(2, "openssl")]):
            with self.subTest(checked_leaves=len(statuses)), tempfile.TemporaryDirectory() as root:
                out = Path(root)
                parsed = {"validators": [
                    receiver(unit, "expected")
                    for unit in ("account-service", "game-session-service")
                ]}
                argv = ["fixtures", str(out), str(out), "--check-retained",
                        "--account-leaf", "account", "--validator-leaf", "session"]
                with patch("sys.argv", argv), patch.object(fixtures, "spki_sha256", return_value="expected"), \
                        patch.object(fixtures, "read_retained_inventory", return_value=parsed), \
                        patch.object(fixtures, "run", side_effect=statuses) as openssl, \
                        patch.object(fixtures.argparse.ArgumentParser, "exit") as exit_parser:
                    fixtures.main()
                    self.assertEqual(openssl.call_count, len(statuses))
                    self.assertEqual(exit_parser.call_args.args[0], 1)
                    self.assertIn("start a fresh claimed run", exit_parser.call_args.args[1])

    def test_generated_local_tls_projection_passes_read_only_preflight(self):
        with tempfile.TemporaryDirectory() as root:
            root = Path(root)
            ca, out = root / "authority", root / "signer"
            ca.mkdir(mode=0o700)
            fixtures.run(
                "openssl", "req", "-x509", "-newkey", "rsa:2048", "-noenc", "-days", "2",
                "-subj", "/CN=pre-v1 retained fixture test authority",
                "-addext", "basicConstraints=critical,CA:TRUE",
                "-keyout", str(ca / "ca.key"), "-out", str(ca / "ca.crt"),
            )
            account, _ = fixtures.leaf(ca, root / "account", "account-service",
                                       ["DNS:account-service"], client=True)
            session, _ = fixtures.leaf(ca, root / "session", "game-session-service",
                                       ["DNS:game-session-service"], client=True)
            shared = [str(out), str(ca), "--account-leaf", str(account), "--validator-leaf", str(session)]
            with patch("sys.argv", ["fixtures", *shared, "--validator-ip", "172.30.0.20"]):
                fixtures.main()
            world_inventory = out / "world-runtime-installation/inventory.json"
            self.assertEqual(world_inventory.read_bytes(), fixtures.world_inventory_bytes())

            def snapshot():
                return {
                    path.relative_to(out): (info.st_mtime_ns, stat.S_IMODE(info.st_mode))
                    for path in out.rglob("*")
                    if stat.S_ISREG((info := path.lstat()).st_mode)
                }

            before = snapshot()
            with patch("sys.argv", ["fixtures", *shared, "--check-retained"]):
                fixtures.main()
            self.assertEqual(snapshot(), before)

            for relative in ("kube/token", "api-token/token", "keyrings/request-digest/keyring",
                             "keyrings/response-envelope/keyring", "kube/tls.key", "materializer/tls.key"):
                self.assertEqual(stat.S_IMODE((out / relative).stat().st_mode), 0o600, relative)

            # Reissue the synthetic leaf without changing its key, client purpose or CA.
            cert, key = out / "materializer/tls.crt", out / "materializer/tls.key"
            original_cert = cert.read_bytes()
            original_pin = fixtures.spki_sha256(cert)
            csr, extensions = root / "client.csr", root / "extensions.cnf"
            fixtures.run("openssl", "req", "-new", "-key", str(key), "-subj", "/CN=synthetic-materializer",
                         "-out", str(csr))
            for san in ("", "subjectAltName=URI:spiffe://firemud/ns/dev/sa/other\n",
                        f"subjectAltName=URI:{fixtures.MATERIALIZER_URI},URI:spiffe://firemud/ns/dev/sa/other\n"):
                with self.subTest(san=san):
                    extensions.write_text("basicConstraints=CA:FALSE\nextendedKeyUsage=clientAuth\n" + san)
                    fixtures.run("openssl", "x509", "-req", "-in", str(csr), "-CA", str(ca / "ca.crt"),
                                 "-CAkey", str(ca / "ca.key"), "-CAcreateserial", "-out", str(cert),
                                 "-days", "2", "-extfile", str(extensions))
                    self.assertEqual(fixtures.spki_sha256(cert), original_pin)
                    with self.assertRaisesRegex(ValueError, "certificate URI SAN mismatch"):
                        fixtures.validate_retained_fixtures(out, ca, account, session)
            cert.write_bytes(original_cert)

            binding_path = out / "account-jwt-api/binding.json"
            original = binding_path.read_text()
            binding = json.loads(original)
            for field in fixtures.COMPOSE_API_PROFILE:
                with self.subTest(field=field):
                    alternate = {**binding, field: "unsupported-compose-value"}
                    alternate["bindingDigest"] = fixtures.api_binding_digest(alternate)
                    binding_path.write_text(json.dumps(alternate))
                    with self.assertRaisesRegex(ValueError, "supported Compose profile"):
                        fixtures.read_retained_api_binding(binding_path)
            data = original.encode()
            limit = fixtures.ACCOUNT_BINDING_MAX_BYTES
            binding_path.write_bytes(data.ljust(limit, b" "))
            self.assertEqual(fixtures.read_retained_api_binding(binding_path), binding)
            binding_path.write_bytes(data.ljust(limit + 1, b" "))
            with patch.object(fixtures.json, "loads") as parser, self.assertRaisesRegex(ValueError, "invalid size"):
                fixtures.read_retained_api_binding(binding_path)
            parser.assert_not_called()

            enabled = json.dumps(json.loads(original)["enabled"])
            duplicate = original.rstrip()[:-1] + ',\n  "enabled": ' + enabled + '\n}\n'
            binding_path.write_text(duplicate)
            with self.assertRaisesRegex(ValueError, "duplicate fields"):
                fixtures.validate_retained_fixtures(out, ca, account, session)
            self.assertEqual(binding_path.read_text(), duplicate)

    def test_retained_config_map_uid_uses_account_uuid_grammar(self):
        with tempfile.TemporaryDirectory() as root:
            out = Path(root)
            identity_path = out / "identity.json"
            binding = {"expectedNamespaceUid": "namespace", "expectedClusterIncarnationUid": "cluster"}
            for malformed in (
                None,
                123,
                "not-a-uid",
                "00000000-0000-0000-0000-000000000000",
                "AAAAAAAA-AAAA-4AAA-8AAA-AAAAAAAAAAAA",
                "aaaaaaaa-aaaa-0aaa-8aaa-aaaaaaaaaaaa",
                "aaaaaaaa-aaaa-9aaa-8aaa-aaaaaaaaaaaa",
                "aaaaaaaa-aaaa-4aaa-7aaa-aaaaaaaaaaaa",
            ):
                with self.subTest(uid=malformed):
                    identity_path.write_text(json.dumps({**binding, "configMapUid": malformed}))
                    before = identity_path.read_bytes()
                    with self.assertRaisesRegex(ValueError, "retained ConfigMap UID"):
                        fixtures.validate_retained_api_identity(out, binding)
                    self.assertEqual(identity_path.read_bytes(), before)

    def test_inventory_must_match_mounted_api_revision_digest_and_scope(self):
        binding = {
            **{field: f"test-{field}" for field in fixtures.BINDING_SCOPE_FIELDS},
            "configRevision": "test-api-revision",
            "bindingDigest": "a" * 64,
        }
        inventory = {
            **{field: binding[field] for field in fixtures.BINDING_SCOPE_FIELDS},
            "apiBindingRevision": binding["configRevision"],
            "apiBindingDigest": binding["bindingDigest"],
        }
        fixtures.validate_inventory_api_binding(inventory, binding)
        for field in inventory:
            with (
                self.subTest(field=field),
                self.assertRaisesRegex(ValueError, "inventory and API bindings disagree"),
            ):
                fixtures.validate_inventory_api_binding({**inventory, field: "different"}, binding)

    def test_materializer_retained_pin_requires_exact_public_fingerprint(self):
        with tempfile.TemporaryDirectory() as root:
            binding = Path(root) / "binding.properties"
            pin = "a" * 64
            fields = {
                "configRevision": "pre-v1-compose-1",
                "environmentId": fixtures.ENVIRONMENT_ID,
                "clusterId": fixtures.CLUSTER_ID,
                "namespace": fixtures.NAMESPACE,
                "expectedClusterIncarnationUid": "11111111-1111-4111-8111-111111111111",
                "expectedNamespaceUid": "22222222-2222-4222-8222-222222222222",
                "expectedPeerUri": f"spiffe://firemud/ns/{fixtures.NAMESPACE}/sa/{fixtures.MATERIALIZER}",
                "peerSpkiSha256Pins": pin,
                "enabled": "true",
            }
            fields["bindingDigest"] = fixtures.materializer_binding_digest(fields)
            binding.write_bytes("".join(f"{key}={value}\n" for key, value in fields.items()).encode())
            fixtures.validate_materializer_pin(binding, pin, fields)
            invalid = {**fields, "configRevision": "bad revision"}
            invalid["bindingDigest"] = fixtures.materializer_binding_digest(invalid)
            original = binding.read_bytes()
            malformed = "".join(f"{key}={value}\n" for key, value in invalid.items())
            binding.write_text(malformed)
            with self.assertRaisesRegex(ValueError, "materializer binding revision"):
                fixtures.validate_materializer_pin(binding, pin, fields)
            self.assertEqual(binding.read_text(), malformed)
            binding.write_bytes(original)
            with self.assertRaisesRegex(ValueError, "pin mismatch"):
                fixtures.validate_materializer_pin(binding, "b" * 64, fields)
            other_namespace = {**fields, "expectedNamespaceUid": "33333333-3333-4333-8333-333333333333"}
            original = binding.read_bytes()
            with self.assertRaisesRegex(ValueError, "bindings disagree"):
                fixtures.validate_materializer_pin(binding, pin, other_namespace)
            self.assertEqual(binding.read_bytes(), original)


    def test_configmap_patch_accepts_exact_resource_version(self):
        state = kube_api.State.__new__(kube_api.State)
        state.namespace = "fixture"
        state.config_map_uid = "fixture-configmap"
        state.resource_version = 6
        state.data = {"jwks.json": '{"keys":[]}'}
        state.lock = Lock()
        state.project = Mock()
        handler_type = kube_api.make_handler(state)
        handler = handler_type.__new__(handler_type)
        handler.authorized = Mock(return_value=True)
        handler.path = f"/api/v1/namespaces/{state.namespace}/configmaps/{kube_api.CONFIG_MAP_NAME}"
        handler.headers = {"Content-Type": "application/merge-patch+json"}
        updates = {"jwt-generation.json": "{}"}
        handler.body = Mock(return_value=json.dumps({
            "metadata": {"uid": state.config_map_uid, "resourceVersion": "6"},
            "data": updates,
        }).encode())
        def assert_reply_unlocked(_status, _response):
            self.assertFalse(state.lock.locked())

        snapshot = state.config_map

        def assert_snapshot_locked():
            self.assertTrue(state.lock.locked())
            return snapshot()

        state.config_map = Mock(side_effect=assert_snapshot_locked)
        handler.reply = Mock(side_effect=assert_reply_unlocked)
        handler.do_GET()
        state.config_map.assert_called_once_with()
        handler.reply.assert_called_once_with(200, snapshot())
        handler.reply.reset_mock()
        handler.do_PATCH()

        expected = {"jwks.json": '{"keys":[]}', **updates}
        state.project.assert_called_once_with(expected, 7)
        self.assertEqual(state.data, expected)
        self.assertEqual(state.resource_version, 7)
        self.assertEqual(state.config_map.call_count, 2)
        handler.reply.assert_called_once_with(200, snapshot())

        handler.reply.reset_mock()
        handler.do_PATCH()
        handler.reply.assert_called_once_with(409, {"kind": "Status", "code": 409})
        state.project.assert_called_once_with(expected, 7)

    def test_projected_configmap_restores_existing_consumer_links(self):
        with tempfile.TemporaryDirectory() as root:
            def state():
                value = kube_api.State.__new__(kube_api.State)
                value.projection_dir = root
                value.cluster_uid = "cluster"
                value.namespace_uid = "namespace-id"
                value.namespace = "dev"
                value.config_map_uid = "config-map"
                return value

            data = {"jwks.json": '{"keys":[]}', "jwt-generation.json": '{}'}
            state().project(data, 2)
            restored = state()
            restored.restore_or_seed()
            self.assertEqual(restored.data, data)
            self.assertEqual(restored.resource_version, 2)
            for key, content in data.items():
                visible = Path(root) / key
                self.assertEqual(visible.readlink(), Path("..data") / key)
                self.assertEqual(visible.read_text(), content)

    def test_issuer_acl_selector_is_one_partition_and_fixture_only(self):
        result = subprocess.run(
            ["bash", "-e", "-c", """
                source "$1"
                export FIREMUD_PRE_V1_FIXTURE_ISSUER_SELECTOR=caller-value
                FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED=false _configure_pre_v1_fixture_issuer_selector
                printf '%s\\n' "${FIREMUD_PRE_V1_FIXTURE_ISSUER_SELECTOR:-unset}"
                FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED=true _configure_pre_v1_fixture_issuer_selector
                printf '%s\\n' "$FIREMUD_PRE_V1_FIXTURE_ISSUER_SELECTOR"
            """, "fixture", str(SMOKE / "pre-v1-signer-fixtures.sh")],
            check=True, capture_output=True, text=True,
        )
        self.assertEqual(result.stdout.splitlines(), [
            "unset",
            (
                "(resetkeys resetchannels -@all "
                "~session:game:index:issuer:{il-v1-ec89ed40cc0605b892ecb5dead4c0a3d070d8fe4d454dde3dc400fb7569011b1}"
                ":firemud-account-service:0 +evalsha +type +pttl +hlen +hgetall +hset)"
            ),
        ])

    def test_fresh_redis_owner_probe_requires_exact_claim_and_native_readback(self):
        for failure in (
            "", "disabled", "wrong-root", "retained-project", "missing-info",
            "malformed-info", "duplicate-info", "wrong-sha", "missing-eval", "changed-process",
        ):
            with self.subTest(failure=failure), tempfile.TemporaryDirectory() as owned:
                fixture_root = Path(owned) / "key.grpc-mtls.pre-v1-signer"
                probe = fixture_root / "redis-owner-process"
                probe.mkdir(parents=True, mode=0o755)
                result = subprocess.run(
                    ["bash", "-eu", "-c", r"""
                        source "$1"
                        FIREMUD_SMOKE_OWNERSHIP_DIR_RESOLVED="$2"
                        FIREMUD_SMOKE_PROJECT_KEY=key
                        FIREMUD_SMOKE_EXPECTED_PROJECT=firemud-smoke-test
                        FIREMUD_SMOKE_RUN_ID=test
                        FIREMUD_PRE_V1_SIGNER_FIXTURES="$3"
                        failure="$4"
                        FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED=true
                        [[ "$failure" != disabled ]] || FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED=false
                        [[ "$failure" != wrong-root ]] || FIREMUD_PRE_V1_SIGNER_FIXTURES="$3-other"
                        stub_container="$(printf '%064d' 1)"
                        stub_native="$(printf '%040d' 2)"
                        _firemud_smoke_require_claim() { return 0; }
                        _firemud_smoke_validate_down_arguments() { [[ "$*" == '-f owned.yml' ]]; }
                        _firemud_smoke_resource_status() {
                          [[ "$1" == firemud-smoke-test ]] || return 2
                          [[ "$failure" == retained-project ]]
                        }
                        docker() {
                          printf '%s\n' "${1-}" >>"$FIREMUD_SMOKE_OWNERSHIP_DIR_RESOLVED/docker.log"
                          case "$*" in
                            "compose --project-name firemud-smoke-test -f owned.yml up -d --wait --wait-timeout 90 redis-coord")
                              : ;;
                            "compose --project-name firemud-smoke-test -f owned.yml ps --quiet redis-coord")
                              printf '%s\n' "$stub_container" ;;
                            "inspect --format {{.State.Running}} {{.State.StartedAt}} $stub_container")
                              if [[ "$failure" == changed-process && -f "$FIREMUD_SMOKE_OWNERSHIP_DIR_RESOLVED/eval" ]]; then
                                printf 'true replacement\n'
                              else
                                printf 'true original\n'
                              fi ;;
                            "exec $stub_container redis-cli -h 127.0.0.1 --raw INFO server")
                              case "$failure" in
                                missing-info) printf '# Server\r\n' ;;
                                malformed-info) printf 'run_id:invalid\r\n' ;;
                                duplicate-info) printf 'run_id:%s\r\nrun_id:\r\n' "$stub_native" ;;
                                *) printf '# Server\r\nrun_id:%s\r\n' "$stub_native" ;;
                              esac ;;
                            "exec -i $stub_container redis-cli -h 127.0.0.1 --raw -x SCRIPT LOAD")
                              local digest
                              digest="$(sha1sum)"
                              printf '%s\n' "${digest%% *}" >"$FIREMUD_SMOKE_OWNERSHIP_DIR_RESOLVED/sha"
                              [[ "$failure" != wrong-sha ]] && printf '%s\n' "${digest%% *}" || printf 'bad sha\n' ;;
                            "exec -i $stub_container sh -ec "*)
                              [[ "$6" == *'--user gamesession_coord_app --raw EVALSHA "$1" 0'* ]] || return 98
                              [[ "$8" == "$(cat "$FIREMUD_SMOKE_OWNERSHIP_DIR_RESOLVED/sha")" ]] || return 98
                              read -r fixture_password
                              [[ -n "$fixture_password" ]] || return 98
                              : >"$FIREMUD_SMOKE_OWNERSHIP_DIR_RESOLVED/eval"
                              [[ "$failure" == missing-eval ]] || printf '%s\n' "$stub_native" ;;
                            *) echo "unexpected Docker invocation" >&2; return 98 ;;
                          esac
                        }
                        issue_fresh_pre_v1_redis_owner_probe -f owned.yml
                    """, "fixture", str(SMOKE / "pre-v1-signer-fixtures.sh"), owned, str(fixture_root), failure],
                    check=False, capture_output=True, text=True,
                )
                receipt = probe / "process-probe.json"
                if failure:
                    self.assertEqual(result.returncode, 0 if failure == "disabled" else 1, result.stderr)
                    self.assertFalse(receipt.exists())
                    if failure in {"disabled", "wrong-root", "retained-project"}:
                        self.assertFalse((Path(owned) / "docker.log").exists())
                else:
                    self.assertEqual(result.returncode, 0, result.stderr)
                    self.assertEqual(receipt.stat().st_mode & 0o777, 0o444)
                    self.assertEqual(json.loads(receipt.read_text()), {
                        "schema": "firemud.redis-owner-process-probe/v1",
                        "runId": "test",
                        "redisRunId": f"{2:040}",
                        "scriptSha1": (Path(owned) / "sha").read_text().strip(),
                    })
                    self.assertTrue((Path(owned) / "eval").exists())

    def test_shell_requires_serving_ca_before_reusing_existing_fixtures(self):
        with tempfile.TemporaryDirectory() as owned:
            cert_root = Path(owned) / "test.grpc-mtls"
            out = Path(f"{cert_root}.pre-v1-signer")
            for part in (
                "identity.json", "kube/tls.crt", "kube/tls.key", "kube/token",
                "account-jwt-api/binding.json", "account-jwt-api/validator-inventory.json", "api-token/token",
                "materializer/tls.crt", "materializer/tls.key", "materializer/ca.crt",
                "materializer-binding/binding.properties", "readiness-binding/binding.properties",
                "keyrings/request-digest/keyring", "keyrings/response-envelope/keyring",
            ):
                path = out / part
                path.parent.mkdir(parents=True, exist_ok=True)
                path.write_text("synthetic, never consumed\n")

            for operation in ("prepare", "reuse"):
                with self.subTest(operation=operation):
                    result = subprocess.run(
                        ["bash", "-c", '''
                            source "$1"
                            FIREMUD_SMOKE_OWNERSHIP_DIR_RESOLVED="$2"
                            FIREMUD_SMOKE_PROJECT_KEY=test
                            python3() { echo "unexpected fixture processing" >&2; return 99; }
                            "${3}_pre_v1_signer_fixtures" "$4"
                        ''', "fixture", str(SMOKE / "pre-v1-signer-fixtures.sh"), owned, operation, str(cert_root)],
                        check=False, capture_output=True, text=True,
                    )
                    self.assertEqual(result.returncode, 1, result.stderr)
                    self.assertIn("start a fresh claimed run", result.stderr)
                    self.assertNotIn("unexpected fixture processing", result.stderr)
            self.assertTrue((out / "identity.json").is_file())
            self.assertFalse((out / "account-jwt-api/serving-ca.pem").exists())


if __name__ == "__main__":
    unittest.main()
