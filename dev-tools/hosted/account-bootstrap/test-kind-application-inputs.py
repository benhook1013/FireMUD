import base64
import hashlib
import json
import unittest
from pathlib import Path

from kind_application_custody import verify_immutable_projected_inputs
from kind_application_inputs import decode_interpolated_compose_json, resolve_kind_inputs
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

    def test_empty_configmap_payload_maps_use_api_readback_shape(self):
        configmap = next(item for item in self.resources if item["kind"] == "ConfigMap")
        configmap["binaryData"] = {}
        pinned = next(
            item for item in self.resolve()["resources"] if item["metadata"] == configmap["metadata"]
        )
        self.assertEqual(pinned["data"], {"fixture": "inert"})
        self.assertNotIn("binaryData", pinned)
        self.assertEqual(configmap["binaryData"], {})

    def test_configmap_binary_data_canonicalizes_for_api_readback(self):
        provided = resource("ConfigMap", "binary-fixture", immutable=True, binaryData={"fixture": "Zh=="})
        self.resources.append(provided)
        pinned = next(item for item in self.resolve()["resources"] if item["metadata"] == provided["metadata"])
        self.assertEqual(pinned["binaryData"], {"fixture": "Zg=="})
        self.assertNotIn("data", pinned)
        self.assertEqual(provided["binaryData"], {"fixture": "Zh=="})
        live = {**pinned, "metadata": {**pinned["metadata"], "uid": "configmap-uid"}}
        identity = ("ConfigMap", "binary-fixture")
        self.assertEqual(
            verify_immutable_projected_inputs({identity: {"binaryData": pinned["binaryData"]}}, [live], NAMESPACE),
            {identity: "configmap-uid"},
        )

    def test_supplied_projected_payload_limit_counts_both_fields_in_raw_bytes(self):
        half = 512 * 1024
        text = "é" * (half // 2)
        binary = b"x" * half
        for kind, text_field, binary_field in (
            ("ConfigMap", "data", "binaryData"),
            ("Secret", "stringData", "data"),
        ):
            with self.subTest(kind=kind):
                provided = resource(kind, "payload-limit", immutable=True)
                provided[text_field] = {"text": text}
                provided[binary_field] = {"bytes": base64.b64encode(binary).decode("ascii")}
                self.resources.append(provided)
                self.resolve()
                provided[binary_field]["bytes"] = base64.b64encode(binary + b"!").decode("ascii")
                with self.assertRaises(ValueError) as raised:
                    self.resolve()
                self.assertEqual(str(raised.exception), f"{kind} payload-limit payload exceeds 1 MiB")
                self.resources.pop()

    def test_generated_environment_payload_limit_counts_utf8_bytes(self):
        values = self.rendered["services"]["account-service"]["environment"]
        for key in values:
            values[key] = ""
        for number in range(16):
            values[f"BYTE_BUDGET_{number}"] = "é" * (32 * 1024)
        self.resolve()
        values["OTHER_FIELD"] = "!"
        with self.assertRaises(ValueError) as raised:
            self.resolve()
        self.assertEqual(
            str(raised.exception), "Generated environment Secret for account-service payload exceeds 1 MiB"
        )

    def test_environment_entry_limit_counts_utf8_name_and_terminator(self):
        values = self.rendered["services"]["account-service"]["environment"]
        key = "BUDGET"
        values[key] = "é" * ((128 * 1024 - len(key) - 2) // 2)
        self.resolve()
        values[key] += "x"
        with self.assertRaisesRegex(ValueError, "entry for account-service exceeds 128 KiB"):
            self.resolve()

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

    def test_generated_environment_requires_valid_secret_data_keys(self):
        values = self.rendered["services"]["account-service"]["environment"]
        values["APP_MODE"] = "ordinary"
        self.resolve()
        for key in (".", "..", "..flag"):
            with self.subTest(key=key):
                values[key] = "ordinary"
                with self.assertRaisesRegex(ValueError, "Invalid normalized environment for account-service"):
                    self.resolve()
                del values[key]

    def test_storage_quantity_decimal_and_binary_suffixes(self):
        request = next(item for item in self.resources if item["kind"] == "PersistentVolumeClaim")
        storage = request["spec"]["resources"]["requests"]
        self.bindings["volume:minio-data"] = {"emptyDir": {}}
        empty_dir = self.bindings["volume:minio-data"]["emptyDir"]
        for value in (1, 9223372036854775807, "1n", "1k", "1Ki", "1Gi", "1.5Gi", "7.5Ei", "9E", "0.001u", "1e6", "1e9", "1E+0006", "1e-3", "1.0e-9", "9223372036854775807e0"):
            with self.subTest(value=value):
                storage["storage"] = value
                empty_dir["sizeLimit"] = value
                self.resolve()
        for invalid in (
            9223372036854775808, "9223372036854775808", "9223372036854775807.1",
            "8Ei", "9.3E", "0.1n", "0.000001u", "0.0000000001",
            "1K", "1e9223372036854775808", "1E-9223372036854775809",
            "1e4294967297", "1E-4294967295", "1e2147483647", "1e-2147483648",
            "1.1e-9", "1e19", "9.3e18", "9223372036854775807.01e0",
        ):
            with self.subTest(invalid=invalid):
                empty_dir["sizeLimit"] = "1Ki"
                storage["storage"] = invalid
                with self.assertRaisesRegex(ValueError, "positive storage request"):
                    self.resolve()
                storage["storage"] = "1Ki"
                empty_dir["sizeLimit"] = invalid
                with self.assertRaisesRegex(ValueError, "Invalid emptyDir size limit"):
                    self.resolve()

    def test_compose_config_json_is_decoded_once_before_capturing_effective_environment(self):
        source = self.rendered["services"]["account-service"]["environment"]
        source["APP_MODE"] = "ordinary$$segment$$$$end"
        self.rendered = decode_interpolated_compose_json(json.dumps(self.rendered))
        decoded = self.rendered["services"]["account-service"]["environment"]["APP_MODE"]
        self.assertEqual(decoded, "ordinary$segment$$end")
        result = self.resolve()
        secret = next(
            item for item in result["resources"] if item["metadata"]["name"] == result["environment"]["account-service"]
        )
        self.assertEqual(base64.b64decode(secret["data"]["APP_MODE"]).decode(), decoded)
        with self.assertRaisesRegex(ValueError, "dollar-escaped"):
            decode_interpolated_compose_json(json.dumps(self.rendered))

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

    def test_projected_secret_is_canonicalized_for_api_readback(self):
        secret = resource("Secret", "fixture-projected", immutable=True, stringData={"token": "inert"})
        self.resources.append(secret)
        self.bindings["run:initial-admission-capability.json"] = {"secret": {"secretName": "fixture-projected"}}
        resolved = self.resolve()
        installed = next(item for item in resolved["resources"] if item["metadata"]["name"] == "fixture-projected")
        self.assertEqual(
            installed,
            resource("Secret", "fixture-projected", immutable=True, type="Opaque", data={"token": "aW5lcnQ="}),
        )
        self.assertEqual(secret["stringData"], {"token": "inert"})
        self.assertNotIn("type", secret)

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

    def test_selected_path_utf8_limits_apply_to_all_supported_input_shapes(self):
        config = resource("ConfigMap", "fixture-length", immutable=True, data={"fixture": "inert"})
        secret = resource("Secret", "fixture-length", immutable=True, stringData={"fixture": "inert"})
        self.resources.extend([config, secret])
        ref = "run:initial-admission-capability.json"
        selected = {"key": "fixture", "path": "tls/client.crt"}
        name_and_items = {"name": "fixture-length", "items": [selected]}
        for binding in (
            {"configMap": name_and_items},
            {"secret": {"secretName": "fixture-length", "items": [selected]}},
            {"projected": {"sources": [{"configMap": name_and_items}]}},
            {"projected": {"sources": [{"secret": name_and_items}]}},
        ):
            with self.subTest(binding=next(iter(binding))):
                self.bindings[ref] = binding
                # The longest fixture path must leave room for the kubelet's
                # absolute AtomicWriter directory. Count UTF-8 bytes, not characters.
                for valid in ("tls/client.crt", "é" * 127 + "x", "p/" * 1791 + "ok", "p/" * 1791 + "é"):
                    selected["path"] = valid
                    self.resolve()
                for invalid in ("x" * 256, "é" * 128, "p/" * 1791 + "éx", "p/" * 2047 + "ok"):
                    selected["path"] = invalid
                    with self.assertRaisesRegex(ValueError, "confined relative file path"):
                        self.resolve()

    def test_projected_file_conflicts_are_component_based(self):
        ref = "run:initial-admission-capability.json"
        fixture = resource("Secret", "fixture-paths", immutable=True, stringData={
            "first": "inert", "second": "inert", "third": "inert",
        })
        self.resources.append(fixture)
        items = [
            {"key": "first", "path": "a"},
            {"key": "second", "path": "a-x"},
            {"key": "third", "path": "a/b"},
        ]
        self.bindings[ref] = {"secret": {"secretName": "fixture-paths", "items": items}}
        with self.assertRaisesRegex(ValueError, "non-conflicting files"):
            self.resolve()
        items[-1]["path"] = "a"
        with self.assertRaisesRegex(ValueError, "non-conflicting files"):
            self.resolve()
        items[-1]["path"] = "ab/c"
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
