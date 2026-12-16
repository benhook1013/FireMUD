#!/usr/bin/env python3
"""Exercise exact retained bytes and the actual staged PLAY workload shapes."""

import json
import runpy
import unittest
from hashlib import sha256
from pathlib import Path

import yaml
from kind_account_api_projection import AccountApiProjectionStage
from kind_application_manifest import RECEIVER_COMMAND, build_kind_manifest
from kind_installed_play_manifest import PreboundClaim, build_installed_play_manifest
from kind_receiver_deployments import ReceiverDeploymentInput
from kind_world_socket_backing import WORLD_SOCKET_DIR, WORLD_SOCKET_PATH, world_socket_backing


class InstalledPlayManifestTest(unittest.TestCase):
    def setUp(self):
        profile = runpy.run_path(str(Path(__file__).with_name("test-kind-application-manifest.py")))
        rendered, mapping, inputs = profile["_profile"]()
        namespace = "dev"
        data = {"postgres", "redis-coord", "redis-cache", "minio", "minio-setup"}
        # Add the native Redis, PostgreSQL and MinIO Services to the fake old stage.
        for item in inputs["resources"]:
            item["metadata"]["namespace"] = namespace
        base = build_kind_manifest(namespace, rendered, mapping, inputs)
        storage = [obj for obj in inputs["resources"] if obj["kind"] == "PersistentVolumeClaim"]
        world_pv, world_claim = world_socket_backing(namespace, "node", enabled=True)
        retained = [world_pv, world_claim]
        for claim in storage:
            name = claim["metadata"]["name"]
            claim["spec"]["volumeName"] = f"dev-{name}"
            volume = json.loads(json.dumps(world_pv))
            volume["metadata"]["name"] = f"dev-{name}"
            volume["spec"]["claimRef"]["name"] = name
            volume["spec"]["local"]["path"] = f"/local/{name}"
            retained.extend([volume, claim])
        data_objects = [obj for obj in base if obj["kind"] == "Pod" and obj["metadata"]["name"] in data]
        for name in sorted(data - {"minio-setup"}):
            data_objects.append(
                {
                    "apiVersion": "v1",
                    "kind": "Service",
                    "metadata": {
                        "name": name,
                        "namespace": namespace,
                    },
                }
            )
        stages = tuple(
            yaml.safe_dump_all(objects, explicit_start=True).encode() for objects in (retained, data_objects)
        )
        claims = {
            claim["metadata"]["name"]: PreboundClaim(
                claim["spec"]["volumeName"], f"pv-{index}", f"claim-{index}", "node-uid"
            )
            for index, claim in enumerate((*storage, world_claim))
        }
        literal_env = [{"name": "FIREMUD_JWT_VERIFIER_CONFIG", "value": "/app/fixture.json"}]
        digest = sha256(json.dumps(literal_env, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
        receivers = {
            name: ReceiverDeploymentInput(profile["IMAGE"], inputs["environment"][name], literal_env, digest)
            for name in ("account-service", "game-session-service")
        }
        world_environment = next(
            obj["stringData"] for obj in inputs["resources"]
            if obj["kind"] == "Secret" and obj["metadata"]["name"] == inputs["environment"]["world-management-service"]
        )
        world_environment["FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED"] = "true"
        self.world_environment = world_environment
        self.arguments = {
            "namespace": namespace,
            "node": "node",
            "node_uid": "node-uid",
            "rendered": rendered,
            "mapping": mapping,
            "inputs": inputs,
            "retained_stages": stages,
            "prebound_claims": claims,
            "receiver_inputs": receivers,
            "account_stage": AccountApiProjectionStage(
                namespace, "account-service", "fixture-account", "test-api", 600, "api-token", "api-trust", "api-trust"
            ),
        }

    def test_stage_order_preserves_retained_and_application_bytes(self):
        manifest = build_installed_play_manifest(**self.arguments)
        order = (manifest.input_stage, *manifest.workload_stages.values())
        raw = manifest.rendered_bytes(order)
        self.assertEqual(raw, b"".join((*self.arguments["retained_stages"], *order)))
        objects = tuple(yaml.safe_load_all(raw))
        workloads = {obj["metadata"]["name"]: obj for obj in objects if obj["kind"] in {"Deployment", "Pod"}}
        self.assertEqual(len(workloads), 21)
        self.assertNotIn("postgres", manifest.workload_stages)
        world = workloads["world-management-service"]["spec"]
        container, = world["containers"]
        self.assertNotIn("command", container)
        self.assertNotIn("args", container)
        self.assertIn(
            {"name": "world-installation-hold", "mountPath": WORLD_SOCKET_DIR, "readOnly": True},
            container["volumeMounts"],
        )
        spring, = container["env"]
        self.assertEqual(spring["name"], "SPRING_APPLICATION_JSON")
        configuration = json.loads(spring["value"])
        self.assertEqual(configuration["spring"]["profiles"]["include"], "run-owned-kind-world-installation")
        self.assertEqual(
            configuration["firemud"]["world"]["kind-installation"],
            {"socket": WORLD_SOCKET_PATH, "late-pin": True},
        )
        account = workloads["account-service"]["spec"]["template"]["spec"]
        self.assertEqual(account["serviceAccountName"], "fixture-account")
        trust = next(volume["configMap"] for volume in account["volumes"] if volume["name"] == "api-trust")
        self.assertIs(trust["optional"], True)
        receiver = workloads["game-session-service"]["spec"]["template"]["spec"]
        self.assertEqual(receiver["containers"][0]["command"], RECEIVER_COMMAND)

    def test_missing_claim_or_unapplied_stage_refuses_manifest(self):
        arguments = dict(self.arguments, prebound_claims={})
        with self.assertRaisesRegex(ValueError, "witness roster"):
            build_installed_play_manifest(**arguments)
        manifest = build_installed_play_manifest(**self.arguments)
        with self.assertRaisesRegex(ValueError, "each assembled input and workload stage"):
            manifest.rendered_bytes((manifest.input_stage,))


    def test_declines_world_late_pin_without_opt_in_or_with_conflicting_environment(self):
        flag = "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED"
        self.world_environment[flag] = "false"
        with self.assertRaisesRegex(ValueError, "explicitly enabled"):
            build_installed_play_manifest(**self.arguments)
        self.world_environment[flag] = "true"
        self.world_environment["SPRING_APPLICATION_JSON"] = "{}"
        with self.assertRaisesRegex(ValueError, "settings collide"):
            build_installed_play_manifest(**self.arguments)


if __name__ == "__main__":
    unittest.main()
