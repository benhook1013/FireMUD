"""Read exact native Redis owner facts through the installer-held pod forwards."""

import socket
import ssl
from contextlib import contextmanager
from dataclasses import dataclass, field
from hashlib import sha256
from uuid import UUID, uuid4

from kind_coordination_live_readback import LiveRedisState, RetainedAofReceipt, expected_installed_configuration
from kind_coordination_ops_policy import OPS_PRINCIPAL, AclDecision, verify_held_ops_acl
from kind_coordination_tls import OWNER_PRINCIPAL, PRIMARY_HOST, REPLICA_HOST, CoordinationTransport, OwnerProbeInput
from kind_serial_hold import (
    bound_post_open_socket,
    parallel_current_reads,
    post_open_read_deadline,
    post_open_read_seconds,
)

_MAX_REPLY = 64 * 1024


def _require(ok):
    if not ok:
        raise ValueError("Protected fixture Redis native observation unavailable")


def _cap_post_open_socket(connection):
    if post_open_read_deadline() is not None:
        connection.settimeout(post_open_read_seconds(5))


def _read_reply(stream, connection=None):
    remaining = _MAX_REPLY

    def consume(size):
        nonlocal remaining
        _require(0 <= size <= remaining)
        remaining -= size

    def frame(depth):
        if connection is not None:
            _cap_post_open_socket(connection)
        row = stream.readline(remaining + 1)
        consume(len(row))
        _require(2 < len(row) and row.endswith(b"\r\n"))
        kind, value = row[:1], row[1:-2]
        if kind == b"+":
            return value
        if kind == b":":
            return int(value)
        if kind == b"$":
            size = int(value)
            if size == -1:
                return None
            consume(size + 2)
            if connection is not None:
                _cap_post_open_socket(connection)
            data = stream.read(size + 2)
            _require(len(data) == size + 2 and data.endswith(b"\r\n"))
            return data[:-2]
        if kind == b"*":
            count = int(value)
            _require(depth < 3 and 0 <= count <= 64)
            return tuple(frame(depth + 1) for _ in range(count))
        # Neither credentials nor remote error messages belong in diagnostic output.
        raise ValueError("Protected fixture Redis native observation unavailable")

    return frame(0)


def _request_frame(arguments):
    items = [argument.encode("ascii") for argument in arguments]
    return (
        f"*{len(items)}\r\n".encode("ascii")
        + b"".join(f"${len(item)}\r\n".encode("ascii") + item + b"\r\n" for item in items)
    )


def _request(connection, stream, *arguments):
    _cap_post_open_socket(connection)
    connection.sendall(_request_frame(arguments))
    response = _read_reply(stream, connection)
    post_open_read_seconds(5)
    return response


def _read_info(connection, stream):
    response = _request(connection, stream, "INFO", "server", "replication", "persistence")
    _require(type(response) is bytes)
    observed = {}
    for row in response.decode("ascii").splitlines():
        if not row or row.startswith("# "):
            continue
        key, separator, value = row.partition(":")
        _require(bool(key) and separator == ":" and key not in observed)
        observed[key] = value
    return observed


def _read_configuration(connection, stream):
    keys = tuple(key for key, _ in expected_installed_configuration())
    response = _request(connection, stream, "CONFIG", "GET", *keys)
    _require(
        type(response) is tuple and len(response) == 2 * len(keys)
        and all(type(item) is bytes for item in response)
    )
    pairs = tuple(
        (response[index].decode("ascii"), response[index + 1].decode("ascii"))
        for index in range(0, len(response), 2)
    )
    ordered = tuple(sorted(pairs))
    _require(tuple(key for key, _ in ordered) == keys)
    return ordered


@dataclass(frozen=True)
class _HeldOpsReadback:
    connection: object
    stream: object
    run_id: str
    credential_sha256: bytes

    def require_current(self):
        _require(_read_info(self.connection, self.stream)["run_id"] == self.run_id)

    def getuser(self, principal):
        _require(principal == OPS_PRINCIPAL)
        reply = _request(self.connection, self.stream, "ACL", "GETUSER", principal)
        _require(type(reply) is tuple and len(reply) == 12)
        observed = dict(zip(reply[::2], reply[1::2]))
        _require(observed.get(b"passwords") == (self.credential_sha256,))
        return reply

    def dry_run(self, principal, arguments):
        _require(principal == OPS_PRINCIPAL)
        response = _request(self.connection, self.stream, "ACL", "DRYRUN", principal, *arguments)
        _require(type(response) is bytes)
        if response == b"OK":
            return AclDecision.ALLOWED
        prefix = f"User {OPS_PRINCIPAL} has no permissions to ".encode("ascii")
        if response.startswith(prefix + b"run the "):
            return AclDecision.COMMAND_DENIED
        if response.startswith(prefix + b"access "):
            return AclDecision.KEY_DENIED
        raise ValueError("Protected fixture Redis ACL probe did not return a decision")


@dataclass(frozen=True)
class CoordinationNativeProbe:
    """The exact local endpoint tunnels must stay owned by the retained installer."""

    transport: CoordinationTransport
    owner: OwnerProbeInput = field(repr=False)
    primary_forward_port: int
    replica_forward_port: int

    @contextmanager
    def _connected(self, host):
        _require(
            type(self.owner) is OwnerProbeInput and self.transport.owner_probe_key == self.owner.key
            and self.primary_forward_port != self.replica_forward_port and all(
                type(port) is int and 0 < port <= 65535
                for port in (self.primary_forward_port, self.replica_forward_port)
            )
        )
        primary = host == PRIMARY_HOST
        port = self.primary_forward_port if primary else self.replica_forward_port
        password = self.owner.primary_password if primary else self.owner.replica_password
        ca_bytes = self.transport.redis_files["ca.crt"]
        _require(sha256(ca_bytes).hexdigest() == self.transport.ca_sha256)
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        tls.load_verify_locations(cadata=ca_bytes.decode("ascii"))
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=post_open_read_seconds(5)) as raw:
                _cap_post_open_socket(raw)
                with (
                    tls.wrap_socket(raw, server_hostname=host) as connection,
                    bound_post_open_socket(connection),
                    connection.makefile("rb") as stream,
                ):
                    actual = connection.getpeercert(binary_form=True)
                    expected = (self.transport.redis_files if primary else self.transport.replica_files)["tls.crt"]
                    _require(actual == ssl.PEM_cert_to_DER_cert(expected.decode("ascii")))
                    _require(_request(connection, stream, "AUTH", OWNER_PRINCIPAL, password) == b"OK")
                    yield connection, stream, sha256(expected).hexdigest()
        except (OSError, UnicodeError, ValueError, KeyError):
            raise ValueError("Protected fixture Redis native observation unavailable") from None

    def verify_installed_ops_policy(self, retained: RetainedAofReceipt):
        _require(self.transport.installed_issuer_bootstrap and self.owner.ops_password is not None)
        credential = sha256(self.owner.ops_password.encode("ascii")).hexdigest().encode("ascii")
        verified = []
        for host, run_id in ((PRIMARY_HOST, retained.primary_run_id), (REPLICA_HOST, retained.replica_run_id)):
            with self._connected(host) as (connection, stream, _):
                verified.append(verify_held_ops_acl(_HeldOpsReadback(connection, stream, run_id, credential)))
        _require(verified[0] == verified[1])
        return verified[0]

    def verify_installed_initial_account_access(self, retained, tenant_tag, account_id, state_namespace):
        """Observe the precise barrier key's role permissions on the held primary without mutating Redis."""
        _require(self.transport.installed_initial_account_barrier)
        account, namespace = UUID(account_id), UUID(state_namespace)
        _require(account.int and namespace.int and str(account) == account_id and str(namespace) == state_namespace)
        _require(tenant_tag.startswith("g1-") and len(tenant_tag) == 35
                 and all(character in "0123456789abcdef" for character in tenant_tag[3:]))
        key = f"session:game:account-admission:{{{tenant_tag}}}:{account}:{namespace}"
        principal = "gamesession_coord_app"
        allowed = (
            ("TYPE", key), ("PTTL", key), ("HLEN", key), ("HGETALL", key), ("HSET", key, "schema", "probe"),
            ("EVALSHA", "0" * 40, "1", key),
        )
        denied = (
            (principal, ("DEL", key)),
            (principal, ("HSET", key + ":other-purpose", "schema", "probe")),
            ("account_coord_app", ("HGETALL", key)),
        )
        with self._connected(PRIMARY_HOST) as (connection, stream, _):
            _require(_read_info(connection, stream)["run_id"] == retained.primary_run_id)
            # The nine commands only exercise DRYRUN. Read each ordered response on the same
            # authenticated connection between the two exact run-id observations.
            probes = tuple((principal, arguments) for arguments in allowed) + denied
            _cap_post_open_socket(connection)
            connection.sendall(b"".join(
                _request_frame(("ACL", "DRYRUN", role, *arguments)) for role, arguments in probes
            ))
            for _ in allowed:
                _require(_read_reply(stream, connection) == b"OK")
            for role, _ in denied:
                answer = _read_reply(stream, connection)
                _require(type(answer) is bytes and answer.startswith(f"User {role} has no permissions to ".encode()))
            post_open_read_seconds(5)
            _require(_read_info(connection, stream)["run_id"] == retained.primary_run_id)

    def verify_installed_recovery_exclusion(self, retained, region_key):
        """Check the exact authored member ACLs deny reset and restore for every enabled user."""
        _require(self.transport.installed_issuer_bootstrap and isinstance(region_key, str))
        forbidden = (
            ("FLUSHALL",), ("FLUSHDB",), ("SWAPDB", "0", "1"),
            ("REPLICAOF", "NO", "ONE"), ("CONFIG", "SET", "appendonly", "no"),
            ("CONFIG", "RESETSTAT"), ("ACL", "LOAD"), ("ACL", "SETUSER", "fixture-acl-check", "off"),
            ("ACL", "DELUSER", "fixture-acl-check"), ("RESTORE", region_key, "0", "fixture-acl-check"),
        )
        observations = []
        for host, expected_run_id, files in (
            (PRIMARY_HOST, retained.primary_run_id, self.transport.redis_files),
            (REPLICA_HOST, retained.replica_run_id, self.transport.replica_files),
        ):
            authored = tuple(line.split() for line in files["users.acl"].decode("ascii").splitlines())
            _require(all(len(rule) >= 4 and rule[0] == "user" and rule[2] == "reset" for rule in authored))
            identities = {rule[1]: rule[3] for rule in authored}
            _require(len(identities) == len(authored) and identities.get("default") == "off")
            _require(all(mode == ("off" if name == "default" else "on") for name, mode in identities.items()))
            with self._connected(host) as (connection, stream, _):
                before = _read_info(connection, stream)
                _require(
                    before["run_id"] == expected_run_id
                    and before["master_replid"] == retained.replication_id
                )
                users = _request(connection, stream, "ACL", "USERS")
                _require(type(users) is tuple and sorted(users) == sorted(name.encode("ascii") for name in identities))
                for name, expected in sorted(identities.items()):
                    record = _request(connection, stream, "ACL", "GETUSER", name)
                    _require(type(record) is tuple and len(record) == 12)
                    flags = dict(zip(record[::2], record[1::2])).get(b"flags", ())
                    _require(expected.encode("ascii") in flags)
                    if expected == "off":
                        continue
                    for arguments in forbidden:
                        denied = _request(connection, stream, "ACL", "DRYRUN", name, *arguments)
                        _require(type(denied) is bytes and denied.startswith(f"User {name} has no permissions to ".encode("ascii")))
                after = _read_info(connection, stream)
                _require(all(after[field] == before[field] for field in ("run_id", "master_replid", "role")))
            observations.append((host, expected_run_id, tuple(sorted(identities.items()))))
        return tuple(observations)

    def read_installed_region_work_types(self, retained, region_ids, runtime_entity_id):
        """Read the concrete first-region keys on the retained primary, without reading their values."""
        _require(self.transport.installed_issuer_bootstrap and self.owner.ops_password is not None and len(region_ids) == 3)
        _require(all(type(value) is UUID and value.int for value in region_ids))
        _require(type(runtime_entity_id) is int and 0 < runtime_entity_id <= 2**63 - 1)
        tag = "r1-" + "-".join(value.hex for value in region_ids)
        region_prefix = f"tick:{{{tag}}}"
        keys = (
            f"{region_prefix}:meta",
            f"tick-executor-lease:{{{tag}}}",
            f"{region_prefix}:session-binding:{runtime_entity_id}",
        )
        with self._connected(PRIMARY_HOST) as (connection, stream, _):
            before = _read_info(connection, stream)
            _require(before["run_id"] == retained.primary_run_id
                     and before["master_replid"] == retained.replication_id
                     and before["role"] == "master")
            _require(_request(connection, stream, "AUTH", OPS_PRINCIPAL, self.owner.ops_password) == b"OK")
            types = tuple(_request(connection, stream, "TYPE", key) for key in keys)
            _require(all(value in (b"none", b"list", b"hash", b"string", b"set", b"zset", b"stream")
                         for value in types))
            _require(_request(connection, stream, "AUTH", OWNER_PRINCIPAL, self.owner.primary_password) == b"OK")
            after = _read_info(connection, stream)
            _require(all(after[field] == before[field] for field in ("run_id", "master_replid", "role")))
        return tuple((key, value.decode("ascii")) for key, value in zip(keys, types, strict=True))

    def capture_retained_aof(self, dispatch_epoch: UUID, migration_redis_run_id: str) -> RetainedAofReceipt:
        _require(type(dispatch_epoch) is UUID and dispatch_epoch.int != 0)
        key = self.owner.key
        value = uuid4().hex
        with self._connected(REPLICA_HOST) as (connection, stream, _):
            replica = _read_info(connection, stream)
        with self._connected(PRIMARY_HOST) as (connection, stream, _):
            primary = _read_info(connection, stream)
            if primary["run_id"] != migration_redis_run_id:
                raise ValueError("Installed Coordination primary differs from the verified Game Session migration")
            writer = _request(connection, stream, "CLIENT", "ID")
            _require(type(writer) is int and writer > 0)
            _require(_request(connection, stream, "SET", key, value, "NX", "PX", "30000") == b"OK")
            acknowledged = _request(connection, stream, "WAITAOF", "1", "1", "2000")
            _require(acknowledged == (1, 1))
            confirmed = _request(connection, stream, "GET", key)
            _require(confirmed == value.encode("ascii"))
            reader = _request(connection, stream, "CLIENT", "ID")
            current = _read_info(connection, stream)
            _require(
                writer == reader and primary["run_id"] == current["run_id"]
                and primary["master_replid"] == replica["master_replid"] == current["master_replid"]
            )
        return RetainedAofReceipt(
            dispatch_epoch, primary["run_id"], replica["run_id"], primary["master_replid"],
            writer, reader, acknowledged, sha256(value.encode("ascii")).hexdigest(), sha256(confirmed).hexdigest(),
        )

    def read_current(self) -> LiveRedisState:
        def observe(host):
            with self._connected(host) as (connection, stream, cert):
                info = _read_info(connection, stream)
                config = _read_configuration(connection, stream) if self.transport.installed_issuer_bootstrap else ()
                return info, cert, config

        snapshots = parallel_current_reads(
            primary=lambda: observe(PRIMARY_HOST), replica=lambda: observe(REPLICA_HOST),
        )
        primary, primary_cert, primary_config = snapshots["primary"]
        replica, replica_cert, replica_config = snapshots["replica"]
        try:
            connected_replicas = int(primary["connected_slaves"])
            follower = dict(field.split("=", 1) for field in primary["slave0"].split(","))
            _require(connected_replicas == 1 and follower["state"] == "online")
            return LiveRedisState(
                primary["run_id"], replica["run_id"], primary["master_replid"], replica["master_replid"],
                primary["role"], replica["role"], connected_replicas, follower["ip"],
                replica["master_host"], int(replica["master_port"]), replica["master_link_status"],
                primary["aof_enabled"] == "1", replica["aof_enabled"] == "1",
                primary_cert, replica_cert, self.transport.ca_sha256, primary_config, replica_config,
            )
        except (KeyError, ValueError):
            raise ValueError("Protected fixture Redis native replication observation unavailable") from None
