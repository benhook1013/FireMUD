#!/usr/bin/env python3
"""Compare the authored held-LOGIN inventory with a deterministic Compose config render."""

import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
FIXTURE = Path("/run/firemud-inventory-fixture")
KIND_COMPILER = HERE.parent / "hosted" / "account-bootstrap"
sys.path.insert(0, str(KIND_COMPILER))

from kind_application_manifest import _readiness


def isolated_compose_config(home, environ):
    """Mirror only Compose discovery; never copy Docker config or contexts."""
    isolated = home / "docker-config"
    isolated.mkdir()
    config = environ.get("DOCKER_CONFIG")
    source_home = environ.get("HOME")
    source = Path(config) if config else (Path(source_home) / ".docker" if source_home else None)
    if source is None:
        return isolated
    try:
        settings = json.loads((source / "config.json").read_text(encoding="utf-8"))
    except (OSError, ValueError):
        settings = {}
    extra = settings.get("cliPluginsExtraDirs") if isinstance(settings, dict) else None
    directories = [Path(path) for path in extra if isinstance(path, str) and path] if isinstance(extra, list) else []
    for directory in [*directories, source / "cli-plugins"]:
        plugin = directory / "docker-compose"
        # The pinned CLI validates the first candidate, not the first
        # executable candidate. An invalid higher-priority file must not
        # silently fall back to a different Compose binary.
        if plugin.is_file() or (plugin.is_symlink() and plugin.exists()):
            if not plugin.is_file() or not os.access(plugin, os.X_OK):
                raise PermissionError(f"Selected Compose plugin is not executable: {plugin}")
            destination = isolated / "cli-plugins"
            destination.mkdir()
            (destination / "docker-compose").symlink_to(plugin.resolve())
            break
    return isolated


def render(compose_files):
    with tempfile.TemporaryDirectory() as home:
        env = {
            "PATH": os.environ["PATH"],
            "HOME": home,
            "DOCKER_CONFIG": str(isolated_compose_config(Path(home), os.environ)),
            "SMOKE_IMAGE_TAG": "inventory",
            "SMOKE_IMAGE_PULL_POLICY": "never",
            "SMOKE_MINIO_SERVER_IMAGE": "firemud-minio-server-smoke:inventory",
            "SMOKE_MINIO_CLIENT_IMAGE": "firemud-minio-client-smoke:inventory",
            "FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT": str(FIXTURE / "certificates"),
            "FIREMUD_PRE_V1_SIGNER_FIXTURES": str(FIXTURE / "signer"),
            "FIREMUD_PRE_V1_CLUSTER_UID": "inventory-cluster",
            "FIREMUD_PRE_V1_NAMESPACE_UID": "inventory-namespace",
            "FIREMUD_PRE_V1_CONFIG_MAP_UID": "inventory-configmap",
            "FIREMUD_SMOKE_RUN_ID": "inventory",
            "FIREMUD_SMOKE_COMPOSE_PROJECT_NAME": "firemud-inventory",
            "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED": "true",
            "FIREMUD_SMOKE_INITIAL_ADMISSION_CAPABILITY_HOST_PATH": str(FIXTURE / "initial-admission-capability.json"),
            "FIREMUD_SMOKE_AUTHORED_WORLD_SOURCE_RECEIPT_DIR_HOST_PATH": str(FIXTURE / "authored-world-source"),
        }
        command = ["docker", "compose", "--env-file", ".env.sample", "--project-name", "firemud-inventory"]
        for path in compose_files:
            command.extend(["-f", path])
        command.extend(["config", "--no-env-resolution", "--format", "json"])
        return json.loads(subprocess.check_output(command, cwd=ROOT, env=env))


def source_reference(value):
    path = Path(value)
    if path.is_relative_to(ROOT):
        return f"repo:{path.relative_to(ROOT)}"
    if path.is_relative_to(FIXTURE):
        return f"run:{path.relative_to(FIXTURE)}"
    return value


def config_census(config):
    workloads = {}
    for name, service in config["services"].items():
        inputs = {
            "configFields": sorted(service),
            "environmentKeys": sorted(service.get("environment", {})),
            "envFiles": [source_reference(item["path"]) for item in service.get("env_file", [])],
            "mounts": [
                [
                    mount["type"],
                    source_reference(mount["source"]),
                    mount["target"],
                    "ro" if mount.get("read_only") else "rw",
                ]
                for mount in sorted(service.get("volumes", []), key=lambda item: item["target"])
            ],
        }
        if "image" in service:
            inputs["renderedImageSelector"] = service["image"]
        if "build" in service:
            inputs["buildContext"] = source_reference(service["build"]["context"])
            inputs["dockerfile"] = service["build"]["dockerfile"]
        workloads[name] = inputs
    return {
        "resourceKinds": sorted(key for key in config if key != "name" and not key.startswith("x-")),
        "networks": sorted(config.get("networks", {})),
        "volumes": sorted(config.get("volumes", {})),
        "workloads": workloads,
    }


def check_kind_healthchecks(config):
    """Check effective values, which the declaration census does not retain."""
    for name, service in config["services"].items():
        try:
            readiness = _readiness(service.get("healthcheck", {}))
            if name == "game-session-service" and readiness is None:
                raise ValueError("Game Session requires a readiness probe")
        except ValueError as exc:
            raise ValueError(f"{name} normalized healthcheck: {exc}") from exc


class HeldLoginComposeInventoryTest(unittest.TestCase):
    maxDiff = None

    def test_game_session_requires_a_readiness_probe(self):
        with self.assertRaisesRegex(ValueError, "Game Session requires a readiness probe"):
            check_kind_healthchecks({"services": {"game-session-service": {"healthcheck": {"test": ["NONE"]}}}})
        check_kind_healthchecks({
            "services": {
                "game-session-service": {"healthcheck": {"test": ["CMD", "probe"]}},
                "optional-fixture": {"healthcheck": {"test": ["NONE"]}},
            },
        })

    def test_effective_fractional_healthcheck_interval_is_rejected(self):
        config = {
            "services": {
                "game-session-service": {
                    "healthcheck": {"test": ["CMD", "probe"], "interval": "2s"},
                },
            },
        }
        check_kind_healthchecks(config)
        config["services"]["game-session-service"]["healthcheck"]["interval"] = "1500ms"
        with self.assertRaisesRegex(ValueError, "game-session-service normalized healthcheck: .*whole-second"):
            check_kind_healthchecks(config)

    def test_isolation_exposes_only_selected_compose_plugin(self):
        for customized in (False, True):
            with self.subTest(customized=customized), tempfile.TemporaryDirectory() as temporary:
                root = Path(temporary)
                home = root / "home"
                home.mkdir()
                source = root / "configured" if customized else home / ".docker"
                usual = source / "cli-plugins"
                usual.mkdir(parents=True)
                extra = root / "extra"
                extra.mkdir()
                for directory in (usual, extra):
                    plugin = directory / "docker-compose"
                    plugin.write_text("test executable; never invoked")
                    plugin.chmod(0o700)
                (source / "config.json").write_text(json.dumps({
                    "currentContext": "must-not-copy",
                    "cliPluginsExtraDirs": [str(extra)] if customized else [],
                }))
                (source / "unrelated").touch()
                isolated_home = root / "isolated"
                isolated_home.mkdir()
                environ = {"HOME": str(home)}
                if customized:
                    environ["DOCKER_CONFIG"] = str(source)
                config = isolated_compose_config(isolated_home, environ)
                self.assertEqual(sorted(path.name for path in config.iterdir()), ["cli-plugins"])
                self.assertEqual(sorted(path.name for path in (config / "cli-plugins").iterdir()), ["docker-compose"])
                selected = config / "cli-plugins" / "docker-compose"
                self.assertTrue(selected.is_symlink())
                self.assertEqual(selected.resolve(), (extra if customized else usual) / "docker-compose")

    def test_isolation_rejects_unusable_higher_priority_compose_plugin(self):
        with tempfile.TemporaryDirectory() as temporary:
            root = Path(temporary)
            source = root / "configured"
            usual = source / "cli-plugins"
            usual.mkdir(parents=True)
            extra = root / "extra"
            extra.mkdir()
            (source / "config.json").write_text(json.dumps({"cliPluginsExtraDirs": [str(extra)]}))
            for directory, mode in ((extra, 0o600), (usual, 0o700)):
                candidate = directory / "docker-compose"
                candidate.write_text("test candidate; never invoked")
                candidate.chmod(mode)
            isolated_home = root / "isolated"
            isolated_home.mkdir()
            with self.assertRaisesRegex(PermissionError, "Selected Compose plugin is not executable") as denied:
                isolated_compose_config(isolated_home, {"DOCKER_CONFIG": str(source)})
            self.assertIn(str(extra / "docker-compose"), str(denied.exception))
            self.assertFalse((isolated_home / "docker-config" / "cli-plugins").exists())

    def assert_account_keyring_mounts(self, census):
        keyring_mounts = []
        for workload, inputs in census["workloads"].items():
            for kind, source, target, mode in inputs["mounts"]:
                if kind != "bind":
                    continue
                # A broad bind exposes the Account keyring even when the target path
                # does not name it. An updated inventory must not normalize that away.
                self.assertNotIn(source, {"run:.", "run:signer"}, workload)
                if source == "run:signer/keyrings" or source.startswith("run:signer/keyrings/"):
                    keyring_mounts.append((workload, source, target, mode))
        self.assertEqual(
            keyring_mounts,
            [("account-service", "run:signer/keyrings", "/pre-v1-fixtures/keyrings", "ro")],
        )

    def test_authored_inputs_cover_the_normalized_compose_profile(self):
        inventory = json.loads((HERE / "held-login-compose-inventory.json").read_text())
        config = render(inventory["composeFiles"])
        census = config_census(config)
        self.assertEqual(census, inventory["renderedInventory"])
        self.assert_account_keyring_mounts(census)
        check_kind_healthchecks(config)
        self.assertEqual(set(config["services"]), set(inventory["workloadDeclarations"]))
        for declaration in inventory["workloadDeclarations"].values():
            self.assertTrue(declaration["responsibility"])
            self.assertTrue(declaration["sourceEvidence"])
            for path in declaration["sourceEvidence"]:
                self.assertTrue((ROOT / path).exists(), path)


if __name__ == "__main__":
    unittest.main()
