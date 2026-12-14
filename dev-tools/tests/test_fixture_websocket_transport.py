"""Inert compose/plan checks and a local, verified fixture-client certificate."""

import hashlib
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "dev-tools" / "smoke"))

from smoke_common import canonical_fixture_play_steps


class FixtureWebSocketTransportTest(unittest.TestCase):
    def test_only_look_uses_the_configured_budget(self):
        arguments = ("fixture-user", "fixture-secret", "1", "OK WORLDS", "OK LOGIN", "OK PLAY", "OK LOOK")
        default = canonical_fixture_play_steps(*arguments)
        configured = canonical_fixture_play_steps(*arguments, look_timeout=60)
        self.assertEqual(default[:-1], configured[:-1])
        self.assertEqual(("LOOK", 30), default[-1][2:])
        self.assertEqual(("LOOK", 60), configured[-1][2:])

    def test_certificate_is_local_verified_and_never_inherited_in_excluded_modes(self):
        with tempfile.TemporaryDirectory() as directory:
            claim = Path(directory)
            cert_root = claim / "fixture.grpc-mtls"
            authority = cert_root / "authority"
            authority.mkdir(parents=True)
            subprocess.run(
                [
                    "openssl",
                    "req",
                    "-new",
                    "-x509",
                    "-newkey",
                    "rsa:2048",
                    "-noenc",
                    "-days",
                    "1",
                    "-subj",
                    "/CN=isolated-fixture-test-ca",
                    "-keyout",
                    str(authority / "ca.key"),
                    "-out",
                    str(authority / "ca.crt"),
                ],
                check=True,
                capture_output=True,
                timeout=20,
            )
            env = {
                **os.environ,
                "FIREMUD_SMOKE_OWNERSHIP_DIR_RESOLVED": str(claim),
                "FIREMUD_SMOKE_PROJECT_KEY": "fixture",
                "FIREMUD_SMOKE_FIXTURE_WEBSOCKET_CERTIFICATE_SHA256": "stale",
                "FIREMUD_SMOKE_ADMISSION_QUALIFICATION": "baseline",
                "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED": "true",
                "FIREMUD_SMOKE_CANONICAL_TRANSPORT_FIXTURE_ENABLED": "true",
                "FIREMUD_SMOKE_RUNTIME_DIGESTS": "",
            }
            helper = ROOT / "dev-tools" / "smoke" / "pre-v1-signer-fixtures.sh"

            def configure(mode, **overrides):
                return subprocess.run(
                    [
                        "bash",
                        "-euo",
                        "pipefail",
                        "-c",
                        (
                            'source "$1"; configure_run_owned_websocket_client "$2" "$3"; '
                            'bash -c \'printf "%s" "${FIREMUD_SMOKE_FIXTURE_WEBSOCKET_CERTIFICATE_SHA256:-}"\''
                        ),
                        "fixture-test",
                        str(helper),
                        str(cert_root),
                        mode,
                    ],
                    check=False,
                    env=env | overrides,
                    capture_output=True,
                    timeout=20,
                )

            for settings in (
                {"FIREMUD_SMOKE_CANONICAL_TRANSPORT_FIXTURE_ENABLED": "false"},
                {"FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED": "false"},
                {"FIREMUD_SMOKE_ADMISSION_QUALIFICATION": "held"},
                {"FIREMUD_SMOKE_RUNTIME_DIGESTS": "protected-digest"},
            ):
                result = configure("create-or-verify", **settings)
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual(b"", result.stdout)
                self.assertFalse((cert_root / "websocket-client").exists())
            self.assertNotEqual(0, configure("reuse-only").returncode)
            created = configure("create-or-verify")
            self.assertEqual(0, created.returncode, created.stderr)
            cert = cert_root / "websocket-client" / "client.crt"
            der = subprocess.check_output(["openssl", "x509", "-in", str(cert), "-outform", "DER"], timeout=5)
            self.assertEqual(hashlib.sha256(der).hexdigest().encode(), created.stdout)
            reused = configure("reuse-only")
            self.assertEqual(0, reused.returncode, reused.stderr)
            self.assertEqual(created.stdout, reused.stdout)

    def test_compose_projection_is_loopback_only_and_explicit(self):
        source = (ROOT / "docker" / "docker-compose.pre-v1-login.override.yml").read_text()
        stanza = source.split("\n  game-session-service:\n", 1)[1].split("\n  tcp-proxy-service:", 1)[0]
        self.assertIn('      - "127.0.0.1:18444:8444"\n', stanza)
        self.assertNotIn('      - "18444:8444"\n', stanza)
        pin = "FIREMUD_SMOKE_FIXTURE_WEBSOCKET_CERTIFICATE_SHA256"
        self.assertIn(f'      {pin}: "${{{pin}:-}}"\n', stanza)


if __name__ == "__main__":
    unittest.main()
