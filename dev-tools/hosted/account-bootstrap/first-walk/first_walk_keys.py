"""Keys, certificates and passwords of one installation, and the one workload that may mount each.

Everything is generated once into the owner-only install folder. The two CA keys, the operator key
and the INITIAL attestor key never enter the cluster.
"""

import base64
import datetime
import json
import secrets
from hashlib import sha256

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

# Each TLS leaf: its Secret, the DNS names it proves, the SPIFFE identity and the workload that mounts it.
_LEAVES = {
    **{f"firemud-grpc-{name}": ((layout.service_dns(name), "localhost"), name, name) for name in layout.SERVICES},
    "playable-dev-gateway-internal-ws": (
        (layout.service_dns("spring-cloud-gateway-mtls"),), None, layout.GATEWAY),
    "playable-dev-tcp-proxy-bridge": ((layout.service_dns(layout.TCP_PROXY),), layout.TCP_PROXY, layout.TCP_PROXY),
    "playable-dev-telnet-server": ((layout.service_dns(layout.TCP_PROXY),), None, layout.TCP_PROXY),
    **{f"{name}-tls": ((name, layout.service_dns(name)), None, name) for name in layout.BACKING},
}

# Every Secret and the only workload allowed to mount or reference it.
SECRET_OWNERS = {
    **{secret: owner for secret, (_, _, owner) in _LEAVES.items()},
    **{f"{name}-local-jwt": name for name in layout.SERVICES},
    **{f"{name}-database": name for name in layout.DATABASES},
    **{f"{name}-redis-cache": name for name in (*layout.DATABASES, layout.GATEWAY)},
    "account-signer": layout.ACCOUNT,
    "account-coordination": layout.ACCOUNT,
    "control-ui-keyring": layout.ACCOUNT,
    "account-abuse-hmac": layout.ACCOUNT,
    "game-session-coordination": layout.GAME_SESSION,
}


# Two shared Secrets hold public bytes only: the workload CA and an empty JWKS.
PUBLIC_SECRETS = {"firemud-grpc-tls", "jwt-jwks"}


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
        for name, title in (("workload-ca", "FireMUD playable-dev workloads"), ("operator-ca", "FireMUD playable-dev operator")):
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
        for secret, (names, identity, _) in _LEAVES.items():
            key = _new_key()
            self._write(f"leaf/{secret}/tls.key", _private_pem(key))
            self._write(f"leaf/{secret}/tls.crt", _certificate(
                names[0], key, *authorities["workload-ca"], sans=names, usages=both,
                uri=None if identity is None else layout.workload_uri(identity)).public_bytes(Encoding.PEM))
        self._write("attestor/private.pem", _private_pem(_new_key()))
        self._write("account-signer/private.pem", _private_pem(_new_key()))
        self._write("passwords.json", json.dumps({
            "postgres": secrets.token_hex(32),
            "migration-postgres": secrets.token_hex(32),
            "migration-redis": secrets.token_hex(32),
            "abuse-hmac": secrets.token_hex(32),
            "creator": secrets.token_urlsafe(24) + "aA1!",
            **{f"database/{name}": secrets.token_hex(32) for name in layout.DATABASES},
            **{f"cache/{name}": secrets.token_hex(32) for name in (*layout.DATABASES, layout.GATEWAY)},
            **{f"jwt/{name}": secrets.token_hex(48) for name in layout.SERVICES},
            **{f"coord/{name}": secrets.token_hex(32) for name in (
                "account_coord_app", "gamesession_coord_app", "coord_replica", "coord_ops_ro", OBSERVER)},
            **{f"keyring/{name}": base64.urlsafe_b64encode(secrets.token_bytes(32)).decode().rstrip("=") for name in (
                "encryption", "request-mac")},
        }))
        # Written last: without it this folder never counts as complete.
        self._write("complete", "firemud-playable-dev-keys/v1\n")

    @property
    def complete(self):
        return (self.root / "complete").is_file()

    @property
    def started(self):
        return self.root.exists()

    def password(self, name):
        return json.loads(self.read("passwords.json"))[name]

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
                f"user {name} reset on #{self._hash('cache/' + name)} ~* &* +@all -@admin -@dangerous +info"
                for name in (*layout.DATABASES, layout.GATEWAY)
            ]
        elif member == "redis-coord":
            game_session = login_acl("gamesession_coord_app", self._hash("coord/gamesession_coord_app"))
            users += [
                login_acl("account_coord_app", self._hash("coord/account_coord_app")),
                game_session + " +info" + game_session_selectors(
                    initial_account_barrier=True, original_new_provisional=True, original_new_final=True),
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
        for name in layout.SERVICES:
            rows[f"{name}-local-jwt"] = {"current.key": self.password(f"jwt/{name}")}
        for name, database in layout.DATABASES.items():
            rows[f"{name}-database"] = {
                "FIREMUD_POSTGRES_USERNAME": database, "FIREMUD_POSTGRES_DATABASE": database,
                "FIREMUD_POSTGRES_PASSWORD": self.password(f"database/{name}"),
            }
        for name in (*layout.DATABASES, layout.GATEWAY):
            prefix = "SPRING_DATA_REDIS_" if name == layout.GATEWAY else "FIREMUD_REDIS_"
            rows[f"{name}-redis-cache"] = {prefix + "USERNAME": name, prefix + "PASSWORD": self.password(f"cache/{name}")}
        for secret, user in (("account-coordination", "account_coord_app"),
                             ("game-session-coordination", "gamesession_coord_app")):
            rows[secret] = {"username": user, "password": self.password(f"coord/{user}"), "ca.crt": ca}
        signer = serialization.load_pem_private_key(self.read("account-signer/private.pem"), None).public_key()
        spki = signer.public_bytes(Encoding.DER, PublicFormat.SubjectPublicKeyInfo)
        rows["account-signer"] = {
            "kid": "playable-dev-" + sha256(spki).hexdigest()[:16],
            "private.pem": self.read("account-signer/private.pem"),
            "public.pem": signer.public_bytes(Encoding.PEM, PublicFormat.SubjectPublicKeyInfo),
        }
        rows["control-ui-keyring"] = {name: self._keyring(name) for name in ("encryption", "request-mac")}
        rows["account-abuse-hmac"] = {"key": self.password("abuse-hmac")}
        require(rows.keys() == SECRET_OWNERS.keys(), "Every Secret needs exactly one owning workload")
        return [secret_object(name, data) for name, data in sorted(rows.items())]

    def public_config(self):
        """Public trust only."""
        ca = self.read("workload-ca/ca.crt")
        trust = serialize_java_truststore(
            [PKCS12Certificate(x509.load_pem_x509_certificate(ca), b"playable-dev-workloads")], NoEncryption())
        return [
            secret_object("firemud-grpc-tls", {"ca.crt": ca}),
            secret_object("jwt-jwks", {"jwks.json": '{"keys":[]}'}),
            config_map("playable-dev-operator-ca", {"ca.crt": self.read("operator-ca/ca.crt").decode("ascii")}),
            {**config_map("playable-dev-redis-trust", {}),
             "binaryData": {"truststore.p12": base64.b64encode(trust).decode("ascii")}},
        ]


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
