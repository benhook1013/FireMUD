import json
import os
import re
import subprocess
import tempfile
import unicodedata
import unittest
from itertools import pairwise
from pathlib import Path
from urllib.parse import unquote, urlsplit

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


def validate_raw_coordination_user_info(authority):
    user_info, separator, _ = authority.rpartition("@")
    if not separator:
        raise ValueError("A named fixture authority needs user info")
    # java.net.URI allows RFC 2396 user-info characters, percent escapes,
    # and non-ASCII characters other than spaces and ISO controls.
    encoded = re.sub(r"%[0-9A-Fa-f]{2}", "", user_info)
    for char in encoded:
        if ord(char) < 128:
            valid = re.fullmatch(r"[A-Za-z0-9_.!~*'();:&=+$,\-]", char)
        else:
            valid = unicodedata.category(char) not in ("Cc", "Zs", "Zl", "Zp")
        if not valid:
            raise ValueError("Invalid raw fixture URI user info")


def decode_coordination_password(encoded_password):
    if encoded_password is None:
        return None
    decoded = unquote(encoded_password, errors="strict")
    # Match Character.isISOControl in both LOGIN configuration validators.
    if any(ord(char) <= 0x1F or 0x7F <= ord(char) <= 0x9F for char in decoded):
        raise ValueError("Decoded fixture password must not contain control characters")
    return decoded


def isolated_compose_config(fixture, environ):
    """Expose only an installed Compose executable, not user config or contexts."""
    isolated = fixture / "docker-config"
    isolated.mkdir()
    config = environ.get("DOCKER_CONFIG")
    home = environ.get("HOME")
    source = Path(config) if config else (Path(home) / ".docker" if home else None)
    if source is not None:
        # Match Docker's configurable search order, but carry over only
        # the selected executable, not any of the source configuration.
        try:
            settings = json.loads((source / "config.json").read_text(encoding="utf-8"))
        except (OSError, ValueError):
            settings = {}
        extra = settings.get("cliPluginsExtraDirs") if isinstance(settings, dict) else None
        directories = [Path(path) for path in extra if isinstance(path, str) and path] if isinstance(extra, list) else []
        directories.append(source / "cli-plugins")
        for directory in directories:
            plugin = directory / "docker-compose"
            if plugin.is_file() and os.access(plugin, os.X_OK):
                destination = isolated / "cli-plugins"
                destination.mkdir()
                (destination / "docker-compose").symlink_to(plugin.resolve())
                break
    return isolated


class PreV1NamedCoordinationAclRenderTest(unittest.TestCase):
    """Check declared rules for two named LOGIN principals in rendered Compose.

    This does not establish effective Redis access policy; it neither checks the
    implicit default principal nor verifies any replica connection or credentials.
    """

    def test_decoded_coordination_password_matches_login_control_character_rule(self):
        self.assertEqual("fixture space%", decode_coordination_password("fixture%20space%25"))
        self.assertIsNone(decode_coordination_password(None))
        for control in ("%09", "%7F", "%C2%85"):
            with self.subTest(control=control), self.assertRaisesRegex(ValueError, "control characters"):
                decode_coordination_password("fixture" + control)

    def test_raw_coordination_user_info_matches_java_uri_grammar(self):
        encoded = "fixture%7Cpunctuation+allowed"
        allowed = urlsplit("redis://fixture:" + encoded + "@redis-coord:6379/0")
        validate_raw_coordination_user_info(allowed.netloc)
        self.assertEqual("fixture|punctuation+allowed", decode_coordination_password(allowed.password))
        with self.assertRaisesRegex(ValueError, "Invalid raw fixture URI user info"):
            validate_raw_coordination_user_info("fixture:fixture|punctuation@redis-coord:6379")

    def test_isolated_config_exposes_only_compose_executable(self):
        for explicit in (False, True):
            with self.subTest(explicit=explicit), tempfile.TemporaryDirectory() as directory:
                fixture = Path(directory)
                home = fixture / "user"
                config = fixture / "custom-config" if explicit else home / ".docker"
                plugin = config / "cli-plugins" / "docker-compose"
                plugin.parent.mkdir(parents=True)
                plugin.write_text("#!/bin/sh\nexit 0\n")
                plugin.chmod(0o700)
                (config / "config.json").write_text("synthetic configuration, must not copy")
                env = {"HOME": str(home)}
                if explicit:
                    env["DOCKER_CONFIG"] = str(config)
                isolated = isolated_compose_config(fixture, env)
                selected = isolated / "cli-plugins" / "docker-compose"
                self.assertEqual(selected.resolve(), plugin.resolve())
                self.assertTrue(os.access(selected, os.X_OK))
                self.assertFalse((isolated / "config.json").exists())

    def test_isolated_config_keeps_compose_from_extra_plugin_directory(self):
        with tempfile.TemporaryDirectory() as directory:
            fixture = Path(directory)
            config = fixture / "source-config"
            config.mkdir()
            local = config / "cli-plugins" / "docker-compose"
            extra = fixture / "extra-plugins" / "docker-compose"
            for plugin in (local, extra):
                plugin.parent.mkdir()
                plugin.write_text("#!/bin/sh\nexit 0\n")
                plugin.chmod(0o700)
            (config / "config.json").write_text(json.dumps({
                "cliPluginsExtraDirs": [str(fixture / "absent"), str(extra.parent)],
                "currentContext": "synthetic-context",
            }))
            isolated = isolated_compose_config(fixture, {"DOCKER_CONFIG": str(config)})
            selected = isolated / "cli-plugins" / "docker-compose"
            self.assertEqual(selected.resolve(), extra.resolve())
            self.assertEqual(["cli-plugins"], [path.name for path in isolated.iterdir()])

    def test_render_declares_exact_rules_and_client_uris_for_two_named_login_principals(self):
        with tempfile.TemporaryDirectory() as directory:
            fixture = Path(directory)
            env = {
                "PATH": os.environ["PATH"],
                "HOME": directory,
                "DOCKER_CONFIG": str(isolated_compose_config(fixture, os.environ)),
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
        signer_gid = "FIREMUD_PRE_V1_SIGNER_READER_GID"
        account_reader_gid = services["account-service"]["environment"][signer_gid]
        self.assertRegex(account_reader_gid, r"^[1-9][0-9]{0,8}$")
        self.assertEqual(
            account_reader_gid, services["pre-v1-jwt-materializer"]["environment"][signer_gid],
            "The synthetic Account and signer materializer must share their reader group",
        )
        command = services["redis-coord"]["command"]
        boundaries = [i for i, arg in enumerate(command) if arg == "--user"]
        self.assertEqual(2, len(boundaries))
        boundaries.append(len(command))
        users = {}
        password_rules = {}
        for start, end in pairwise(boundaries):
            name, *rules = command[start + 1 : end]
            self.assertNotIn(name, users)
            self.assertEqual(["reset", "on"], rules[:2])
            self.assertTrue(rules[2].startswith(">") and len(rules[2]) > 1, "Missing named fixture password rule")
            password_rules[name] = rules[2][1:]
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
            raw_uri = services[service]["environment"][variable]
            self.assertTrue(
                all(ord(char) > 0x20 and ord(char) != 0x7F for char in raw_uri),
                f"{variable} must not contain raw spaces or control characters",
            )
            # urlsplit normalizes case, but both Java clients require exact redis.
            self.assertTrue(raw_uri.startswith("redis://"), f"{variable} must use lowercase redis://")
            self.assertTrue(
                "?" not in raw_uri and "#" not in raw_uri,
                f"{variable} must not have a query or fragment",
            )
            try:
                uri = urlsplit(raw_uri)
                self.assertIsNone(
                    re.search(r"%(?![0-9A-Fa-f]{2})", uri.netloc),
                    f"{variable} must percent-encode literal percent signs in its authority",
                )
                validate_raw_coordination_user_info(uri.netloc)
                matches = (uri.scheme, uri.port, uri.username, uri.hostname, uri.path) == (
                    "redis", 6379, principal, "redis-coord", "/0",
                )
                password_matches = (
                    decode_coordination_password(uri.password) == password_rules[principal]
                )
            except ValueError:
                matches = False
                password_matches = False
            self.assertTrue(matches, f"{variable} must use its named principal and the local Coordination Redis endpoint")
            self.assertTrue(password_matches, f"{variable} must match its named fixture password rule")


if __name__ == "__main__":
    unittest.main()
