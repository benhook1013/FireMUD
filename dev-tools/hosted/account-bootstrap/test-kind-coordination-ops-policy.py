"""Focused verification of the held, read-only Coordination ops ACL contract."""

import unittest

from kind_coordination_ops_policy import (
    ALLOW_COMMANDS,
    DENY_COMMANDS,
    KEY_PATTERNS,
    OPS_PRINCIPAL,
    PROBE_PLAN,
    AclDecision,
    verify_held_ops_acl,
)


def effective_acl():
    return [
        b"flags", [b"on", b"sanitize-payload"],
        b"passwords", [b"a" * 64],
        b"commands", ("-@all " + " ".join(f"+{command.lower()}" for command in reversed(ALLOW_COMMANDS))).encode(),
        b"keys", " ".join(reversed(KEY_PATTERNS)).encode(),
        b"channels", b"",
        b"selectors", [],
    ]


class HeldReader:
    def __init__(self):
        self.responses = {probe.arguments: probe.expected for probe in PROBE_PLAN}
        self.acl = effective_acl()
        self.readback = self.acl
        self.events = []
        self.current = True

    def require_current(self):
        self.events.append("current")
        if not self.current:
            raise RuntimeError("owner hold lost")

    def getuser(self, principal):
        self.events.append(("getuser", principal))
        return self.acl if len(self.events) == 2 else self.readback

    def dry_run(self, principal, arguments):
        self.events.append(("dryrun", principal, arguments))
        return self.responses[arguments]


class OpsAclPolicyTest(unittest.TestCase):
    def test_exact_acl_and_all_native_decisions_are_bracketed(self):
        reader = HeldReader()
        digest = verify_held_ops_acl(reader)
        self.assertRegex(digest, r"^sha256:[0-9a-f]{64}$")
        self.assertEqual(reader.events[:2], ["current", ("getuser", OPS_PRINCIPAL)])
        self.assertEqual(reader.events[-2:], [("getuser", OPS_PRINCIPAL), "current"])
        self.assertEqual(reader.events[2:-2], [
            ("dryrun", OPS_PRINCIPAL, probe.arguments) for probe in PROBE_PLAN
        ])
        reader = HeldReader()
        reader.acl[3] = [b"b" * 64]
        self.assertEqual(verify_held_ops_acl(reader), digest)

    def test_scope_and_command_plan_cover_policy(self):
        self.assertEqual(ALLOW_COMMANDS, (
            "CLIENT|ID", "CLUSTER|INFO", "EXISTS", "GET", "HGET", "HGETALL", "HMGET", "HSCAN",
            "MEMORY|USAGE", "MGET", "PTTL", "SCARD", "SLOWLOG|LEN", "SMEMBERS", "SSCAN", "TTL",
            "TYPE", "XLEN", "XRANGE", "ZCARD", "ZRANGE", "ZRANGEBYSCORE", "ZSCAN",
        ))
        self.assertEqual(KEY_PATTERNS, (
            "~automation:timer:*", "~remote:*", "~retry:*", "~script-scheduler:*", "~session:game:*",
            "~tick-events-lease:*", "~tick-events-offset:*", "~tick-events:*", "~tick-executor-lease:*",
            "~tick:*", "~timer:*",
        ))
        allowed = {
            probe.arguments[1] for probe in PROBE_PLAN
            if probe.arguments[0] == "GET" and probe.expected is AclDecision.ALLOWED
        }
        self.assertTrue(all(any(key.startswith(pattern[1:-1]) for key in allowed) for pattern in KEY_PATTERNS))
        self.assertTrue({
            "SCAN", "DEL", "SET", "PEXPIRE", "EVAL", "EVALSHA", "SCRIPT|LOAD", "FLUSHALL", "FLUSHDB", "SCRIPT|FLUSH",
            "CONFIG|GET", "CLIENT|LIST", "SLOWLOG|GET", "INFO", "MEMORY|STATS", "LATENCY|LATEST", "LATENCY|DOCTOR",
            "CLUSTER|NODES", "REPLICAOF", "SLAVEOF", "CLUSTER|SETSLOT", "SHUTDOWN",
        } <= set(DENY_COMMANDS))
        denied = {
            probe.arguments[1] for probe in PROBE_PLAN
            if probe.arguments[0] == "GET" and probe.expected is AclDecision.KEY_DENIED
        }
        self.assertTrue(all(any(key.startswith(prefix) for key in denied) for prefix in (
            "session:auth:", "session:connect-token:", "gateway:connect-token:", "automation:queue:",
            "automation:quota:", "automation:tenant-budget:", "automation:test:", "automation:readiness:",
            "view:", "ratelimit:", "chat:", "unrelated:",
        )))

    def test_malformed_or_broadened_effective_acl_fails(self):
        updates = (
            (1, [b"on", b"nopass"]),
            (3, []),
            (3, [b"secret unexpectedly returned"]),
            (5, b"+@all"),
            (5, effective_acl()[5] + b" +@read"),
            (5, effective_acl()[5] + b" +client|list"),
            (7, b"~*"),
            (7, effective_acl()[7] + b" ~session:auth:*"),
            (9, b"&*"),
            (11, [[b"commands", b"+@all"]]),
        )
        for update, (index, value) in enumerate(updates):
            with self.subTest(field=index, update=update):
                reader = HeldReader()
                reader.acl[index] = value
                with self.assertRaisesRegex(ValueError, "^Held Coordination ops ACL does not match coord_ops_ro/v2$"):
                    verify_held_ops_acl(reader)
                self.assertEqual(reader.events, ["current", ("getuser", OPS_PRINCIPAL)])
        for response in (None, b"ACL unavailable", effective_acl()[:-2], [b"flags", []] * 6):
            reader = HeldReader()
            reader.acl = response
            with self.assertRaises(ValueError):
                verify_held_ops_acl(reader)

    def test_ambiguous_or_unexpected_dry_run_uses_no_digest(self):
        for command, unexpected in (
            (("CLIENT", "ID"), AclDecision.COMMAND_DENIED),
            (("SCAN", "0"), AclDecision.ALLOWED),
            (("GET", "session:auth:token:acl-probe"), AclDecision.COMMAND_DENIED),
            (("CLUSTER", "INFO"), b"OK"),
            (("SHUTDOWN", "NOSAVE"), None),
        ):
            with self.subTest(command=command):
                reader = HeldReader()
                reader.responses[command] = unexpected
                with self.assertRaises(ValueError):
                    verify_held_ops_acl(reader)

    def test_changed_effective_acl_or_lost_exclusion_fails(self):
        reader = HeldReader()
        reader.readback = effective_acl()
        reader.readback[7] = b"~*"
        with self.assertRaises(ValueError):
            verify_held_ops_acl(reader)

        reader = HeldReader()
        observe = reader.dry_run

        def lose_hold(principal, command):
            reader.current = False
            return observe(principal, command)

        reader.dry_run = lose_hold
        with self.assertRaisesRegex(RuntimeError, "owner hold lost"):
            verify_held_ops_acl(reader)


if __name__ == "__main__":
    unittest.main()
