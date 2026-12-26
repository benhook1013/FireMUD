"""Keys, certificates and passwords of one installation, and the one workload that may mount each.

Everything is generated once into the owner-only install folder. The two CA keys, the operator key,
the readiness harness key and the INITIAL attestor key never enter the cluster. Account's token
signer is not made here: Account orders it and the materializer writes it (ADR 0014).
"""

import base64
import datetime
import json
import secrets
import time
from hashlib import sha256
from uuid import uuid4

import first_walk_layout as layout
from cryptography import x509
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import rsa
from cryptography.hazmat.primitives.serialization import Encoding, NoEncryption, PrivateFormat, PublicFormat
from cryptography.hazmat.primitives.serialization.pkcs12 import PKCS12Certificate, serialize_java_truststore
from cryptography.x509.oid import ExtendedKeyUsageOID, NameOID
from kind_coordination_tls import (
    game_session_selectors,
    login_acl,
    migration_observer_acl,
    ops_acl,
    replica_acl_user,
    replica_config,
    server_config,
)
from kind_native_backing import require, write_private

OBSERVER = "playable_dev_observer"
_OBSERVER_COMMANDS = "+hello +ping +info +client|setinfo +config|get +acl|getuser +acl|list +dbsize"
_CERTIFICATE_DAYS = 365
# Gateway's single-use browser tokens (ADR 0029). Account only reads whether they may be issued.
_CONNECT_TOKENS = "gateway:connect-token:{gateway-connect-token-replay-v1}:"
_GATEWAY_ACL = (f"~{_CONNECT_TOKENS}* +hello +ping +client|setinfo +acl|whoami +info +eval +waitaof +time +get +set "
                "+del +exists +pexpiretime +hget +hmget +hgetall +hset")
# The cache keys that each service's own code uses. Every other service has none. Channels: nobody uses any.
_CACHE_KEYS = {
    layout.ACCOUNT: ("session:auth:account:*", "session:auth:tenant:*"),
    layout.AUTOMATION: ("automation:*",),
    layout.ENTITY: ("tick:lock:*", "characterGraph::*", "conflict:entity:*"),
    layout.GAME_SESSION: (
        "sessionctx:*", "gamesession:*", "gameplaypresence:*", "accountrecentpresence:*", "screenbuffer:*",
        "lookcache:*", "conflict:*", "ratelimit:[0-9]*", "ipconn:*", "sessionip:*"),
    layout.WORLD: ("room:*",),
    layout.GATEWAY: ("request_rate_limiter.*",),
}
# Spring's RedisTemplate writes a key as a serialized Java string: these seven bytes, two of them its length, and then
# the key. StringRedisTemplate writes the key alone. The services use both, also for the same key.
_JAVA_STRING = "?" * 7
# What Account's sign-in limit script needs, on its own keys only.
_ABUSE_ACL = ("~ratelimit:account-credential:v1:* +hello +ping +client|setinfo +acl|whoami +script|load +evalsha "
              "+info +time +dbsize +strlen +get +set +memory|usage +del +pexpiretime")

# Each TLS leaf: its Secret, the DNS names it proves, the SPIFFE identity and the workload that mounts it.
_LEAVES = {
    **{f"firemud-grpc-{name}": ((layout.service_dns(name), "localhost"), name, name) for name in layout.SERVICES},
    "playable-dev-gateway-internal-ws": (
        (layout.service_dns("spring-cloud-gateway-mtls"),), None, layout.GATEWAY),
    "playable-dev-tcp-proxy-bridge": ((layout.service_dns(layout.TCP_PROXY),), layout.TCP_PROXY, layout.TCP_PROXY),
    # The proxy in front asks for a name that starts with the player's address.
    "playable-dev-telnet-server": (
        (layout.service_dns(layout.TCP_PROXY), f"*.{layout.TELNET_EDGE}.{layout.service_dns(layout.TCP_PROXY)}"),
        None, layout.TCP_PROXY),
    **{f"{name}-tls": ((name, layout.service_dns(name)), None, name) for name in layout.BACKING},
    f"{layout.MATERIALIZER}-client": ((), layout.MATERIALIZER, layout.MATERIALIZER),
}

# Every Secret and the only workload allowed to mount or reference it.
SECRET_OWNERS = {
    **{secret: owner for secret, (_, _, owner) in _LEAVES.items()},
    **{f"{name}-database": name for name in layout.DATABASES},
    **{f"{name}-redis-cache": name for name in (*layout.DATABASES, layout.GATEWAY)},
    layout.SIGNER_SECRET: layout.ACCOUNT,
    "account-coordination": layout.ACCOUNT,
    "account-login-coordination": layout.ACCOUNT,
    "account-abuse-cache": layout.ACCOUNT,
    "account-first-walk-keys": layout.ACCOUNT,
    "control-ui-keyring": layout.ACCOUNT,
    "account-abuse-hmac": layout.ACCOUNT,
    "game-session-coordination": layout.GAME_SESSION,
    "gateway-coordination": layout.GATEWAY,
    "connect-context-signing": layout.GATEWAY,
}


# One shared Secret holds public bytes only: the workload CA.
PUBLIC_SECRETS = {"firemud-grpc-tls"}


def _private_pem(key):
    return key.private_bytes(Encoding.PEM, PrivateFormat.PKCS8, NoEncryption())


def _new_key():
    return rsa.generate_private_key(public_exponent=65537, key_size=3072)


def _certificate(subject, key, issuer, issuer_key, *, sans=(), uri=None, usages=(), authority=False):
    now = datetime.datetime.now(datetime.UTC)
    name = x509.Name([x509.NameAttribute(NameOID.COMMON_NAME, subject)])
    builder = (
        x509.CertificateBuilder().subject_name(name).issuer_name(issuer.subject if issuer else name)
        .public_key(key.public_key()).serial_number(x509.random_serial_number())
        .not_valid_before(now - datetime.timedelta(minutes=5))
        .not_valid_after(now + datetime.timedelta(days=_CERTIFICATE_DAYS))
        .add_extension(x509.BasicConstraints(ca=authority, path_length=0 if authority else None), critical=True)
        .add_extension(x509.KeyUsage(
            digital_signature=not authority, key_encipherment=not authority, key_cert_sign=authority, crl_sign=authority,
            content_commitment=False, data_encipherment=False, key_agreement=False, encipher_only=False,
            decipher_only=False), critical=True)
        .add_extension(x509.SubjectKeyIdentifier.from_public_key(key.public_key()), critical=False)
        .add_extension(x509.AuthorityKeyIdentifier.from_issuer_public_key(issuer_key.public_key()), critical=False)
    )
    if usages:
        builder = builder.add_extension(x509.ExtendedKeyUsage(usages), critical=False)
    names = [x509.DNSName(value) for value in sans]
    if uri is not None:
        names.append(x509.UniformResourceIdentifier(uri))
    if names:
        builder = builder.add_extension(x509.SubjectAlternativeName(names), critical=False)
    return builder.sign(issuer_key, hashes.SHA256())


class InstallKeys:
    """The generated material. ``files`` maps a relative path in the install folder to its bytes."""

    def __init__(self, folder):
        self.root = folder / "keys"

    def __repr__(self):
        return "InstallKeys[redacted]"

    def _write(self, name, content):
        path = self.root / name
        path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
        write_private(path, content)

    def read(self, name):
        path = self.root / name
        meta = path.lstat()
        require(not meta.st_mode & 0o077 and path.resolve() == path, "An install key is not private")
        return path.read_bytes()

    def generate(self):
        """Create everything once. A partly written folder is refused, never completed or replaced."""
        self.root.mkdir(mode=0o700)
        both = [ExtendedKeyUsageOID.SERVER_AUTH, ExtendedKeyUsageOID.CLIENT_AUTH]
        authorities = {}
        for name, title in (("workload-ca", "FireMUD playable-dev workloads"), ("operator-ca", "FireMUD playable-dev installation operator CA")):
            key = _new_key()
            certificate = _certificate(title, key, None, key, authority=True)
            authorities[name] = certificate, key
            self._write(f"{name}/ca.crt", certificate.public_bytes(Encoding.PEM))
            self._write(f"{name}/ca.key", _private_pem(key))
        operator = _new_key()
        self._write("operator/tls.key", _private_pem(operator))
        self._write("operator/tls.crt", _certificate(
            "playable-dev-installation-operator", operator, *authorities["operator-ca"], uri=layout.OPERATOR_URI,
            usages=[ExtendedKeyUsageOID.CLIENT_AUTH]).public_bytes(Encoding.PEM))
        harness = _new_key()
        self._write("harness/tls.key", _private_pem(harness))
        self._write("harness/tls.crt", _certificate(
            layout.READINESS_HARNESS, harness, *authorities["workload-ca"], usages=[ExtendedKeyUsageOID.CLIENT_AUTH],
            uri=layout.workload_uri(layout.READINESS_HARNESS)).public_bytes(Encoding.PEM))
        for secret, (names, identity, _) in _LEAVES.items():
            key = _new_key()
            self._write(f"leaf/{secret}/tls.key", _private_pem(key))
            self._write(f"leaf/{secret}/tls.crt", _certificate(
                names[0] if names else identity, key, *authorities["workload-ca"], sans=names,
                usages=both if names else [ExtendedKeyUsageOID.CLIENT_AUTH],
                uri=None if identity is None else layout.workload_uri(identity)).public_bytes(Encoding.PEM))
        self._write("attestor/private.pem", _private_pem(_new_key()))
        # A PKCS#12 file is salted, so writing it again would differ from the immutable one in the cluster.
        self._write("workload-ca/truststore.p12", serialize_java_truststore(
            [PKCS12Certificate(authorities["workload-ca"][0], b"playable-dev-workloads")], NoEncryption()))
        connect_context = _new_key()
        self._write("connect-context/private.pem", _private_pem(connect_context))
        self._write("connect-context/public.pem", connect_context.public_key().public_bytes(
            Encoding.PEM, PublicFormat.SubjectPublicKeyInfo))
        self._write("passwords.json", json.dumps({
            "postgres": secrets.token_hex(32),
            "migration-postgres": secrets.token_hex(32),
            "migration-redis": secrets.token_hex(32),
            "abuse-hmac": secrets.token_hex(32),
            "abuse-cache": secrets.token_hex(32),
            "start-session-fingerprint": secrets.token_hex(32),
            **{person: secrets.token_urlsafe(24) + "aA1!" for person in layout.PEOPLE},
            **{"name/" + person: secrets.token_hex(5) for person in layout.PEOPLE},
            **{f"database/{name}": secrets.token_hex(32) for name in layout.DATABASES},
            **{f"cache/{name}": secrets.token_hex(32) for name in (*layout.DATABASES, layout.GATEWAY)},
            **{f"coord/{name}": secrets.token_hex(32) for name in (
                "account_coord_app", "gamesession_coord_app", "gateway_coord_app", "coord_replica", "coord_ops_ro", OBSERVER)},
            **{f"keyring/{name}": base64.urlsafe_b64encode(secrets.token_bytes(32)).decode().rstrip("=") for name in (
                "encryption", "request-mac", "start-session-keyring", "request-digest", "response-envelope")},
            "request-digest-until": str(int((time.time() + _CERTIFICATE_DAYS * 86400) * 1000)),
        }))
        self._write("enrollment-policy.json", json.dumps(_enrollment_policy()))
        # Written last: without it this folder never counts as complete.
        self._write("complete", "firemud-playable-dev-keys/v1\n")

    @property
    def complete(self):
        return (self.root / "complete").is_file()

    @property
    def started(self):
        return self.root.exists()

    def edge_client(self):
        """A fresh certificate with its key, by which TCP Proxy knows the proxy in front of it."""
        issuer = x509.load_pem_x509_certificate(self.read("workload-ca/ca.crt"))
        issuer_key = serialization.load_pem_private_key(self.read("workload-ca/ca.key"), None)
        key = _new_key()
        return _certificate(layout.TELNET_EDGE, key, issuer, issuer_key, usages=[ExtendedKeyUsageOID.CLIENT_AUTH],
                            uri=layout.workload_uri(layout.TELNET_EDGE)).public_bytes(Encoding.PEM) + _private_pem(key)

    def valid_until(self):
        """Every certificate here was made at the same moment for the same time."""
        return x509.load_pem_x509_certificate(self.read("workload-ca/ca.crt")).not_valid_after_utc

    def password(self, name):
        return json.loads(self.read("passwords.json"))[name]

    def account(self, person):
        """The user name and email address of one person. Neither can be guessed from this public code."""
        (name, email), own = layout.PEOPLE[person], self.password("name/" + person)
        return name + own, email.replace("@", f"-{own}@")

    def sign_in(self, person):
        """The email address and password that LOGIN takes."""
        return self.account(person)[1], self.password(person)

    def attestor(self):
        return serialization.load_pem_private_key(self.read("attestor/private.pem"), None)

    # What each workload mounts

    def _hash(self, name):
        return sha256(self.password(name).encode("ascii")).hexdigest()

    def redis_files(self, member, base_config, *, migration=False):
        """One Redis member's private inputs. During the migration only its finite observer can log in."""
        common = server_config(base_config, protected_mode=True)
        config = common if member != "redis-coord-replica" else replica_config(common, self.password("coord/coord_replica"))
        users = ["user default reset off"]
        if migration:
            users.append(migration_observer_acl(self._hash("migration-redis")))
        elif member == "redis-cache":
            users += [
                " ".join([f"user {name} reset on #{self._hash('cache/' + name)} resetchannels",
                          *(f"~{form}{keys}" for keys in _CACHE_KEYS.get(name, ()) for form in ("", _JAVA_STRING)), "+@all -@admin -@dangerous +info"])
                for name in (*layout.DATABASES, layout.GATEWAY)
            ]
            users.append(f"user account_cache_app reset on #{self._hash('abuse-cache')} resetchannels {_ABUSE_ACL}")
            # The sign-in limits need a small, bounded cache with an exact eviction rule.
            config += b"maxmemory 64mb\nmaxmemory-policy allkeys-lru\n"
        elif member == "redis-coord":
            game_session = login_acl("gamesession_coord_app", self._hash("coord/gamesession_coord_app"))
            users += [
                # Creating the tenant keeps a receipt beside the creator's token; the token script
                # refuses late writes by the server clock.
                login_acl("account_coord_app", self._hash("coord/account_coord_app"))
                + " ~session:auth:creation-admission:{session:auth:token:*}:* +info +time"
                f" (~{_CONNECT_TOKENS}readiness +hgetall)"
                # Account's older sign-in records, until the issued-token registry replaces them.
                " (~session:auth:account:* ~session:auth:tenant:* +get +set)"
                # Logging out on the page removes that sign-in.
                " (~session:auth:account:* +del)",
                game_session + " +info" + game_session_selectors(
                    initial_account_barrier=True, original_new_provisional=True, original_new_final=True,
                    admission_ended=True, movement=True),
                f"user gateway_coord_app reset on #{self._hash('coord/gateway_coord_app')} resetchannels {_GATEWAY_ACL}",
                replica_acl_user(self._hash("coord/coord_replica")),
            ]
        if not migration:
            if member != "redis-cache":
                users.append(ops_acl(self._hash("coord/coord_ops_ro")))
            users.append(f"user {OBSERVER} reset on #{self._hash('coord/' + OBSERVER)} resetchannels {_OBSERVER_COMMANDS}")
        return {
            "ca.crt": self.read("workload-ca/ca.crt"),
            "tls.crt": self.read(f"leaf/{member}-tls/tls.crt"),
            "tls.key": self.read(f"leaf/{member}-tls/tls.key"),
            "redis.conf": config,
            "users.acl": ("\n".join(users) + "\n").encode("ascii"),
        }

    def _keyring(self, name):
        return f"firemud-account-response-envelope-keyring-v1\nactive {name}-1 {self.password('keyring/' + name)}\n".encode("ascii")

    def secrets(self, base_config):
        """Every final Secret by name. ``SECRET_OWNERS`` says who may mount it."""
        ca = self.read("workload-ca/ca.crt")
        rows = {}
        for secret in _LEAVES:
            member = secret.removesuffix("-tls")
            if member in layout.REDIS:
                rows[secret] = self.redis_files(member, base_config)
            else:
                rows[secret] = {"tls.crt": self.read(f"leaf/{secret}/tls.crt"),
                                "tls.key": self.read(f"leaf/{secret}/tls.key"), "ca.crt": ca}
        for name, database in layout.DATABASES.items():
            rows[f"{name}-database"] = {
                "FIREMUD_POSTGRES_USERNAME": database, "FIREMUD_POSTGRES_DATABASE": database,
                "FIREMUD_POSTGRES_PASSWORD": self.password(f"database/{name}"),
            }
        for name in (*layout.DATABASES, layout.GATEWAY):
            prefix = "SPRING_DATA_REDIS_" if name == layout.GATEWAY else "FIREMUD_REDIS_CACHE_"
            rows[f"{name}-redis-cache"] = {prefix + "USERNAME": name, prefix + "PASSWORD": self.password(f"cache/{name}")}
        for secret, user in (("account-coordination", "account_coord_app"),
                             ("game-session-coordination", "gamesession_coord_app"),
                             ("gateway-coordination", "gateway_coord_app")):
            rows[secret] = {"username": user, "password": self.password(f"coord/{user}"), "ca.crt": ca}
        rows["connect-context-signing"] = {"private.pem": self.read("connect-context/private.pem")}
        rows["control-ui-keyring"] = {name: self._keyring(name) for name in ("encryption", "request-mac")}
        rows["account-abuse-hmac"] = {"key": self.password("abuse-hmac")}
        rows["account-abuse-cache"] = {
            "username": "account_cache_app", "password": self.password("abuse-cache"), "ca.crt": ca}
        rows["account-login-coordination"] = {
            "uri": f"rediss://account_coord_app:{self.password('coord/account_coord_app')}"
                   f"@{layout.service_dns('redis-coord')}:6380/0"}
        rows["account-first-walk-keys"] = {
            "start-session-fingerprint": self.password("start-session-fingerprint"),
            "start-session-keyring": self._keyring("start-session-keyring"),
            "response-envelope": self._keyring("response-envelope"),
            "request-digest": (
                "firemud-account-credential-request-digest-keyring-v1\nactive request-digest-1 "
                f"{self.password('request-digest-until')} {self.password('keyring/request-digest')}\n"),
        }
        rows[layout.SIGNER_SECRET] = {}
        require(rows.keys() == SECRET_OWNERS.keys(), "Every Secret needs exactly one owning workload")
        return [secret_object(name, data) for name, data in sorted(rows.items()) if name != layout.SIGNER_SECRET]

    def public_config(self):
        """Public trust only."""
        ca = self.read("workload-ca/ca.crt")
        trust = self.read("workload-ca/truststore.p12")
        return [
            secret_object("firemud-grpc-tls", {"ca.crt": ca}),
            config_map("playable-dev-operator-ca", {"ca.crt": self.read("operator-ca/ca.crt").decode("ascii")}),
            {**config_map("playable-dev-redis-trust", {}),
             "binaryData": {"truststore.p12": base64.b64encode(trust).decode("ascii")}},
            config_map("connect-context-verification", {
                "public.pem": self.read("connect-context/public.pem").decode("ascii")}),
            config_map("account-enrollment-policy", json.loads(self.read("enrollment-policy.json"))),
        ]

    def spki(self, leaf):
        """The SHA-256 of a generated certificate's public key, as Account's trust bindings pin it."""
        return sha256(x509.load_pem_x509_certificate(self.read(leaf)).public_key().public_bytes(
            Encoding.DER, PublicFormat.SubjectPublicKeyInfo)).hexdigest()


def _enrollment_policy():
    """This installation's two fresh-account policies, in the exact form Account reads."""
    files = {}
    for category, source in (
        ("account_security_lock", "account-service/account-security-enrollment-policy/v1"),
        ("platform_access_ban", "logging-admin-service/platform-access-enrollment-policy/v1"),
    ):
        raw = json.dumps({
            "schemaVersion": "account-fresh-enrollment-policy/v1", "category": category, "sourceIdentity": source,
            "publicationId": str(uuid4()), "revision": "1", "policyId": str(uuid4()),
            "policyRule": "CERTIFY_NEW_ACTIVE_ACCOUNT", "closureId": str(uuid4()),
            "closureRule": "EXACT_FRESH_INSERT_ONLY",
        }, sort_keys=True, separators=(",", ":"))
        digest = sha256(raw.encode("ascii")).hexdigest()
        files[f"{digest}.json"] = raw
        files[f"{category}.pin"] = f"sha256:{digest}\n"
    return files


def lifecycle_objects():
    """The signer Secret and the public key list start empty. The tool creates them once and never writes them again."""
    signer = secret_object(layout.SIGNER_SECRET, {})
    keys = config_map("jwt-jwks", {"jwks.json": '{"keys":[]}'})
    for row in (signer, keys):
        del row["immutable"]
    return [signer, keys]


def secret_object(name, data):
    return {
        "apiVersion": "v1", "kind": "Secret", "type": "Opaque", "immutable": True,
        "metadata": {"name": name, "namespace": layout.NAMESPACE},
        "data": {key: base64.b64encode(value if isinstance(value, bytes) else value.encode()).decode("ascii")
                 for key, value in data.items()},
    }


def config_map(name, data):
    return {"apiVersion": "v1", "kind": "ConfigMap", "immutable": True, "data": data,
            "metadata": {"name": name, "namespace": layout.NAMESPACE}}


def secret_references(deployment):
    """Every Secret one Deployment can read, by volume, projected volume, envFrom or env."""
    spec = deployment["spec"]["template"]["spec"]
    found = set()
    for volume in spec.get("volumes", ()):
        if "secret" in volume:
            found.add(volume["secret"]["secretName"])
        found.update(row["secret"]["name"] for row in volume.get("projected", {}).get("sources", ()) if "secret" in row)
    for container in (*spec["containers"], *spec.get("initContainers", ())):
        found.update(row["secretRef"]["name"] for row in container.get("envFrom", ()) if "secretRef" in row)
        found.update(
            row["valueFrom"]["secretKeyRef"]["name"] for row in container.get("env", ())
            if "secretKeyRef" in row.get("valueFrom", {}))
    return found


def require_private_custody(deployments):
    """Refuse a manifest in which any workload can read another workload's Secret."""
    for deployment in deployments:
        name = deployment["metadata"]["name"]
        for secret in secret_references(deployment):
            require(secret in PUBLIC_SECRETS or SECRET_OWNERS.get(secret) == name,
                    f"{name} may not mount the Secret {secret}")
