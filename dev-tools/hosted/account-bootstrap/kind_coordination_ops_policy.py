"""Verify the exact coord_ops_ro/v2 privileges through a held Redis owner."""

import re
import sys
from dataclasses import dataclass
from enum import Enum
from pathlib import Path
from typing import Protocol

DEV_TOOLS_DIR = Path(__file__).resolve().parents[2]
if str(DEV_TOOLS_DIR) not in sys.path:
    sys.path.insert(0, str(DEV_TOOLS_DIR))

from evidence_digest import canonical_evidence_digest

OPS_PRINCIPAL = "coord_ops_ro"
POLICY_SCHEMA = "coord_ops_ro/v2"

# Each pattern has a positive exact-key probe. No command uses a real fixture key.
_KEY_EXAMPLES = (
    ("~automation:timer:*", "automation:timer:{acl-probe}:probe"),
    ("~remote:*", "remote:{acl-probe}:probe"),
    ("~retry:*", "retry:acl-probe"),
    ("~script-scheduler:*", "script-scheduler:{acl-probe}:probe"),
    ("~session:game:*", "session:game:acl-probe"),
    ("~tick-events-lease:*", "tick-events-lease:{acl-probe}"),
    ("~tick-events-offset:*", "tick-events-offset:{acl-probe}:probe"),
    ("~tick-events:*", "tick-events:{acl-probe}"),
    ("~tick-executor-lease:*", "tick-executor-lease:{acl-probe}"),
    ("~tick:*", "tick:acl-probe"),
    ("~timer:*", "timer:acl-probe"),
)
KEY_PATTERNS = tuple(sorted(pattern for pattern, _ in _KEY_EXAMPLES))

_KEY = "session:game:acl-probe"
_OTHER = "session:game:acl-probe-other"
_SCRIPT_DIGEST = "0" * 40
_NODE_ID = "0" * 40
_ALLOW = (
    ("CLIENT", "ID"),
    ("CLUSTER", "INFO"),
    ("EXISTS", _KEY, _OTHER),
    ("GET", _KEY),
    ("HGET", _KEY, "probe"),
    ("HGETALL", _KEY),
    ("HMGET", _KEY, "probe"),
    ("HSCAN", _KEY, "0"),
    ("MEMORY", "USAGE", _KEY),
    ("MGET", _KEY, _OTHER),
    ("PTTL", _KEY),
    ("SCARD", _KEY),
    ("SLOWLOG", "LEN"),
    ("SMEMBERS", _KEY),
    ("SSCAN", _KEY, "0"),
    ("TTL", _KEY),
    ("TYPE", _KEY),
    ("XLEN", _KEY),
    ("XRANGE", _KEY, "-", "+"),
    ("ZCARD", _KEY),
    ("ZRANGE", _KEY, "0", "1"),
    ("ZRANGEBYSCORE", _KEY, "-inf", "+inf"),
    ("ZSCAN", _KEY, "0"),
)
_DENY = (
    ("CLIENT", "LIST"),
    ("CLUSTER", "ADDSLOTS", "0"),
    ("CLUSTER", "ADDSLOTSRANGE", "0", "1"),
    ("CLUSTER", "BUMPEPOCH"),
    ("CLUSTER", "DELSLOTS", "0"),
    ("CLUSTER", "DELSLOTSRANGE", "0", "1"),
    ("CLUSTER", "FAILOVER"),
    ("CLUSTER", "FLUSHSLOTS"),
    ("CLUSTER", "FORGET", _NODE_ID),
    ("CLUSTER", "MEET", "127.0.0.1", "6379"),
    ("CLUSTER", "NODES"),
    ("CLUSTER", "REPLICATE", _NODE_ID),
    ("CLUSTER", "RESET", "SOFT"),
    ("CLUSTER", "SAVECONFIG"),
    ("CLUSTER", "SET-CONFIG-EPOCH", "1"),
    ("CLUSTER", "SETSLOT", "0", "STABLE"),
    ("CONFIG", "GET", "appendonly"),
    ("CONFIG", "RESETSTAT"),
    ("CONFIG", "REWRITE"),
    ("CONFIG", "SET", "appendonly", "yes"),
    ("DEL", _KEY),
    ("EVAL", "return 1", "0"),
    ("EVALSHA", _SCRIPT_DIGEST, "0"),
    ("EXPIRE", _KEY, "1"),
    ("EXPIREAT", _KEY, "1"),
    ("FLUSHALL",),
    ("FLUSHDB",),
    ("GETSET", _KEY, "probe"),
    ("HSET", _KEY, "probe", "probe"),
    ("INFO",),
    ("LATENCY", "DOCTOR"),
    ("LATENCY", "LATEST"),
    ("MEMORY", "STATS"),
    ("MSET", _KEY, "probe"),
    ("MSETNX", _KEY, "probe"),
    ("PERSIST", _KEY),
    ("PEXPIRE", _KEY, "1"),
    ("PEXPIREAT", _KEY, "1"),
    ("PSETEX", _KEY, "1", "probe"),
    ("REPLICAOF", "NO", "ONE"),
    ("SADD", _KEY, "probe"),
    ("SCAN", "0"),
    ("SCAN", "0", "MATCH", "session:game:*"),
    ("SCRIPT", "DEBUG", "NO"),
    ("SCRIPT", "EXISTS", _SCRIPT_DIGEST),
    ("SCRIPT", "FLUSH"),
    ("SCRIPT", "KILL"),
    ("SCRIPT", "LOAD", "return 1"),
    ("SET", _KEY, "probe"),
    ("SETBIT", _KEY, "0", "1"),
    ("SETEX", _KEY, "1", "probe"),
    ("SETNX", _KEY, "probe"),
    ("SETRANGE", _KEY, "0", "probe"),
    ("SHUTDOWN", "NOSAVE"),
    ("SLAVEOF", "NO", "ONE"),
    ("SLOWLOG", "GET", "1"),
    ("UNLINK", _KEY),
    ("XADD", _KEY, "*", "probe", "probe"),
    ("ZADD", _KEY, "0", "probe"),
)
_EXCLUDED_KEYS = (
    "session:auth:token:acl-probe",
    "session:connect-token:v1:acl-probe",
    "gateway:connect-token:acl-probe",
    "gateway:connect-token:{gateway-connect-token-replay-v1}:jti:acl-probe",
    "automation:queue:acl-probe",
    "automation:quota:acl-probe",
    "automation:tenant-budget:acl-probe",
    "automation:test:acl-probe",
    "automation:readiness:acl-probe",
    "view:room-look:acl-probe",
    "ratelimit:acl-probe",
    "chat:acl-probe",
    "unrelated:acl-probe",
)
_SUBCOMMANDS = frozenset({"CLIENT", "CLUSTER", "CONFIG", "LATENCY", "MEMORY", "SCRIPT", "SLOWLOG"})


def _command(arguments):
    return "|".join(arguments[:2]) if arguments[0] in _SUBCOMMANDS else arguments[0]


ALLOW_COMMANDS = tuple(sorted(map(_command, _ALLOW)))
DENY_COMMANDS = tuple(sorted(set(map(_command, _DENY))))


class AclDecision(Enum):
    ALLOWED = "ALLOWED"
    COMMAND_DENIED = "COMMAND_DENIED"
    KEY_DENIED = "KEY_DENIED"


@dataclass(frozen=True)
class OpsAclProbe:
    arguments: tuple[str, ...]
    expected: AclDecision


PROBE_PLAN = (
    *(OpsAclProbe(args, AclDecision.ALLOWED) for args in _ALLOW),
    *(OpsAclProbe(("GET", key), AclDecision.ALLOWED) for _, key in _KEY_EXAMPLES),
    *(OpsAclProbe(args, AclDecision.COMMAND_DENIED) for args in _DENY),
    *(OpsAclProbe(("GET", key), AclDecision.KEY_DENIED) for key in _EXCLUDED_KEYS),
    OpsAclProbe(("MGET", _KEY, "session:auth:token:acl-probe"), AclDecision.KEY_DENIED),
)


class HeldOpsAclReader(Protocol):
    def require_current(self) -> None: ...

    def getuser(self, principal: str) -> object: ...

    def dry_run(self, principal: str, arguments: tuple[str, ...]) -> AclDecision: ...


def _unavailable():
    # Redis ACL replies can contain credential hashes. Never include any reply in a diagnostic.
    return ValueError("Held Coordination ops ACL does not match coord_ops_ro/v2")


def _require_effective_acl(reply):
    """Match the effective Redis RESP2 ACL GETUSER response in full."""
    if not isinstance(reply, (list, tuple)) or len(reply) != 12:
        raise _unavailable()
    fields = {}
    for name, value in zip(reply[::2], reply[1::2]):
        if type(name) is not bytes or name in fields:
            raise _unavailable()
        fields[name] = value
    if set(fields) != {b"flags", b"passwords", b"commands", b"keys", b"channels", b"selectors"}:
        raise _unavailable()
    flags = fields[b"flags"]
    passwords = fields[b"passwords"]
    commands = fields[b"commands"]
    keys = fields[b"keys"]
    if (
        not isinstance(flags, (list, tuple))
        or tuple(flags) not in ((b"on",), (b"on", b"sanitize-payload"), (b"sanitize-payload", b"on"))
        or not isinstance(passwords, (list, tuple))
        or not passwords
        or any(type(value) is not bytes or not re.fullmatch(rb"[0-9a-f]{64}", value) for value in passwords)
        or type(commands) is not bytes
        or type(keys) is not bytes
        or fields[b"channels"] != b""
        or fields[b"selectors"] not in ([], ())
    ):
        raise _unavailable()
    rules = commands.split()
    allow = [b"+" + command.lower().encode("ascii") for command in ALLOW_COMMANDS]
    if rules[:1] != [b"-@all"] or sorted(rules[1:]) != allow:
        raise _unavailable()
    if sorted(keys.split()) != [pattern.encode("ascii") for pattern in KEY_PATTERNS]:
        raise _unavailable()


def verify_held_ops_acl(reader: HeldOpsAclReader) -> str:
    """Return the policy digest only after exact effective ACL and native DRYRUN readback."""
    reader.require_current()
    _require_effective_acl(reader.getuser(OPS_PRINCIPAL))
    for probe in PROBE_PLAN:
        if reader.dry_run(OPS_PRINCIPAL, probe.arguments) is not probe.expected:
            raise _unavailable()
    _require_effective_acl(reader.getuser(OPS_PRINCIPAL))
    reader.require_current()
    return canonical_evidence_digest({
        "schema": POLICY_SCHEMA,
        "allowCommands": list(ALLOW_COMMANDS),
        "denyCommands": list(DENY_COMMANDS),
        "keyPatterns": list(KEY_PATTERNS),
    })
