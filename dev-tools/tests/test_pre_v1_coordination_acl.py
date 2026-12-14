import json
import os
import subprocess
import tempfile
import unittest
from itertools import pairwise
from pathlib import Path
from urllib.parse import urlsplit

ROOT = Path(__file__).resolve().parents[2]

# Pinned LOGIN clients: handshake + identity, approved Lua load/call, script
# operations on owned keys, and same-connection AOF acknowledgement.
EXPECTED_COMMANDS = {
    "+hello", "+ping", "+client|setinfo", "+acl|whoami", "+script|load",
    "+evalsha", "+get", "+set", "+pexpiretime", "+pttl", "+type", "+waitaof",
}
EXPECTED_KEYS = {
    "account_coord_app": {
        "~session:auth:token:*",
        "~session:auth:generation:issuer:*",
        "~session:auth:generation:account:*",
        "~session:auth:generation:tenant:*",
        "~session:auth:generation:membership:*",
    },
    "gamesession_coord_app": {"~session:game:initial-context:v1:*"},
}


class PreV1NamedCoordinationAclRenderTest(unittest.TestCase):
    """Check declared rules for two named LOGIN principals in rendered Compose.

    This does not establish effective Redis access policy; it neither checks the
    implicit default principal nor verifies any replica connection or credentials.
    """

    def test_render_declares_exact_rules_and_client_uris_for_two_named_login_principals(self):
        with tempfile.TemporaryDirectory() as directory:
            fixture = Path(directory)
            env = {
                "PATH": os.environ["PATH"],
                "HOME": directory,
                "FIREMUD_PRE_V1_SIGNER_FIXTURES": str(fixture / "signers"),
                "FIREMUD_PRE_V1_NAMESPACE_UID": "fixture-namespace",
                "FIREMUD_PRE_V1_CLUSTER_UID": "fixture-cluster",
                "FIREMUD_PRE_V1_CONFIG_MAP_UID": "fixture-config-map",
                "FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT": str(fixture / "certs"),
                "FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_HOST_PATH": str(fixture / "capability"),
                "FIREMUD_SMOKE_AUTHORED_WORLD_SOURCE_RECEIPT_DIR_HOST_PATH": str(fixture / "receipts"),
            }
            args = ["docker", "compose", "--env-file", str(ROOT / ".env.sample")]
            for overlay in (
                "docker-compose.yml",
                "docker-compose.override.yml",
                "docker-compose.grpc-mtls.override.yml",
                "docker-compose.pre-v1-login.override.yml",
            ):
                args.extend(("-f", str(ROOT / "docker" / overlay)))
            rendered = subprocess.run(
                [*args, "config", "--no-env-resolution", "--format", "json"],
                cwd=ROOT,
                env=env,
                capture_output=True,
                check=False,
                timeout=20,
            )
        self.assertEqual(0, rendered.returncode, "Compose failed to render inert fixture")
        services = json.loads(rendered.stdout)["services"]
        command = services["redis-coord"]["command"]
        boundaries = [i for i, arg in enumerate(command) if arg == "--user"]
        self.assertEqual(2, len(boundaries))
        boundaries.append(len(command))
        users = {}
        for start, end in pairwise(boundaries):
            name, *rules = command[start + 1 : end]
            self.assertNotIn(name, users)
            # The existing opaque fixture credential is not compared or printed.
            self.assertEqual(["reset", "on"], rules[:2])
            self.assertTrue(rules[2].startswith(">"))
            self.assertEqual("resetchannels", rules[3])
            users[name] = rules[4:]
        self.assertEqual(EXPECTED_KEYS.keys(), users.keys())
        for name, keys in EXPECTED_KEYS.items():
            with self.subTest(principal=name):
                expected = keys | EXPECTED_COMMANDS
                self.assertTrue(
                    set(users[name]) == expected and len(users[name]) == len(expected),
                    "Named fixture principal does not match its exact key/command contract",
                )
        for service, variable, principal in (
            ("account-service", "FIREMUD_ACCOUNT_GAMEPLAY_LOGIN_COORDINATION_URI", "account_coord_app"),
            (
                "game-session-service",
                "FIREMUD_GAME_SESSION_INITIAL_GAMEPLAY_LOGIN_PROTECTED_SOURCES_COORDINATION_URI",
                "gamesession_coord_app",
            ),
        ):
            try:
                uri = urlsplit(services[service]["environment"][variable])
                matches = (uri.scheme, uri.port, uri.username, uri.hostname, uri.path) == (
                    "redis", 6379, principal, "redis-coord", "/0",
                )
            except ValueError:
                matches = False
            self.assertTrue(matches, f"{variable} must use its named principal and the local Coordination Redis endpoint")


if __name__ == "__main__":
    unittest.main()
