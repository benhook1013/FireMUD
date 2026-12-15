import base64
import hashlib
import json
import unittest
from pathlib import Path

from kind_application_inputs import resolve_kind_inputs
from kind_application_mapping import map_workloads

INVENTORY = Path(__file__).resolve().parents[2] / "deploy" / "held-login-compose-inventory.json"
NAMESPACE = "kind-held-login"


def resource(kind, name, **fields):
    return {"apiVersion": "v1", "kind": kind, "metadata": {"name": name, "namespace": NAMESPACE}, **fields}


def claim(name, **fields):
    return resource(
        "PersistentVolumeClaim",
        name,
        spec={
            "storageClassName": "disposable-local",
            "accessModes": ["ReadWriteOnce"],
            "resources": {"requests": {"storage": "1Gi"}},
            **fields,
        },
    )


class KindApplicationInputsTest(unittest.TestCase):
    def setUp(self):
        inventory = json.loads(INVENTORY.read_text())
        self.mapping = map_workloads(
            inventory, {name: f"example.invalid/{name}@sha256:{'a' * 64}" for name in inventory["workloadDeclarations"]}
        )
        self.rendered = {
            "services": {
                name: {"environment": dict.fromkeys(workload["environmentKeys"], "fixture-value")}
                for name, workload in self.mapping["workloads"].items()
            }
        }
        self.rendered["services"]["account-service"]["environment"]["FROM_ENV_FILE"] = "fixture-\N{SNOWMAN}\n"
        self.resources = []
        self.bindings = {}
        for index, (ref, volume) in enumerate(self.mapping["volumes"].items()):
            name = f"fixture-{index}"
            if volume["kind"] == "ProjectedInput":
                self.resources.append(resource("ConfigMap", name, immutable=True, data={"fixture": "inert"}))
                self.bindings[ref] = {"configMap": {"name": name}}
            else:
                self.resources.append(claim(name))
                self.bindings[ref] = {"persistentVolumeClaim": {"claimName": name}}

    def resolve(self):
        return resolve_kind_inputs(NAMESPACE, self.rendered, self.mapping, self.bindings, resources=self.resources)

    def test_covers_authored_profile_and_preserves_extra_effective_environment(self):
        inputs = self.resolve()
        self.assertEqual(inputs["environment"].keys(), self.mapping["workloads"].keys())
        self.assertEqual(inputs["podVolumes"].keys(), self.mapping["workloads"].keys())
        for name, workload in self.mapping["workloads"].items():
            self.assertEqual(
                {entry["name"] for entry in inputs["podVolumes"][name]},
                {
                    "input-" + hashlib.sha256(mount["volumeRef"].encode()).hexdigest()[:20]
                    for mount in workload["mounts"]
                },
            )
            secret_name = inputs["environment"][name]
            expected = self.rendered["services"][name]["environment"]
            if expected:
                secret = next(item for item in inputs["resources"] if item["metadata"]["name"] == secret_name)
                self.assertTrue(secret["immutable"])
                self.assertEqual(
                    {key: base64.b64decode(value).decode() for key, value in secret["data"].items()}, expected
                )
            else:
                self.assertIsNone(secret_name)

    def test_cover_requires_both_exact_services_and_declared_environment(self):
        account = self.rendered["services"].pop("account-service")
        with self.assertRaisesRegex(ValueError, "identical keys"):
            self.resolve()
        self.rendered["services"]["account-service"] = account
        del account["environment"][self.mapping["workloads"]["account-service"]["environmentKeys"][0]]
        with self.assertRaisesRegex(ValueError, "Missing normalized environment"):
            self.resolve()

    def test_invalid_environment_reports_workload_without_value(self):
        self.rendered["services"]["account-service"]["environment"]["UNRESOLVED"] = "inert-token\0"
        with self.assertRaises(ValueError) as error:
            self.resolve()
        self.assertIn("account-service", str(error.exception))
        self.assertNotIn("inert-token", str(error.exception))

    def test_unresolved_or_unsupported_volume_refuses(self):
        ref = "run:authored-world-source"
        del self.bindings[ref]
        with self.assertRaisesRegex(ValueError, "cover every mapped reference"):
            self.resolve()
        for source in ({"hostPath": {"path": "/mnt/host"}}, {"emptyDir": {}}, {"secret": [], "emptyDir": {}}):
            with self.subTest(source=source):
                self.bindings[ref] = source
                with self.assertRaises(ValueError):
                    self.resolve()

    def test_shared_local_backing_has_intact_access_and_is_distinct(self):
        source = self.bindings["run:authored-world-source"]["persistentVolumeClaim"]
        backing_name = source["claimName"]
        backing = next(item for item in self.resources if item["metadata"]["name"] == backing_name)
        backing["spec"]["volumeName"] = "fixture-local-volume"
        self.resolve()
        backing["spec"]["accessModes"] = ["ReadWriteOncePod"]
        with self.assertRaisesRegex(ValueError, "access modes"):
            self.resolve()
        backing["spec"]["accessModes"] = ["ReadWriteOnce"]
        other = claim("alternate-claim", volumeName="fixture-local-volume")
        self.resources.append(other)
        self.bindings["volume:pre-v1-jwt-secret"] = {"persistentVolumeClaim": {"claimName": "alternate-claim"}}
        with self.assertRaisesRegex(ValueError, "distinct backing"):
            self.resolve()

    def test_single_writer_empty_dir_and_verified_immutable_projection(self):
        self.bindings["volume:minio-data"] = {"emptyDir": {}}
        secret = resource("Secret", "fixture-projected", immutable=True, stringData={"token": "inert"})
        self.resources.append(secret)
        ref = "run:initial-admission-capability.json"
        selected = {"key": "token", "path": "capability.json"}
        projection = {"name": "fixture-projected", "items": [selected]}
        self.bindings[ref] = {"projected": {"sources": [{"secret": projection}], "defaultMode": 0o440}}
        self.resolve()
        selected["key"] = "missing"
        with self.assertRaisesRegex(ValueError, "existing immutable data key"):
            self.resolve()
        selected["key"] = "token"
        with self.assertRaisesRegex(ValueError, "Only named"):
            self.bindings[ref]["projected"]["sources"].append({"serviceAccountToken": {"path": "token"}})
            self.resolve()

    def test_projected_resources_require_immutability_and_exact_namespace(self):
        config = next(item for item in self.resources if item["kind"] == "ConfigMap")
        config["immutable"] = False
        with self.assertRaisesRegex(ValueError, "must be immutable"):
            self.resolve()
        config["immutable"] = True
        config["metadata"]["namespace"] = "somewhere-else"
        with self.assertRaisesRegex(ValueError, "exact local namespace"):
            self.resolve()


if __name__ == "__main__":
    unittest.main()
