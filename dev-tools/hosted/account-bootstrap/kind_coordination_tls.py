"""Render the fixed protected Coordination primary and replica from run-owner inputs."""

import re
import subprocess
from base64 import b64encode
from dataclasses import dataclass, field
from hashlib import sha256
from pathlib import Path
from tempfile import TemporaryDirectory
from urllib.parse import quote, unquote, urlsplit
from uuid import UUID

from kind_coordination_ops_policy import ALLOW_COMMANDS, KEY_PATTERNS, OPS_PRINCIPAL
from kind_installed_issuer_layout import installed_issuer_partition_key

REDIS_IMAGE = "redis:8.12.0@sha256:56a1737794e36c3ebe8a4544a8ab421af3ab1a6488fb2238aec228c404933fed"
REDIS_ROOT = Path("/etc/firemud/coordination-redis")
PRIMARY_HOST = "redis-coord"
REPLICA_HOST = "redis-coord-replica"
# The finite migration driver and the runtime fixture must use the same
# protected Redis process, including its TLS port and server incarnation.
REDIS_PORT = 6380
REDIS_MAXMEMORY = 512 * 1024 * 1024  # Half of what each container may use. Full means refused, never evicted.
ENDPOINT = f"{PRIMARY_HOST}:{REDIS_PORT}"
REPLICA_PRINCIPAL = "coord_replica"
OWNER_PRINCIPAL = "coord_fixture_owner"
MIGRATION_OBSERVER = "coord_migration_observer"
_INITIAL_ACCOUNT_BARRIER_PREFIX = "session:game:account-admission:"
_HEX = "[0-9a-f]"
_UUID_GLOB = "-".join(_HEX * group for group in (8, 4, 4, 4, 12))
_TENANT_TAG_GLOB = f"{{g1-{_HEX * 32}}}"
_INITIAL_ACCOUNT_BARRIER_GLOB = f"{_INITIAL_ACCOUNT_BARRIER_PREFIX}{_TENANT_TAG_GLOB}:{_UUID_GLOB}:{_UUID_GLOB}"
_ORIGINAL_NEW_STRING_KEYS = (
    f"~session:game:{_TENANT_TAG_GLOB}:{_UUID_GLOB}:{_UUID_GLOB}",
    f"~session:game:index:character:{_TENANT_TAG_GLOB}:{_UUID_GLOB}:{_UUID_GLOB}",
)
_ORIGINAL_NEW_TENANT_SET_KEYS = (
    f"~session:game:index:account-tenant:{_TENANT_TAG_GLOB}:{_UUID_GLOB}",
    f"~session:game:index:tenant:{_TENANT_TAG_GLOB}",
)
_ORIGINAL_NEW_ACCOUNT_MEMBER_KEY = f"~session:game:index:account:{_UUID_GLOB}"
_RETIRED_ACCOUNT_MEMBERS = f"~session:game:index:account:retired:{{{_ORIGINAL_NEW_ACCOUNT_MEMBER_KEY[1:]}}}"
_REGION_TAG_GLOB = "{r1-" + "-".join((_HEX * 32,) * 3) + "}"
_REGION_LEASE_KEY = f"~tick-executor-lease:{_REGION_TAG_GLOB}"
_RETIRED_REGION_BINDINGS = f"~tick:{_REGION_TAG_GLOB}:retired-session-bindings"
_REGION_META_KEY = f"~tick:{_REGION_TAG_GLOB}:meta"
_REGION_PENDING_MOVEMENT_KEY = f"~tick:{_REGION_TAG_GLOB}:pending-movement"
_REGION_BINDING_KEYS = tuple(
    f"~tick:{_REGION_TAG_GLOB}:session-binding:[1-9]" + "[0-9]" * digits
    for digits in range(19)
)
_ISSUER_ADMISSION_KEY = f"~session:game:issuer-admission:{_TENANT_TAG_GLOB}:firemud-account-service:{_UUID_GLOB}:{_UUID_GLOB}"
_CAPACITY_EXECUTION_KEY = f"~session:game:capacity-execution:{_TENANT_TAG_GLOB}:{_UUID_GLOB}"
_CAPACITY_ORIGIN_KEY = f"~session:game:capacity-origin:{_TENANT_TAG_GLOB}:{_UUID_GLOB}"
_OWNER_READ_COMMANDS = "+hello +ping +client|setinfo +client|id +info"
_MIGRATION_READ_COMMANDS = "+hello +ping +info +config|get +client|setinfo +client|list +select +quit +scan +acl|users +dbsize"
BASE_CONFIG_SHA256 = "1a49d22e5a1e7572e5a06f14c9c73975fe7f1dce258ddaf8a6117ae201c9d9f0"

ACCOUNT_PREFIX = "FIREMUD_ACCOUNT_GAMEPLAY_LOGIN_COORDINATION_"
GAME_SESSION_PREFIX = "FIREMUD_GAME_SESSION_INITIAL_GAMEPLAY_LOGIN_PROTECTED_SOURCES_COORDINATION_"
_LOGIN_CONTEXT_KEYS = "~session:game:initial-context:v1:*"
_CLIENTS = {
    "account_coord_app": ("account-service", ACCOUNT_PREFIX, (
        "~session:auth:token:*",
        "~session:auth:generation:issuer:*",
        "~session:auth:generation:account:*",
        "~session:auth:generation:tenant:*",
        "~session:auth:generation:membership:*",
    )),
    "gamesession_coord_app": ("game-session-service", GAME_SESSION_PREFIX, (_LOGIN_CONTEXT_KEYS,)),
}
# Same named LOGIN command and key grants as docker-compose.pre-v1-login.override.yml.
_COMMANDS = (
    "+hello", "+ping", "+client|setinfo", "+acl|whoami", "+script|load",
    "+evalsha", "+get", "+set", "+pexpiretime", "+pttl", "+type", "+waitaof",
)
_FILES = ("redis.conf", "ca.crt", "tls.crt", "tls.key", "replica.crt", "replica.key")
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
class ReplicaInput:
    scope: RunScope
    primary_endpoint: str
    replica_host: str
    password: str = field(repr=False)


@dataclass(frozen=True)
class OwnerProbeInput:
    scope: RunScope
    primary_password: str = field(repr=False)
    replica_password: str = field(repr=False)
    ops_password: str | None = field(default=None, repr=False)

    @property
    def key(self):
        return f"firemud:fixture:coordination:owner-proof:{self.scope.namespace_uid}"


@dataclass(frozen=True)
class CoordinationTransport:
    image: str
    command: tuple[str, ...]
    ca_sha256: str
    server_cert_sha256: str
    replica_cert_sha256: str
    # ACL hashes, Redis server key, and client URIs are private installer inputs.
    redis_files: dict[str, bytes] = field(repr=False)
    replica_files: dict[str, bytes] = field(repr=False)
    client_env: dict[str, dict[str, str]] = field(repr=False)
    owner_probe_key: str | None = None
    installed_issuer_bootstrap: bool = False
    installed_initial_account_barrier: bool = False
    installed_original_new_provisional: bool = False
    installed_original_new_final: bool = False



def receiver_coordination_prefix(workload):
    if workload == "account-service":
        return ACCOUNT_PREFIX
    if workload == "game-session-service":
        return GAME_SESSION_PREFIX
    raise ValueError("Coordination credentials require an exact protected receiver")


def receiver_coordination_reference(workload):
    """The only Secret environment reference permitted for each protected receiver."""
    return {
        "name": receiver_coordination_prefix(workload) + "URI",
        "valueFrom": {"secretKeyRef": {"name": f"play-coordination-{workload}", "key": "uri"}},
    }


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
    identities = (("tls", PRIMARY_HOST), ("replica", REPLICA_HOST))
    certificates = [files[name] for name in ("ca.crt", "tls.crt", "replica.crt")]
    if any(not _PEM_CERT.fullmatch(data) for data in certificates) or len(set(certificates)) != 3:
        raise ValueError("Coordination requires distinct PEM root, primary and replica certificates")
    with TemporaryDirectory(prefix="firemud-coordination-cert-") as directory:
        # Verify the exact captured bytes even if an installation input path changes later.
        for name in ("ca.crt", "tls.crt", "tls.key", "replica.crt", "replica.key"):
            (Path(directory) / name).write_bytes(files[name])
        verify = ("verify", "-x509_strict", "-check_ss_sig", "-CAfile", "ca.crt",
                  "-no-CApath", "-no-CAstore")
        _openssl(directory, *verify, "ca.crt")
        constraints = _openssl(directory, "x509", "-in", "ca.crt", "-noout", "-ext", "basicConstraints")
        if not constraints or re.fullmatch(rb"CA:TRUE(?:, pathlen:\d+)?", constraints.splitlines()[-1].strip()) is None:
            raise ValueError("Coordination trust input must be a dedicated CA")
        public_keys = {_openssl(directory, "x509", "-in", "ca.crt", "-noout", "-pubkey")}
        for stem, host in identities:
            cert = f"{stem}.crt"
            _openssl(directory, *verify, "-purpose", "sslserver", "-verify_hostname", host, cert)
            san = _openssl(directory, "x509", "-in", cert, "-noout", "-ext", "subjectAltName")
            if not san or san.splitlines()[-1].strip() != f"DNS:{host}".encode("ascii"):
                raise ValueError("Coordination certificate must contain only its exact node DNS SAN")
            cert_key = _openssl(directory, "x509", "-in", cert, "-noout", "-pubkey")
            private_key = _openssl(directory, "pkey", "-in", f"{stem}.key", "-passin", "pass:", "-pubout")
            if cert_key != private_key or cert_key in public_keys:
                raise ValueError("Coordination certificate requires its own matching private key")
            public_keys.add(cert_key)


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


def _encode_installed_ca(pem: bytes) -> str:
    encoded = b64encode(pem)
    # Match the receiving InstalledPlayCoordinationTls input bound.
    if len(encoded) > 16_384:
        raise ValueError("Coordination CA exceeds the installed TLS input size limit")
    return encoded.decode("ascii")


def game_session_selectors(*, initial_account_barrier, original_new_provisional, original_new_final,
                           admission_ended=False, movement=False):
    """Game Session's issuer, barrier and admission key grants, beside its LOGIN keys."""
    issuer_key = installed_issuer_partition_key()
    # A separate selector keeps issuer hash operations off the LOGIN keys.
    # Only partition zero is declared, with no key wildcard.
    selectors = f" (~{issuer_key} +evalsha +type +pttl +hlen +hgetall +hset)"
    if initial_account_barrier:
        # The new tenant, account and state IDs are selected by real
        # owners after Redis startup. The service only receives barrier
        # hash operations for that key family in its dedicated Redis.
        selectors += f" (~{_INITIAL_ACCOUNT_BARRIER_GLOB} +evalsha +type +pttl +hlen +hgetall +hset)"
    string_keys = " ".join(_ORIGINAL_NEW_STRING_KEYS)
    tenant_set_keys = " ".join(_ORIGINAL_NEW_TENANT_SET_KEYS)
    if original_new_provisional:
        # The local issuer projection reads the target fields inside its mutation script.
        selectors += f" (~{issuer_key} +hget)"
        # EVALSHA must cover all four candidate keys in one selector.
        # Script subcommands and physical reads stay scoped to their key types.
        selectors += (
            f" ({string_keys} {tenant_set_keys} +evalsha)"
            f" ({string_keys} +type +pttl +get +set)"
            f" ({tenant_set_keys} +type +pttl +sismember +sadd)"
            f" ({_ORIGINAL_NEW_ACCOUNT_MEMBER_KEY} {_RETIRED_ACCOUNT_MEMBERS} +evalsha +type +pttl +sismember)"
            f" ({_ORIGINAL_NEW_ACCOUNT_MEMBER_KEY} +sadd)"
        )
    if original_new_final:
        # Outer EVALSHA must authorize all keys in one selector. Scope each
        # Lua read or write to the corresponding key family.
        region_bindings = " ".join(_REGION_BINDING_KEYS)
        account_barrier = f"~{_INITIAL_ACCOUNT_BARRIER_GLOB}"
        selectors += (
            f" ({_REGION_LEASE_KEY} {_REGION_META_KEY} {region_bindings} {_RETIRED_REGION_BINDINGS} +evalsha +time)"
            f" ({_RETIRED_REGION_BINDINGS} +type +pttl +sismember)"
            f" ({_REGION_LEASE_KEY} +type +pttl +get +set +pexpire)"
            f" ({_REGION_META_KEY} +type +pttl +hget +hset)"
            f" ({region_bindings} +type +pttl +hlen +hget +hset)"
            f" ({string_keys} {tenant_set_keys} {account_barrier} {_ISSUER_ADMISSION_KEY}"
            f" {_CAPACITY_EXECUTION_KEY} {_CAPACITY_ORIGIN_KEY} +evalsha)"
            f" ({account_barrier} +hlen +hget)"
            f" ({_ISSUER_ADMISSION_KEY} +type +pttl +hlen +hget +hgetall +hset)"
            f" ({_CAPACITY_EXECUTION_KEY} {_CAPACITY_ORIGIN_KEY} +type +pttl +hlen +hget +hgetall +hset)"
        )
    if admission_ended:
        # Ending an admitted session or an expired attempt removes its indexes, region binding
        # and issuer fields. The session key itself is only replaced by a closed marker. A LOGIN
        # that Account finished for good loses its closed context.
        selectors += (
            f" ({_ORIGINAL_NEW_STRING_KEYS[1]} {' '.join(_REGION_BINDING_KEYS)} +del)"
            f" ({tenant_set_keys} {_ORIGINAL_NEW_ACCOUNT_MEMBER_KEY} +srem)"
            f" ({_RETIRED_ACCOUNT_MEMBERS} {_RETIRED_REGION_BINDINGS} +sadd)"
            f" (~{issuer_key} +hdel)"
            f" ({_LOGIN_CONTEXT_KEYS} +del)"
            f" ({string_keys} {tenant_set_keys} {_CAPACITY_EXECUTION_KEY} +evalsha_ro)"
        )
    if movement:
        # One move is staged, marked applied and cleared beside the region it belongs to.
        selectors += (
            f" ({_REGION_LEASE_KEY} {_REGION_META_KEY} {_REGION_PENDING_MOVEMENT_KEY} +evalsha)"
            f" ({_REGION_PENDING_MOVEMENT_KEY} +type +pttl +hlen +hget +hset +del)"
            f" ({_REGION_META_KEY} +hdel)"
        )
    return selectors


def login_acl(principal, credential_hash):
    """The LOGIN grants of one Coordination client, without any selector."""
    _, _, keys = _CLIENTS[principal]
    return " ".join(("user", principal, "reset", "on", f"#{credential_hash}", "resetchannels", *keys, *_COMMANDS))


def ops_acl(credential_hash):
    return " ".join((
        "user", OPS_PRINCIPAL, "reset", "on", f"#{credential_hash}", "resetchannels",
        *KEY_PATTERNS, *("+" + command.lower() for command in ALLOW_COMMANDS),
    ))


def replica_acl_user(credential_hash):
    return f"user {REPLICA_PRINCIPAL} reset on #{credential_hash} resetchannels +ping +replconf +psync"


def migration_observer_acl(credential_hash):
    return f"user {MIGRATION_OBSERVER} reset on #{credential_hash} resetchannels {_MIGRATION_READ_COMMANDS}"


def server_config(base, *, protected_mode):
    """The TLS-only, synchronous-AOF configuration of either Coordination member."""
    return base.replace(b"appendfsync everysec\n", b"appendfsync always\n") + (
        f"port 0\ntls-port {REDIS_PORT}\n{'protected-mode yes' + chr(10) if protected_mode else ''}"
        f"tls-cert-file {REDIS_ROOT / 'tls.crt'}\ntls-key-file {REDIS_ROOT / 'tls.key'}\n"
        f"tls-ca-cert-file {REDIS_ROOT / 'ca.crt'}\ntls-auth-clients no\ntls-replication yes\n"
        f"tls-protocols \"TLSv1.2 TLSv1.3\"\naclfile {REDIS_ROOT / 'users.acl'}\n"
        f"maxmemory {REDIS_MAXMEMORY}\nmaxmemory-policy noeviction\n"
    ).encode()


def replica_config(common, password):
    return common + (
        f"bind 127.0.0.1\nreplicaof {PRIMARY_HOST} {REDIS_PORT}\nreplica-read-only yes\n"
        f"tls-expected-peer-name {PRIMARY_HOST}\nmasteruser {REPLICA_PRINCIPAL}\n"
        f"masterauth {password}\n"
    ).encode("ascii")


def render(scope: RunScope, pins: PinnedInputs, *, replica: ReplicaInput, client_uris: dict[str, str],
           command_timeout_ms: int, acknowledgement_timeout_ms: int,
           owner_probe: OwnerProbeInput | None = None,
           migration_observer_password: str | None = None,
           installed_issuer_bootstrap: bool = False,
           installed_initial_account_barrier: bool = False,
           installed_actor_assignment: bool = False,
           installed_original_new_provisional: bool = False,
           installed_original_new_final: bool = False) -> CoordinationTransport:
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
    if (
        not isinstance(replica, ReplicaInput)
        or replica.scope != scope
        or replica.primary_endpoint != ENDPOINT
        or replica.replica_host != REPLICA_HOST
        or not isinstance(replica.password, str)
        or not _SHA256.fullmatch(replica.password)
        or replica.password.encode("ascii") in credentials.values()
    ):
        raise ValueError("Exact Coordination replica topology and independent credential required")
    if owner_probe is not None and (
        type(owner_probe) is not OwnerProbeInput
        or owner_probe.scope != scope
        or not all(
            type(password) is str and _SHA256.fullmatch(password)
            for password in (owner_probe.primary_password, owner_probe.replica_password)
        )
        or len({*credentials.values(), replica.password.encode(), owner_probe.primary_password.encode(),
                owner_probe.replica_password.encode()}) != 5
    ):
        raise ValueError("Coordination owner observer requires independent scoped credentials")
    if installed_issuer_bootstrap and (
        owner_probe is None
        or type(owner_probe.ops_password) is not str
        or not _SHA256.fullmatch(owner_probe.ops_password)
        or owner_probe.ops_password.encode("ascii") in {
            *credentials.values(), replica.password.encode("ascii"),
            owner_probe.primary_password.encode("ascii"), owner_probe.replica_password.encode("ascii"),
        }
    ):
        raise ValueError("Installed issuer bootstrap requires a separate fixture ops profile")
    if installed_initial_account_barrier and (
        scope.namespace != "dev" or not installed_issuer_bootstrap
        or not re.fullmatch(r"firemud-play-[0-9a-f]{8}", scope.run_id)
    ):
        raise ValueError("INITIAL Account bootstrapping requires the installed protected fixture ops profile")
    if installed_original_new_provisional and (
        not installed_initial_account_barrier or not installed_actor_assignment
    ):
        raise ValueError("Installed Original NEW provisional requires INITIAL Account, issuer and actor owners")
    if type(installed_original_new_final) is not bool or (
        installed_original_new_final and installed_original_new_provisional is not True
    ):
        raise ValueError("Installed final admission requires the installed Original NEW provisional owner")
    encoded_ca = _encode_installed_ca(files["ca.crt"])
    _verify_tls(files)

    acl = ["user default reset off"]
    env = {}
    for principal, (service, prefix, _) in _CLIENTS.items():
        acl.append(login_acl(principal, sha256(credentials[principal]).hexdigest()))
        if installed_issuer_bootstrap and service == "game-session-service":
            acl[-1] += game_session_selectors(
                initial_account_barrier=installed_initial_account_barrier,
                original_new_provisional=installed_original_new_provisional,
                original_new_final=installed_original_new_final,
            )
        env[service] = {
            f"{prefix}URI": client_uris[principal],
            f"{prefix}COMMAND_TIMEOUT_MILLIS": str(command_timeout_ms),
            f"{prefix}REQUIRED_LOCAL_AOF_COUNT": "1",
            f"{prefix}REQUIRED_REPLICA_AOF_COUNT": "1",
            f"{prefix}ACKNOWLEDGEMENT_TIMEOUT_MILLIS": str(acknowledgement_timeout_ms),
            f"{prefix}INSTALLED_CA_PEM_BASE64": encoded_ca,
            f"{prefix}INSTALLED_CA_SHA256": pins.sha256_by_name["ca.crt"],
        }
    env["game-session-service"].update({
        f"{GAME_SESSION_PREFIX}PROTECTED_BINDING_ID": scope.protected_binding_id,
        f"{GAME_SESSION_PREFIX}PROFILE": "REPLICATED",
    })
    replica_credential = sha256(replica.password.encode("ascii")).hexdigest()
    acl.append(replica_acl_user(replica_credential))
    replica_acl = ["user default reset off"]
    if owner_probe is not None:
        primary_digest = sha256(owner_probe.primary_password.encode("ascii")).hexdigest()
        replica_digest = sha256(owner_probe.replica_password.encode("ascii")).hexdigest()
        owner_commands = _OWNER_READ_COMMANDS
        if installed_issuer_bootstrap:
            owner_commands += " +acl|getuser +acl|dryrun +config|get"
        if installed_original_new_final:
            owner_commands += " +acl|users"
        acl.append(
            f"user {OWNER_PRINCIPAL} reset on #{primary_digest} resetchannels "
            f"~{owner_probe.key} {owner_commands} +get +set +waitaof"
        )
        replica_acl.append(f"user {OWNER_PRINCIPAL} reset on #{replica_digest} resetchannels {owner_commands}")
    if installed_issuer_bootstrap:
        ops_digest = sha256(owner_probe.ops_password.encode("ascii")).hexdigest()
        acl.append(ops_acl(ops_digest))
        replica_acl.append(ops_acl(ops_digest))
    if migration_observer_password is not None:
        used = {*credentials.values(), replica.password.encode("ascii")}
        if owner_probe is not None:
            used.update((owner_probe.primary_password.encode("ascii"), owner_probe.replica_password.encode("ascii")))
        if installed_issuer_bootstrap:
            used.add(owner_probe.ops_password.encode("ascii"))
        if (not isinstance(migration_observer_password, str)
                or not _SHA256.fullmatch(migration_observer_password)
                or migration_observer_password.encode("ascii") in used):
            raise ValueError("Migration requires a separate read-only Coordination credential")
        observer_digest = sha256(migration_observer_password.encode("ascii")).hexdigest()
        acl.append(migration_observer_acl(observer_digest))
    common_config = server_config(files["redis.conf"], protected_mode=installed_issuer_bootstrap)
    primary_files = {
        "ca.crt": files["ca.crt"], "tls.crt": files["tls.crt"], "tls.key": files["tls.key"],
        "redis.conf": common_config, "users.acl": ("\n".join(acl) + "\n").encode(),
    }
    replica_files = {
        "ca.crt": files["ca.crt"], "tls.crt": files["replica.crt"], "tls.key": files["replica.key"],
        "redis.conf": replica_config(common_config, replica.password), "users.acl": ("\n".join(replica_acl) + "\n").encode(),
    }
    return CoordinationTransport(
        REDIS_IMAGE, ("redis-server", str(REDIS_ROOT / "redis.conf")), pins.sha256_by_name["ca.crt"],
        pins.sha256_by_name["tls.crt"], pins.sha256_by_name["replica.crt"],
        primary_files, replica_files, env, None if owner_probe is None else owner_probe.key, installed_issuer_bootstrap,
        installed_initial_account_barrier, installed_original_new_provisional, installed_original_new_final,
    )
