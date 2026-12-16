import json
import unittest
from pathlib import Path

from kind_application_mapping import map_workloads

INVENTORY = Path(__file__).resolve().parents[2] / "deploy" / "held-login-compose-inventory.json"


class KindApplicationMappingTest(unittest.TestCase):
    def setUp(self):
        self.inventory = json.loads(INVENTORY.read_text())
        self.images = {
            name: f"example.invalid/{name}@sha256:{index:064x}"
            for index, name in enumerate(self.inventory["workloadDeclarations"], start=1)
        }

    def test_authored_workloads_and_mounts_survive_mapping(self):
        plan = map_workloads(self.inventory, self.images)
        self.assertEqual(plan, json.loads(json.dumps(plan)))
        authored = self.inventory["renderedInventory"]["workloads"]
        self.assertEqual(plan["workloads"].keys(), authored.keys())
        self.assertEqual(len(plan["workloads"]), 21)
        self.assertEqual(sum(len(item["mounts"]) for item in plan["workloads"].values()), 49)
        probe = plan["volumes"]["run:signer/redis-owner-process"]
        self.assertEqual(probe["kind"], "ProjectedInput")
        self.assertEqual(probe["readers"], ["game-session-service"])
        self.assertEqual(probe["writers"], [])
        for name, workload in plan["workloads"].items():
            with self.subTest(workload=name):
                self.assertEqual(workload["image"], self.images[name])
                self.assertEqual(workload["kind"], "Pod")
                self.assertEqual(workload["restartPolicy"], "Never")
                self.assertIsNone(workload["controller"])
                self.assertFalse(workload["automountServiceAccountToken"])
                self.assertFalse(workload["dockerAccess"])
                self.assertEqual(workload["environmentKeys"], authored[name]["environmentKeys"])
                self.assertEqual([entry["source"] for entry in workload["envFiles"]], authored[name]["envFiles"])
                mounts = []
                for mount in workload["mounts"]:
                    volume = plan["volumes"][mount["volumeRef"]]
                    mounts.append(
                        [
                            volume["sourceKind"],
                            volume["source"],
                            mount["target"],
                            "ro" if mount["readOnly"] else "rw",
                        ]
                    )
                    self.assertIsNone(volume["backing"])
                    self.assertIn(volume["kind"], {"ProjectedInput", "IsolatedRunStorage"})
                self.assertEqual(mounts, authored[name]["mounts"])

    def test_shared_sources_retain_one_run_storage_reference(self):
        plan = map_workloads(self.inventory, self.images)
        for reference, writer, readers in [
            ("volume:pre-v1-jwt-secret", "pre-v1-jwt-materializer", ["account-service"]),
            (
                "volume:pre-v1-jwks-projection",
                "pre-v1-kube-api",
                ["account-service", "game-session-service"],
            ),
            (
                "run:authored-world-source",
                "game-design-service",
                ["account-service", "entity-management-service", "game-session-service", "world-management-service"],
            ),
        ]:
            with self.subTest(volume=reference):
                volume = plan["volumes"][reference]
                self.assertEqual(volume["kind"], "IsolatedRunStorage")
                self.assertEqual(volume["writers"], [writer])
                self.assertEqual(volume["readers"], readers)
                for name in [writer, *readers]:
                    refs = {mount["volumeRef"] for mount in plan["workloads"][name]["mounts"]}
                    self.assertIn(reference, refs)

    def test_rejects_missing_image_pin(self):
        del self.images["minio-setup"]
        with self.assertRaisesRegex(ValueError, "identical keys"):
            map_workloads(self.inventory, self.images)


if __name__ == "__main__":
    unittest.main()
