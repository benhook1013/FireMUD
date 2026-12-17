#!/usr/bin/env python3
"""Compare the authored held-LOGIN inventory with a deterministic Compose config render."""

import json
import os
import subprocess
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent.parent
FIXTURE = Path("/run/firemud-inventory-fixture")


def render(compose_files):
    with tempfile.TemporaryDirectory() as home:
        env = {
            "PATH": os.environ["PATH"],
            "HOME": home,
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


class HeldLoginComposeInventoryTest(unittest.TestCase):
    maxDiff = None

    def test_authored_inputs_cover_the_normalized_compose_profile(self):
        inventory = json.loads((HERE / "held-login-compose-inventory.json").read_text())
        config = render(inventory["composeFiles"])
        self.assertEqual(config_census(config), inventory["renderedInventory"])
        self.assertEqual(set(config["services"]), set(inventory["workloadDeclarations"]))
        for declaration in inventory["workloadDeclarations"].values():
            self.assertTrue(declaration["responsibility"])
            self.assertTrue(declaration["sourceEvidence"])
            for path in declaration["sourceEvidence"]:
                self.assertTrue((ROOT / path).exists(), path)


if __name__ == "__main__":
    unittest.main()
