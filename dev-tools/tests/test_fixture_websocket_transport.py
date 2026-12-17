"""Inert compose/plan checks and a local, verified fixture-client certificate."""

import hashlib
import json
import os
import shutil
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
        self.check_websocket_client_fixture()

    def test_encrypted_fixture_key_is_not_replaced(self):
        self.check_websocket_client_fixture(check_unusable_key=True)

    def check_websocket_client_fixture(self, *, check_unusable_key=False):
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
            serving = cert_root / "workloads" / "game-session-service"
            subprocess.run(
                [
                    "bash",
                    str(ROOT / "dev-tools" / "certs" / "generate-dev-certs.sh"),
                    "--workload",
                    str(authority / "ca.crt"),
                    str(authority / "ca.key"),
                    str(serving / "client.crt"),
                    str(serving / "client.key"),
                    "dev",
                    "game-session-service",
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

            excluded_settings = (
                {"FIREMUD_SMOKE_CANONICAL_TRANSPORT_FIXTURE_ENABLED": "false"},
                {"FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED": "false"},
                {"FIREMUD_SMOKE_ADMISSION_QUALIFICATION": "held"},
                {"FIREMUD_SMOKE_RUNTIME_DIGESTS": "protected-digest"},
            )
            for settings in excluded_settings:
                result = configure("create-or-verify", **settings)
                self.assertEqual(0, result.returncode, result.stderr)
                self.assertEqual(b"", result.stdout)
                self.assertFalse((cert_root / "websocket-client").exists())
            missing = configure("reuse-only")
            self.assertNotEqual(0, missing.returncode)
            self.assertEqual(b"", missing.stdout)
            self.assertIn(b"Restart requires the matching retained WebSocket fixture client.", missing.stderr)
            self.assertFalse((cert_root / "websocket-client").exists())
            created = configure("create-or-verify")
            self.assertEqual(0, created.returncode, created.stderr)
            cert = cert_root / "websocket-client" / "client.crt"
            der = subprocess.check_output(["openssl", "x509", "-in", str(cert), "-outform", "DER"], timeout=5)
            self.assertEqual(hashlib.sha256(der).hexdigest().encode(), created.stdout)
            reused = configure("reuse-only")
            self.assertEqual(0, reused.returncode, reused.stderr)
            self.assertEqual(created.stdout, reused.stdout)

            key = cert.with_suffix(".key")
            original_files = (cert.read_bytes(), key.read_bytes())
            for settings in excluded_settings:
                with self.subTest(retained_exclusion=settings):
                    result = configure("reuse-only", **settings)
                    self.assertEqual(0, result.returncode, result.stderr)
                    self.assertEqual(b"", result.stdout)
                    self.assertTrue(original_files == (cert.read_bytes(), key.read_bytes()))

            if not check_unusable_key:
                return
            # Only this test's generated key is read and replaced, never a real fixture.
            key = cert.with_suffix(".key")
            encrypted_key = subprocess.check_output(
                ["openssl", "pkey", "-in", str(key), "-aes-256-cbc", "-passout", "pass:synthetic-test"],
                timeout=5,
            )
            key.write_bytes(encrypted_key)
            rejected = configure("reuse-only")
            self.assertNotEqual(0, rejected.returncode)
            self.assertEqual(b"", rejected.stdout)
            self.assertIn(b"fixture client key is unusable", rejected.stderr)
            self.assertNotIn(b"pass phrase", rejected.stderr)
            self.assertEqual(encrypted_key, key.read_bytes())

    def test_compose_projection_is_loopback_only_and_explicit(self):
        with tempfile.TemporaryDirectory() as directory:
            fixture = Path(directory)
            overlays = (
                "docker-compose.yml",
                "docker-compose.override.yml",
                "docker-compose.grpc-mtls.override.yml",
                "docker-compose.pre-v1-login.override.yml",
            )
            env = {
                **os.environ,
                "FIREMUD_PRE_V1_SIGNER_FIXTURES": str(fixture / "signers"),
                "FIREMUD_PRE_V1_NAMESPACE_UID": "fixture-namespace",
                "FIREMUD_PRE_V1_CLUSTER_UID": "fixture-cluster",
                "FIREMUD_PRE_V1_CONFIG_MAP_UID": "fixture-config-map",
                "FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT": str(fixture / "certs"),
                "FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_HOST_PATH": str(fixture / "capability"),
                "FIREMUD_SMOKE_AUTHORED_WORLD_SOURCE_RECEIPT_DIR_HOST_PATH": str(fixture / "receipts"),
            }
            args = ["docker", "compose", "--env-file", str(ROOT / ".env.sample")]
            for overlay in overlays:
                args.extend(("-f", str(ROOT / "docker" / overlay)))
            pin = "FIREMUD_SMOKE_FIXTURE_WEBSOCKET_CERTIFICATE_SHA256"
            env.pop(pin, None)
            synthetic_pin = "ab" * 32
            for pin_env, expected in ((env, ""), (env | {pin: synthetic_pin}, synthetic_pin)):
                with self.subTest(pin_configured=bool(expected)):
                    rendered = subprocess.check_output(
                        [*args, "config", "--no-env-resolution", "--format", "json"],
                        cwd=ROOT,
                        env=pin_env,
                        timeout=20,
                    )
                    session = json.loads(rendered)["services"]["game-session-service"]
                    listener_mappings = [
                        (port.get("host_ip"), port["published"], port["protocol"])
                        for port in session["ports"]
                        if port["target"] == 8444
                    ]
                    self.assertEqual([("127.0.0.1", "18444", "tcp")], listener_mappings)
                    self.assertEqual(expected, session["environment"][pin])


class GateWaiverConfigurationScanTest(unittest.TestCase):
    def test_rejects_waiver_in_shared_and_production_properties(self):
        with tempfile.TemporaryDirectory() as directory:
            repo = Path(directory)
            script = Path("dev-tools/tests/pre-v1-gate-waivers-contract.sh")
            resources = repo / "services/synthetic/src/main/resources"
            for entry in (repo / "k8s", repo / "charts", repo / "dev-tools/release", (repo / script).parent, resources):
                entry.mkdir(parents=True, exist_ok=True)
            shutil.copyfile(ROOT / script, repo / script)
            for name in ("application.properties", "application-prod.properties"):
                with self.subTest(name=name):
                    config = resources / name
                    config.write_text("firemud.pre-v1.gate-waivers.enabled=true\n")
                    result = subprocess.run(["bash", str(repo / script)], check=False, capture_output=True, timeout=5)
                    self.assertEqual(1, result.returncode, result.stderr)
                    self.assertIn(name.encode(), result.stderr)
                    config.unlink()

            config = repo / "k8s/synthetic.yaml"
            config.write_text('FIREMUD_PREV1_GATEWAIVERS_ENABLED: "true"\n')
            result = subprocess.run(["bash", str(repo / script)], check=False, capture_output=True, timeout=5)
            self.assertEqual(1, result.returncode, result.stderr)
            self.assertIn(b"k8s/synthetic.yaml", result.stderr)


if __name__ == "__main__":
    unittest.main()
