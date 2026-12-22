"""Read exact native Redis owner facts through the installer-held pod forwards."""

import socket
import ssl
from contextlib import contextmanager
from dataclasses import dataclass, field
from hashlib import sha256
from uuid import UUID, uuid4

from kind_coordination_live_readback import LiveRedisState, RetainedAofReceipt
from kind_coordination_tls import OWNER_PRINCIPAL, PRIMARY_HOST, REPLICA_HOST, CoordinationTransport, OwnerProbeInput

_MAX_REPLY = 64 * 1024


def _require(ok):
    if not ok:
        raise ValueError("Protected fixture Redis native observation unavailable")


def _read_reply(stream):
    row = stream.readline(_MAX_REPLY + 1)
    _require(2 < len(row) <= _MAX_REPLY and row.endswith(b"\r\n"))
    kind, value = row[:1], row[1:-2]
    if kind == b"+":
        return value
    if kind == b":":
        return int(value)
    if kind == b"$":
        size = int(value)
        if size == -1:
            return None
        _require(0 <= size <= _MAX_REPLY)
        data = stream.read(size + 2)
        _require(len(data) == size + 2 and data.endswith(b"\r\n"))
        return data[:-2]
    if kind == b"*" and value == b"2":
        rows = [stream.readline(24), stream.readline(24)]
        _require(all(value.startswith(b":") and value.endswith(b"\r\n") for value in rows))
        return tuple(int(value[1:-2]) for value in rows)
    # Neither credentials nor remote error messages belong in diagnostic output.
    raise ValueError("Protected fixture Redis native observation unavailable")


def _request(connection, stream, *arguments):
    items = [argument.encode("ascii") for argument in arguments]
    connection.sendall(
        f"*{len(items)}\r\n".encode("ascii")
        + b"".join(f"${len(item)}\r\n".encode("ascii") + item + b"\r\n" for item in items),
    )
    return _read_reply(stream)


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
            with (
                socket.create_connection(("127.0.0.1", port), timeout=5) as raw,
                tls.wrap_socket(raw, server_hostname=host) as connection,
                connection.makefile("rb") as stream,
            ):
                actual = connection.getpeercert(binary_form=True)
                expected = (self.transport.redis_files if primary else self.transport.replica_files)["tls.crt"]
                _require(actual == ssl.PEM_cert_to_DER_cert(expected.decode("ascii")))
                _require(_request(connection, stream, "AUTH", OWNER_PRINCIPAL, password) == b"OK")
                yield connection, stream, sha256(expected).hexdigest()
        except (OSError, UnicodeError, ValueError, KeyError):
            raise ValueError("Protected fixture Redis native observation unavailable") from None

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
        with self._connected(PRIMARY_HOST) as (connection, stream, primary_cert):
            primary = _read_info(connection, stream)
        with self._connected(REPLICA_HOST) as (connection, stream, replica_cert):
            replica = _read_info(connection, stream)
        try:
            connected_replicas = int(primary["connected_slaves"])
            follower = dict(field.split("=", 1) for field in primary["slave0"].split(","))
            _require(connected_replicas == 1 and follower["state"] == "online")
            return LiveRedisState(
                primary["run_id"], replica["run_id"], primary["master_replid"], replica["master_replid"],
                primary["role"], replica["role"], connected_replicas, follower["ip"],
                replica["master_host"], int(replica["master_port"]), replica["master_link_status"],
                primary["aof_enabled"] == "1", replica["aof_enabled"] == "1",
                primary_cert, replica_cert, self.transport.ca_sha256,
            )
        except (KeyError, ValueError):
            raise ValueError("Protected fixture Redis native replication observation unavailable") from None
