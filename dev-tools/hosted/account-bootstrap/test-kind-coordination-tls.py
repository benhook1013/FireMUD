"""Focus the protected Coordination renderer on exact TLS and ACL inputs."""

import re
import subprocess
import unittest
from base64 import b64decode
from dataclasses import replace
from fnmatch import fnmatchcase
from hashlib import sha256
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch
from uuid import UUID

from kind_coordination_tls import (
    ACCOUNT_PREFIX,
    ENDPOINT,
    GAME_SESSION_PREFIX,
    OWNER_PRINCIPAL,
    PRIMARY_HOST,
    REDIS_ROOT,
    REPLICA_HOST,
    REPLICA_PRINCIPAL,
    OwnerProbeInput,
    PinnedInputs,
    ReplicaInput,
    RunScope,
    _verify_tls,
    game_session_selectors,
    render,
)
from kind_installed_issuer_layout import installed_issuer_partition_key

REPO = Path(__file__).resolve().parents[3]
SCOPE = RunScope(
    "disposable-fixture",
    UUID("11111111-1111-4111-8111-111111111111"),
    UUID("22222222-2222-4222-8222-222222222222"),
    "run-coordination",
)
URIS = {
    "account_coord_app": "rediss://account_coord_app:fixture%40account@redis-coord:6380/0",
    "gamesession_coord_app": "rediss://gamesession_coord_app:fixture%25session@redis-coord:6380/0",
}
REPLICA = ReplicaInput(SCOPE, ENDPOINT, REPLICA_HOST, "12bc" * 16)


def openssl(directory, *arguments):
    subprocess.run(
        ["openssl", *arguments], cwd=directory, stdin=subprocess.DEVNULL,
        capture_output=True, check=True, timeout=10,
    )


def create_ca(directory, name):
    openssl(
        directory, "req", "-x509", "-newkey", "rsa:2048", "-nodes",
        "-keyout", f"{name}.key", "-out", f"{name}.crt", "-days", "2", "-subj", f"/CN={name}",
        "-addext", "basicConstraints=critical,CA:TRUE",
        "-addext", "keyUsage=critical,keyCertSign,cRLSign",
        "-addext", "subjectKeyIdentifier=hash",
    )


def issue_leaf(directory, leaf, san=None, *, ca="ca"):
    extensions = (
        "basicConstraints=critical,CA:FALSE\nkeyUsage=critical,digitalSignature,keyEncipherment\n"
        "extendedKeyUsage=serverAuth\nsubjectKeyIdentifier=hash\nauthorityKeyIdentifier=keyid\n"
    )
    if san is not None:
        extensions += f"subjectAltName={san}\n"
    (directory / "leaf.ext").write_text(extensions, encoding="ascii")
    openssl(directory, "req", "-new", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=redis-coord",
            "-keyout", f"{leaf}.key", "-out", f"{leaf}.csr")
    openssl(directory, "x509", "-req", "-in", f"{leaf}.csr", "-CA", f"{ca}.crt", "-CAkey",
            f"{ca}.key", "-CAcreateserial", "-out", f"{leaf}.crt", "-days", "1", "-extfile", "leaf.ext")


class InstalledCaSizeTest(unittest.TestCase):
    def test_receiver_encoded_size_bound(self):
        from kind_coordination_tls import _encode_installed_ca

        # Inert sizing bytes; TLS certificate verification is independent.
        at_limit = b"x" * 12_288
        self.assertEqual(b64decode(_encode_installed_ca(at_limit)), at_limit)
        self.assertEqual(len(_encode_installed_ca(at_limit)), 16_384)
        with self.assertRaisesRegex(ValueError, "installed TLS input size limit"):
            _encode_installed_ca(at_limit + b"x")


class CoordinationTransportTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        temporary = TemporaryDirectory()
        cls.addClassCleanup(temporary.cleanup)
        directory = Path(temporary.name).resolve()
        create_ca(directory, "ca")
        create_ca(directory, "wrong")
        issue_leaf(directory, "tls", "DNS:redis-coord")
        issue_leaf(directory, "replica", "DNS:redis-coord-replica")
        issue_leaf(directory, "wrong-host", "DNS:redis-cache")
        issue_leaf(directory, "wide-host", "DNS:redis-coord,DNS:redis-cache")
        issue_leaf(directory, "cn-only")
        issue_leaf(directory, "wrong-issuer", "DNS:redis-coord", ca="wrong")
        cls.certificates = {path.name: path.read_bytes() for path in directory.iterdir() if path.is_file()}

    def setUp(self):
        temporary = TemporaryDirectory()
        self.addCleanup(temporary.cleanup)
        self.root = Path(temporary.name).resolve()
        (self.root / "redis.conf").write_bytes((REPO / "config/redis/redis.conf").read_bytes())
        for name in ("ca.crt", "tls.crt", "tls.key", "replica.crt", "replica.key"):
            (self.root / name).write_bytes(self.certificates[name])

    def pins(self, scope=SCOPE):
        names = ("redis.conf", "ca.crt", "tls.crt", "tls.key", "replica.crt", "replica.key")
        return PinnedInputs(scope, self.root, {
            name: sha256((self.root / name).read_bytes()).hexdigest() for name in names
        })

    def render(self, *, scope=SCOPE, pins=None, replica=REPLICA, uris=URIS, command_timeout=2000,
               ack_timeout=1500, owner_probe=None, **installed_options):
        return render(scope, pins or self.pins(), replica=replica, client_uris=uris,
                      command_timeout_ms=command_timeout, acknowledgement_timeout_ms=ack_timeout, owner_probe=owner_probe,
                      **installed_options)

    def render_installed_provisional(self, scope, **overrides):
        return self.render(
            scope=scope, pins=self.pins(scope), replica=replace(REPLICA, scope=scope),
            owner_probe=OwnerProbeInput(scope, "a" * 64, "b" * 64, "c" * 64),
            **({
                "installed_issuer_bootstrap": True,
                "installed_initial_account_barrier": True,
                "installed_actor_assignment": True,
                "installed_original_new_provisional": True,
            } | overrides),
        )

    def test_installed_original_new_provisional_adds_only_typed_primary_selectors(self):
        scope = replace(SCOPE, run_id="firemud-play-acde0123")
        held = self.render_installed_provisional(scope, installed_original_new_provisional=False)
        enabled = self.render_installed_provisional(scope)
        self.assertFalse(held.installed_original_new_provisional)
        self.assertTrue(enabled.installed_original_new_provisional)
        self.assertEqual(held.replica_files, enabled.replica_files)
        self.assertEqual(held.client_env, enabled.client_env)
        held_acl = held.redis_files["users.acl"].decode().splitlines()
        enabled_acl = enabled.redis_files["users.acl"].decode().splitlines()
        self.assertEqual(held_acl[:2] + held_acl[3:], enabled_acl[:2] + enabled_acl[3:])

        tag = "{g1-" + "[0-9a-f]" * 32 + "}"
        uuid = "-".join("[0-9a-f]" * count for count in (8, 4, 4, 4, 12))
        strings = f"~session:game:{tag}:{uuid}:{uuid} ~session:game:index:character:{tag}:{uuid}:{uuid}"
        tenant_sets = f"~session:game:index:account-tenant:{tag}:{uuid} ~session:game:index:tenant:{tag}"
        account_set = f"~session:game:index:account:{uuid}"
        retired = f"~session:game:index:account:retired:{{{account_set[1:]}}}"
        self.assertEqual(
            enabled_acl[2],
            held_acl[2] + (
                f" (~{installed_issuer_partition_key()} +hget)"
                f" ({strings} {tenant_sets} +evalsha)"
                f" ({strings} +type +pttl +get +set)"
                f" ({tenant_sets} +type +pttl +sismember +sadd)"
                f" ({account_set} {retired} +evalsha +type +pttl +sismember)"
                f" ({account_set} +sadd)"
            ),
        )

    def test_installed_original_new_provisional_rejects_missing_qualifiers(self):
        scope = replace(SCOPE, run_id="firemud-play-acde0123")
        for option, error in (
            ("installed_issuer_bootstrap", "installed protected fixture ops profile"),
            ("installed_initial_account_barrier", "requires INITIAL Account, issuer and actor owners"),
            ("installed_actor_assignment", "requires INITIAL Account, issuer and actor owners"),
        ):
            with self.subTest(option=option), self.assertRaisesRegex(ValueError, error):
                self.render_installed_provisional(scope, **{option: False})
        with self.assertRaisesRegex(ValueError, "installed protected fixture ops profile"):
            self.render_installed_provisional(SCOPE)

    def test_final_admission_keeps_exact_selectors_and_host_inventory(self):
        scope = replace(SCOPE, run_id="firemud-play-acde0123")
        held = self.render_installed_provisional(scope)
        final = self.render_installed_provisional(scope, installed_original_new_final=True)
        self.assertFalse(held.installed_original_new_final)
        self.assertTrue(final.installed_original_new_final)
        self.assertEqual(held.client_env, final.client_env)

        principal = f"user {OWNER_PRINCIPAL} "
        for old_files, new_files in (
            (held.redis_files, final.redis_files), (held.replica_files, final.replica_files),
        ):
            old_lines = old_files["users.acl"].decode().splitlines()
            new_lines = new_files["users.acl"].decode().splitlines()
            for old, new in zip(old_lines, new_lines, strict=True):
                if old.startswith(principal):
                    self.assertNotIn("+acl|users", old)
                    self.assertEqual(new, old.replace("+config|get", "+config|get +acl|users"))
                elif not old.startswith("user gamesession_coord_app "):
                    self.assertEqual(new, old)

        old = held.redis_files["users.acl"].decode().splitlines()[2]
        new = final.redis_files["users.acl"].decode().splitlines()[2]
        self.assertTrue(new.startswith(old))
        # A rule outside parentheses would widen the principal's root permissions.
        self.assertRegex(new[len(old):], r"\A(?: \([^()]*\))+\Z")
        self.assertRegex(old, r"\(~session:game:account-admission:[^()]* \+hlen \+hgetall \+hset\)")
        selectors = [rule.split() for rule in re.findall(r"\(([^()]*)\)", new[len(old):])]

        def allows(command, *keys):
            return any(
                command in selector
                and all(any(pattern.startswith("~") and fnmatchcase(key, pattern[1:]) for pattern in selector)
                        for key in keys)
                for selector in selectors
            )

        ids = "a" * 32, "b" * 32, "c" * 32
        region = "{r1-" + "-".join(ids) + "}"
        tenant = "{g1-" + ids[0] + "}"
        uuid = "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"
        meta, lease = f"tick:{region}:meta", f"tick-executor-lease:{region}"
        binding = f"tick:{region}:session-binding:"
        session = f"session:game:{tenant}:{uuid}:{uuid}"
        character = f"session:game:index:character:{tenant}:{uuid}:{uuid}"
        account_index = f"session:game:index:account-tenant:{tenant}:{uuid}"
        tenant_index = f"session:game:index:tenant:{tenant}"
        account = f"session:game:account-admission:{tenant}:{uuid}:{uuid}"
        issuer = f"session:game:issuer-admission:{tenant}:firemud-account-service:{uuid}:{uuid}"
        execution = f"session:game:capacity-execution:{tenant}:{uuid}"
        origin = f"session:game:capacity-origin:{tenant}:{uuid}"

        self.assertTrue(allows("+time"))
        self.assertTrue(allows("+evalsha", meta, lease, binding + "9"))
        self.assertTrue(allows("+evalsha", meta, lease, binding + "9223372036854775807"))
        self.assertTrue(allows("+evalsha", session, character, account_index, tenant_index,
                               account, issuer, execution, origin))
        for command, key in (
            ("+set", lease), ("+pexpire", lease), ("+hset", meta), ("+hlen", binding + "9"),
            ("+hget", account), ("+hlen", account), ("+hgetall", issuer), ("+hset", issuer),
            ("+hset", execution), ("+hgetall", execution), ("+hset", origin), ("+hgetall", origin),
        ):
            self.assertTrue(allows(command, key), (command, key))
        for extra in ("", "0", "09", "9:tail", "1" * 20):
            self.assertFalse(allows("+evalsha", meta, lease, binding + extra), extra)
        for command, key in (
            ("+hset", lease), ("+set", meta), ("+hset", account),
            ("+hset", issuer.replace("firemud-account-service", "other-issuer")),
            ("+hset", execution + ":extra"), ("+hset", f"tick:{region}:transfer-receipt:{uuid}"),
            ("+del", execution), ("+flushall", execution), ("+acl|users", execution),
        ):
            self.assertFalse(allows(command, key), (command, key))
        self.assertFalse(allows("+evalsha", meta, execution))

    def test_ended_admissions_may_delete_a_closed_login_context_but_no_session(self):
        flags = {"initial_account_barrier": True, "original_new_provisional": True, "original_new_final": True}
        context = "~session:game:initial-context:v1:*"
        self.assertNotIn("+del", game_session_selectors(**flags))
        ended = game_session_selectors(**flags, admission_ended=True)
        self.assertIn(f" ({context} +del)", ended)
        deletable = [rule for rule in re.findall(r"\(([^()]*)\)", ended) if "+del" in rule.split()]
        session = f"session:game:{{g1-{'a' * 32}}}:" + ":".join(["aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee"] * 2)
        for rule in deletable:
            self.assertFalse(any(fnmatchcase(session, key[1:]) for key in rule.split() if key.startswith("~")), rule)

    def test_final_admission_requires_explicit_opt_in_and_provisional_owner(self):
        scope = replace(SCOPE, run_id="firemud-play-acde0123")
        with self.assertRaisesRegex(ValueError, "requires the installed Original NEW provisional owner"):
            self.render_installed_provisional(
                scope, installed_original_new_provisional=False, installed_original_new_final=True,
            )
        with self.assertRaisesRegex(ValueError, "requires the installed Original NEW provisional owner"):
            self.render_installed_provisional(scope, installed_original_new_final="true")

    def test_installed_issuer_bootstrap_grants_one_exact_partition_to_game_session(self):
        default_acl = self.render().redis_files["users.acl"].decode().splitlines()
        with self.assertRaisesRegex(ValueError, "separate fixture ops"):
            self.render(installed_issuer_bootstrap=True)
        owner = OwnerProbeInput(SCOPE, "a" * 64, "b" * 64, "c" * 64)
        applied = self.render(owner_probe=owner, installed_issuer_bootstrap=True)
        for files in (applied.redis_files, applied.replica_files):
            acl = files["users.acl"].decode()
            self.assertIn("+acl|getuser +acl|dryrun +config|get", acl)
            self.assertEqual(sum(line.startswith("user coord_ops_ro ") for line in acl.splitlines()), 1)
            self.assertIn(b"protected-mode yes", files["redis.conf"])
        self.assertTrue(all("coord_ops_ro" not in str(env) for env in applied.client_env.values()))
        issued_acl = applied.redis_files["users.acl"].decode().splitlines()
        expected = f" (~{installed_issuer_partition_key()} +evalsha +type +pttl +hlen +hgetall +hset)"
        self.assertEqual(issued_acl[2], default_acl[2] + expected)
        self.assertEqual(issued_acl[:2] + issued_acl[3:4], default_acl[:2] + default_acl[3:])
        self.assertNotIn("issuer:", applied.replica_files["users.acl"].decode())

    def test_fixed_tls_aof_acl_and_replicated_protected_client_wiring(self):
        transport = self.render()
        self.assertEqual(transport, self.render())
        config = transport.redis_files["redis.conf"].decode().splitlines()
        for line in (
            "port 0", "tls-port 6380", "tls-replication yes", "appendonly yes",
            "appendfsync always", f"aclfile {REDIS_ROOT / 'users.acl'}",
        ):
            self.assertIn(line, config)
        acl = transport.redis_files["users.acl"].decode().splitlines()
        self.assertEqual("user default reset off", acl[0])
        self.assertEqual(4, len(acl))
        expected_commands = [
            "+hello", "+ping", "+client|setinfo", "+acl|whoami", "+script|load",
            "+evalsha", "+get", "+set", "+pexpiretime", "+pttl", "+type", "+waitaof",
        ]
        expected_profiles = (
            ("account_coord_app", b"fixture@account", [
                "~session:auth:token:*", "~session:auth:generation:issuer:*",
                "~session:auth:generation:account:*", "~session:auth:generation:tenant:*",
                "~session:auth:generation:membership:*",
            ]),
            ("gamesession_coord_app", b"fixture%session", [
                "~session:game:initial-context:v1:*",
            ]),
        )
        for line, (principal, password, keys) in zip(acl[1:3], expected_profiles, strict=True):
            with self.subTest(principal=principal):
                self.assertEqual(
                    ["user", principal, "reset", "on", "#" + sha256(password).hexdigest(),
                     "resetchannels", *keys, *expected_commands],
                    line.split(),
                )
                self.assertNotIn(password.decode(), line)
        self.assertEqual(URIS["account_coord_app"], transport.client_env["account-service"][ACCOUNT_PREFIX + "URI"])
        self.assertEqual("1", transport.client_env["account-service"][ACCOUNT_PREFIX + "REQUIRED_REPLICA_AOF_COUNT"])
        game_session = transport.client_env["game-session-service"]
        self.assertEqual(URIS["gamesession_coord_app"], game_session[GAME_SESSION_PREFIX + "URI"])
        self.assertEqual("REPLICATED", game_session[GAME_SESSION_PREFIX + "PROFILE"])
        self.assertEqual("1", game_session[GAME_SESSION_PREFIX + "REQUIRED_REPLICA_AOF_COUNT"])
        self.assertEqual(SCOPE.protected_binding_id, game_session[GAME_SESSION_PREFIX + "PROTECTED_BINDING_ID"])
        self.assertEqual(sha256(transport.redis_files["ca.crt"]).hexdigest(), transport.ca_sha256)
        for service, prefix in (("account-service", ACCOUNT_PREFIX), ("game-session-service", GAME_SESSION_PREFIX)):
            client = transport.client_env[service]
            self.assertEqual(transport.redis_files["ca.crt"], b64decode(client[prefix + "INSTALLED_CA_PEM_BASE64"]))
            self.assertEqual(transport.ca_sha256, client[prefix + "INSTALLED_CA_SHA256"])
        self.assertNotIn("fixture%40account", repr(transport))
        self.assertNotIn("PRIVATE KEY", repr(transport))

    def test_replica_receives_only_its_own_private_files_and_restricted_upstream_identity(self):
        transport = self.render()
        primary_acl = transport.redis_files["users.acl"].decode().splitlines()
        replica_acl = primary_acl[-1].split()
        replica_digest = sha256(REPLICA.password.encode("ascii")).hexdigest()
        self.assertEqual(
            ["user", REPLICA_PRINCIPAL, "reset", "on", "#" + replica_digest,
             "resetchannels", "+ping", "+replconf", "+psync"],
            replica_acl,
        )
        self.assertNotIn(REPLICA.password.encode(), b"".join(transport.redis_files.values()))
        self.assertNotIn(REPLICA.password, repr(transport))
        self.assertNotIn(REPLICA.password, repr(REPLICA))
        self.assertEqual(b"user default reset off\n", transport.replica_files["users.acl"])
        self.assertEqual(self.certificates["replica.key"], transport.replica_files["tls.key"])
        self.assertEqual(self.certificates["tls.key"], transport.redis_files["tls.key"])
        replica_config = transport.replica_files["redis.conf"].decode().splitlines()
        for line in ("bind 127.0.0.1", "port 0", "tls-port 6380", "tls-replication yes",
                     "replicaof redis-coord 6380", "tls-expected-peer-name redis-coord",
                     "replica-read-only yes", "appendonly yes", "appendfsync always",
                     f"masteruser {REPLICA_PRINCIPAL}", f"masterauth {REPLICA.password}"):
            self.assertIn(line, replica_config)

    def test_owner_probe_is_confined_to_one_expiring_test_key_and_two_distinct_observers(self):
        primary_pass = "1" * 64
        replica_pass = "2" * 64
        owner = OwnerProbeInput(SCOPE, primary_pass, replica_pass)
        transport = self.render(owner_probe=owner)
        primary_acl = transport.redis_files["users.acl"].decode().splitlines()
        replica_acl = transport.replica_files["users.acl"].decode().splitlines()
        self.assertEqual(primary_acl[:-1], self.render().redis_files["users.acl"].decode().splitlines())
        self.assertEqual(transport.owner_probe_key, owner.key)
        self.assertEqual(
            primary_acl[-1].split(),
            ["user", "coord_fixture_owner", "reset", "on", "#" + sha256(primary_pass.encode()).hexdigest(),
             "resetchannels", "~" + owner.key, "+hello", "+ping", "+client|setinfo", "+client|id", "+info",
             "+get", "+set", "+waitaof"],
        )
        self.assertEqual(
            replica_acl[-1].split(),
            ["user", "coord_fixture_owner", "reset", "on", "#" + sha256(replica_pass.encode()).hexdigest(),
             "resetchannels", "+hello", "+ping", "+client|setinfo", "+client|id", "+info"],
        )
        self.assertNotIn(primary_pass, repr(owner))
        self.assertNotIn(replica_pass, repr(owner))
        for invalid in (replace(owner, replica_password=primary_pass), replace(owner, primary_password=REPLICA.password)):
            with self.assertRaisesRegex(ValueError, "independent scoped credentials"):
                self.render(owner_probe=invalid)

    def test_rejects_wrong_replica_scope_endpoint_identity_and_shared_password(self):
        for override in (None, replace(REPLICA, scope=replace(SCOPE, run_id="wrong-run")),
                         replace(REPLICA, primary_endpoint=f"{REPLICA_HOST}:6380"),
                         replace(REPLICA, replica_host="redis-coord"),
                         replace(REPLICA, password="bad secret\n")):
            with self.subTest(replica=override), self.assertRaisesRegex(ValueError, "replica topology"):
                self.render(replica=override)
        shared = URIS["account_coord_app"].replace("fixture%40account", REPLICA.password)
        with self.assertRaisesRegex(ValueError, "independent credential") as failure:
            self.render(uris={**URIS, "account_coord_app": shared})
        self.assertNotIn(REPLICA.password, str(failure.exception))

    def test_rejects_replica_certificate_for_wrong_node_even_when_repinned(self):
        (self.root / "replica.crt").write_bytes(self.certificates["wrong-host.crt"])
        (self.root / "replica.key").write_bytes(self.certificates["wrong-host.key"])
        with self.assertRaisesRegex(ValueError, "certificate"):
            self.render()

    def test_rejects_scope_and_input_path_drift(self):
        pins = self.pins()
        for scope in (replace(SCOPE, run_id="another-run"), replace(SCOPE, namespace="other"),
                      replace(SCOPE, cluster_uid=SCOPE.namespace_uid)):
            with self.subTest(scope=scope), self.assertRaisesRegex(ValueError, "scope"):
                self.render(scope=scope, pins=pins)
        with self.assertRaisesRegex(ValueError, "path"):
            self.render(pins=replace(pins, root=self.root / "missing"))
        key = self.root / "tls.key"
        key.rename(self.root / "key-target")
        key.symlink_to(self.root / "key-target")
        with self.assertRaisesRegex(ValueError, "path"):
            self.render(pins=pins)

    def test_rejects_wrong_pin_and_altered_base_even_when_repinned(self):
        pins = self.pins()
        (self.root / "ca.crt").write_bytes(self.certificates["wrong.crt"])
        with self.assertRaisesRegex(ValueError, "content"):
            self.render(pins=pins)
        (self.root / "redis.conf").write_text("appendonly no\n", encoding="ascii")
        with self.assertRaisesRegex(ValueError, "digests"):
            self.render()

    def test_rejects_invalid_tls_even_when_repinned(self):
        for name in ("wrong-host", "wide-host", "cn-only", "wrong-issuer"):
            with self.subTest(name=name), self.assertRaisesRegex(ValueError, "certificate"):
                for suffix in (".crt", ".key"):
                    (self.root / ("tls" + suffix)).write_bytes(self.certificates[name + suffix])
                self.render()
        (self.root / "tls.crt").write_bytes(self.certificates["tls.crt"])
        with self.assertRaisesRegex(ValueError, "private key"):
            self.render()

    def test_rejects_wrong_client_scope_and_plaintext_without_disclosing_credentials(self):
        for principal, encoded_password, other_password in (
            ("account_coord_app", "fixture%40account", "fixture%25session"),
            ("gamesession_coord_app", "fixture%25session", "fixture%40account"),
        ):
            actual = URIS[principal]
            for mutation, uri in (
                ("plaintext", actual.replace("rediss", "redis", 1)),
                ("default principal", actual.replace(principal, "default", 1)),
                ("wrong endpoint", actual.replace("redis-coord", "redis-cache")),
                ("query override", actual + "?verify=false"),
                ("control byte", actual.replace(encoded_password, "fixture%00invalid")),
                ("shared credential", actual.replace(encoded_password, other_password)),
            ):
                with self.subTest(principal=principal, mutation=mutation):
                    with self.assertRaises(ValueError) as failure:
                        self.render(uris={**URIS, principal: uri})
                    message = str(failure.exception)
                    for secret in (
                        "fixture@account", "fixture%session", "fixture%40account", "fixture%25session",
                    ):
                        self.assertNotIn(secret, message)
                    self.assertNotIn("fixture%", message)
                    self.assertIsNone(failure.exception.__cause__)
        with self.assertRaisesRegex(ValueError, "bounded"):
            self.render(command_timeout=1500)


class CoordinationPublicKeyIdentityTest(unittest.TestCase):
    def test_derived_public_key_identities_must_be_distinct_from_the_ca(self):
        files = {
            name: b"-----BEGIN CERTIFICATE-----\n" + label + b"\n-----END CERTIFICATE-----\n"
            for name, label in (("ca.crt", b"CA"), ("tls.crt", b"PRIMARY"), ("replica.crt", b"REPLICA"))
        }
        files.update({"tls.key": b"inert primary fixture", "replica.key": b"inert replica fixture"})
        for duplicate in (None, "tls", "replica"):
            with self.subTest(duplicate=duplicate):
                identities = {"ca": b"root identity", "tls": b"primary identity", "replica": b"replica identity"}
                if duplicate:
                    identities[duplicate] = identities["ca"]

                def checked_metadata(_directory, *args, identities=identities):
                    if args[0] == "verify":
                        return b""
                    if args[-1] == "basicConstraints":
                        return b"CA:TRUE"
                    if args[-1] == "subjectAltName":
                        host = PRIMARY_HOST if args[2] == "tls.crt" else REPLICA_HOST
                        return ("DNS:" + host).encode("ascii")
                    self.assertIn(args[-1], ("-pubkey", "-pubout"))
                    return identities[Path(args[2]).stem]

                with patch("kind_coordination_tls._openssl", side_effect=checked_metadata):
                    if duplicate:
                        with self.assertRaisesRegex(ValueError, "requires its own matching private key"):
                            _verify_tls(files)
                    else:
                        _verify_tls(files)


if __name__ == "__main__":
    unittest.main()
