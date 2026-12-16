"""Render the fixed protected Coordination listener from run-owner inputs."""

import re
import subprocess
from dataclasses import dataclass, field
from hashlib import sha256
from pathlib import Path
from tempfile import TemporaryDirectory
from urllib.parse import quote, unquote, urlsplit
from uuid import UUID

REDIS_IMAGE = "redis:8.12.0@sha256:56a1737794e36c3ebe8a4544a8ab421af3ab1a6488fb2238aec228c404933fed"
REDIS_ROOT = Path("/etc/firemud/coordination-redis")
TRUSTSTORE = Path("/etc/firemud/coordination-trust/redis-ca.p12")
ENDPOINT = "redis-coord:6379"
BASE_CONFIG_SHA256 = "1a49d22e5a1e7572e5a06f14c9c73975fe7f1dce258ddaf8a6117ae201c9d9f0"

ACCOUNT_PREFIX = "FIREMUD_ACCOUNT_GAMEPLAY_LOGIN_COORDINATION_"
GAME_SESSION_PREFIX = "FIREMUD_GAME_SESSION_INITIAL_GAMEPLAY_LOGIN_PROTECTED_SOURCES_COORDINATION_"
_CLIENTS = {
    "account_coord_app": ("account-service", ACCOUNT_PREFIX, (
        "~session:auth:token:*",
        "~session:auth:generation:issuer:*",
        "~session:auth:generation:account:*",
        "~session:auth:generation:tenant:*",
        "~session:auth:generation:membership:*",
    )),
    "gamesession_coord_app": ("game-session-service", GAME_SESSION_PREFIX, (
        "~session:game:initial-context:v1:*",
    )),
}
# Same named LOGIN command and key grants as docker-compose.pre-v1-login.override.yml.
_COMMANDS = (
    "+hello", "+ping", "+client|setinfo", "+acl|whoami", "+script|load",
    "+evalsha", "+get", "+set", "+pexpiretime", "+pttl", "+type", "+waitaof",
)
_FILES = ("redis.conf", "ca.crt", "tls.crt", "tls.key")
_SHA256 = re.compile(r"[a-f0-9]{64}\Z")
_IDENTITY = re.compile(r"[a-zA-Z0-9][a-zA-Z0-9_.:-]{0,127}\Z")
_PEM_CERT = re.compile(rb"-----BEGIN CERTIFICATE-----\r?\n[A-Za-z0-9+/=\r\n]+-----END CERTIFICATE-----\r?\n?")


@dataclass(frozen=True)
class RunScope:
    run_id: str
    cluster_uid: UUID
    namespace_uid: UUID
    protected_binding_id: str
    namespace: str = "dev"


@dataclass(frozen=True)
class PinnedInputs:
    """Digests supplied from retained, independent run-owner evidence."""

    scope: RunScope
    root: Path
    sha256_by_name: dict[str, str] = field(repr=False)


@dataclass(frozen=True)
class CoordinationTransport:
    image: str
    command: tuple[str, ...]
    ca_sha256: str
    server_cert_sha256: str
    truststore: Path
    # ACL hashes, Redis server key, and client URIs are private installer inputs.
    redis_files: dict[str, bytes] = field(repr=False)
    client_env: dict[str, dict[str, str]] = field(repr=False)


def _inputs(scope, pins):
    if (
        not isinstance(scope, RunScope)
        or not isinstance(pins, PinnedInputs)
        or scope != pins.scope
        or scope.namespace != "dev"
        or not isinstance(scope.cluster_uid, UUID)
        or not isinstance(scope.namespace_uid, UUID)
        or scope.cluster_uid.int == 0
        or scope.namespace_uid.int == 0
        or scope.cluster_uid == scope.namespace_uid
        or not all(isinstance(value, str) and _IDENTITY.fullmatch(value)
                   for value in (scope.run_id, scope.protected_binding_id))
    ):
        raise ValueError("Coordination input scope differs from the held dev run")
    digests = pins.sha256_by_name
    if (
        not isinstance(digests, dict)
        or digests.keys() != set(_FILES)
        or digests["redis.conf"] != BASE_CONFIG_SHA256
        or any(not isinstance(value, str) or not _SHA256.fullmatch(value) for value in digests.values())
    ):
        raise ValueError("Exact Coordination input digests required")
    root = pins.root
    files = {}
    try:
        if not isinstance(root, Path) or not root.is_absolute() or root.resolve(strict=True) != root:
            raise ValueError
        for name in _FILES:
            path = root / name
            if path.resolve(strict=True) != path or not path.is_file():
                raise ValueError
            data = path.read_bytes()
            if not data or sha256(data).hexdigest() != digests[name]:
                raise ValueError
            files[name] = data
    except (OSError, RuntimeError, ValueError):
        raise ValueError("Coordination input path or content differs from the pinned input") from None
    return files


def _openssl(directory, *arguments):
    try:
        result = subprocess.run(
            ["openssl", *arguments], cwd=directory, stdin=subprocess.DEVNULL,
            capture_output=True, check=True, timeout=10,
        )
    except (OSError, subprocess.SubprocessError):
        raise ValueError("Coordination certificate verification failed") from None
    return result.stdout


def _verify_tls(files):
    if any(not _PEM_CERT.fullmatch(files[name]) for name in ("ca.crt", "tls.crt")):
        raise ValueError("Coordination requires one PEM trust root and one PEM server certificate")
    if files["ca.crt"] == files["tls.crt"]:
        raise ValueError("Coordination trust root and server certificate must be distinct")
    with TemporaryDirectory(prefix="firemud-coordination-cert-") as directory:
        # Verify the exact captured bytes even if an installation input path changes later.
        for name in ("ca.crt", "tls.crt", "tls.key"):
            (Path(directory) / name).write_bytes(files[name])
        verify = ("verify", "-x509_strict", "-check_ss_sig", "-CAfile", "ca.crt",
                  "-no-CApath", "-no-CAstore")
        _openssl(directory, *verify, "ca.crt")
        _openssl(directory, *verify, "-purpose", "sslserver", "-verify_hostname", "redis-coord", "tls.crt")
        san = _openssl(directory, "x509", "-in", "tls.crt", "-noout", "-ext", "subjectAltName")
        if not san or san.splitlines()[-1].strip() != b"DNS:redis-coord":
            raise ValueError("Coordination server certificate must contain only DNS SAN redis-coord")
        constraints = _openssl(directory, "x509", "-in", "ca.crt", "-noout", "-ext", "basicConstraints")
        if not constraints or re.fullmatch(rb"CA:TRUE(?:, pathlen:\d+)?", constraints.splitlines()[-1].strip()) is None:
            raise ValueError("Coordination trust input must be a dedicated CA")
        cert_key = _openssl(directory, "x509", "-in", "tls.crt", "-noout", "-pubkey")
        private_key = _openssl(directory, "pkey", "-in", "tls.key", "-passin", "pass:", "-pubout")
        if cert_key != private_key:
            raise ValueError("Coordination server certificate and private key differ")


def _password(uri, principal):
    try:
        if type(uri) is not str or len(uri) > 4096:
            raise ValueError
        parsed = urlsplit(uri)
        secret = unquote(parsed.password or "", errors="strict")
        if (
            not secret
            or any(ord(char) < 32 or 127 <= ord(char) <= 159 for char in secret)
            or uri != f"rediss://{principal}:{quote(secret, safe='')}@{ENDPOINT}/0"
        ):
            raise ValueError
    except (UnicodeError, ValueError):
        raise ValueError("Exact protected rediss Coordination URI required") from None
    return secret.encode()


def render(scope: RunScope, pins: PinnedInputs, *, client_uris: dict[str, str],
           command_timeout_ms: int, acknowledgement_timeout_ms: int) -> CoordinationTransport:
    """Return private install inputs. The caller retains deployment and evidence custody."""
    files = _inputs(scope, pins)
    if (
        not isinstance(client_uris, dict)
        or client_uris.keys() != _CLIENTS.keys()
        or type(command_timeout_ms) is not int
        or type(acknowledgement_timeout_ms) is not int
        or not 1 <= acknowledgement_timeout_ms < command_timeout_ms <= 60_000
    ):
        raise ValueError("Exact Coordination clients and bounded acknowledgement time required")
    credentials = {principal: _password(uri, principal) for principal, uri in client_uris.items()}
    if len(set(credentials.values())) != len(_CLIENTS):
        raise ValueError("Coordination clients must have distinct credentials")
    _verify_tls(files)

    acl = ["user default reset off"]
    env = {}
    for principal, (service, prefix, keys) in _CLIENTS.items():
        credential_hash = sha256(credentials[principal]).hexdigest()
        acl.append(" ".join(("user", principal, "reset", "on", f"#{credential_hash}",
                             "resetchannels", *keys, *_COMMANDS)))
        env[service] = {
            f"{prefix}URI": client_uris[principal],
            f"{prefix}COMMAND_TIMEOUT_MILLIS": str(command_timeout_ms),
            f"{prefix}REQUIRED_LOCAL_AOF_COUNT": "1",
            f"{prefix}REQUIRED_REPLICA_AOF_COUNT": "1",
            f"{prefix}ACKNOWLEDGEMENT_TIMEOUT_MILLIS": str(acknowledgement_timeout_ms),
        }
    env["game-session-service"].update({
        f"{GAME_SESSION_PREFIX}PROTECTED_BINDING_ID": scope.protected_binding_id,
        f"{GAME_SESSION_PREFIX}PROFILE": "REPLICATED",
    })
    files["users.acl"] = ("\n".join(acl) + "\n").encode()
    files["redis.conf"] = files["redis.conf"].replace(b"appendfsync everysec\n", b"appendfsync always\n") + (
        f"port 0\ntls-port 6379\n"
        f"tls-cert-file {REDIS_ROOT / 'tls.crt'}\ntls-key-file {REDIS_ROOT / 'tls.key'}\n"
        f"tls-ca-cert-file {REDIS_ROOT / 'ca.crt'}\ntls-auth-clients no\ntls-replication yes\n"
        f"tls-protocols \"TLSv1.2 TLSv1.3\"\naclfile {REDIS_ROOT / 'users.acl'}\n"
    ).encode()
    # Lettuce verifies the peer via JSSE. Each Pod must mount a JVM truststore at TRUSTSTORE
    # containing this CA and select it with javax.net.ssl.trustStore and its type/password.
    # Account needs a real AOF replica; these two application ACLs cannot authenticate replication.
    return CoordinationTransport(
        REDIS_IMAGE, ("redis-server", str(REDIS_ROOT / "redis.conf")), pins.sha256_by_name["ca.crt"],
        pins.sha256_by_name["tls.crt"], TRUSTSTORE, files, env,
    )
