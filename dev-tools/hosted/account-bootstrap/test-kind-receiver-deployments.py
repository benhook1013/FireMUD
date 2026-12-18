import json
import unittest
from copy import deepcopy
from dataclasses import replace
from hashlib import sha256

from kind_application_manifest import (
    ANNOTATION_PREFIX,
    RECEIVER_COMMAND,
    RECEIVER_IDENTITY_ENV,
    RECEIVER_MARKER,
    RECEIVER_MOUNT,
)
from kind_receiver_deployments import ReceiverDeploymentInput, build_receiver_deployments

IMAGE = "example.invalid/image@sha256:" + "a" * 64


def pinned_digest(env):
    return sha256(json.dumps(env, sort_keys=True, separators=(",", ":")).encode()).hexdigest()


class KindReceiverDeploymentsTest(unittest.TestCase):
    def setUp(self):
        self.pods = {}
        self.inputs = {}
        for name in ("account-service", "game-session-service"):
            source = "env-" + name
            mount = {"name": "runtime", "mountPath": "/run/fixture", "readOnly": True}
            container = {
                "name": name,
                "image": IMAGE,
                "envFrom": [{"secretRef": {"name": source}}],
                "volumeMounts": [mount],
            }
            spec = {
                "restartPolicy": "Never",
                "enableServiceLinks": False,
                "automountServiceAccountToken": False,
                "containers": [container],
                "volumes": [{"name": "runtime", "secret": {"secretName": "runtime"}}],
            }
            metadata = {"name": name, "namespace": "fixture", "labels": {"firemud.dev/workload": name}}
            if name == "game-session-service":
                metadata["annotations"] = {ANNOTATION_PREFIX + "receiver-address-marker": RECEIVER_MARKER}
                container["command"] = RECEIVER_COMMAND.copy()
                container["readinessProbe"] = {"exec": {"command": ["/bin/check-ready"]}}
                container["env"] = deepcopy(RECEIVER_IDENTITY_ENV)
                container["volumeMounts"].append(
                    {"name": RECEIVER_MARKER, "mountPath": RECEIVER_MOUNT, "readOnly": True}
                )
                spec["volumes"].append(
                    {"name": RECEIVER_MARKER, "configMap": {"name": RECEIVER_MARKER, "optional": True}}
                )
            self.pods[name] = {"apiVersion": "v1", "kind": "Pod", "metadata": metadata, "spec": spec}
            env = [{"name": "FIREMUD_JWT_VERIFIER_CONFIG", "value": "{}"}]
            if name == "account-service":
                env.append({"name": "FIREMUD_PRE_V1_SIGNER_READER_GID", "value": "23456"})
            self.inputs[name] = ReceiverDeploymentInput(IMAGE, source, env, pinned_digest(env))

    def test_preserves_templates_and_stages_only_game_session_identity(self):
        original = deepcopy(self.pods)
        result = build_receiver_deployments("fixture", self.pods, self.inputs)
        self.assertEqual(self.pods, original)
        self.assertEqual(result.keys(), {"account-service", "game-session-service"})
        for name, deployment in result.items():
            self.assertEqual(deployment["kind"], "Deployment")
            self.assertEqual(deployment["spec"]["replicas"], 1)
            self.assertEqual(deployment["spec"]["selector"]["matchLabels"], self.pods[name]["metadata"]["labels"])
            spec = deployment["spec"]["template"]["spec"]
            before = original[name]["spec"]["containers"][0]
            container = spec["containers"][0]
            self.assertEqual(spec["restartPolicy"], "Always")
            self.assertEqual(container["restartPolicy"], "Never")
            self.assertEqual(container["image"], before["image"])
            mounts = list(container["volumeMounts"])
            volumes = list(spec["volumes"])
            if name == "game-session-service":
                self.assertEqual(
                    mounts.pop(),
                    {"name": "protected-pod-identity", "mountPath": "/var/run/secrets/firemud/pod-identity", "readOnly": True},
                )
                self.assertEqual(
                    volumes.pop(),
                    {
                        "name": "protected-pod-identity",
                        "downwardAPI": {
                            "defaultMode": 0o444,
                            "items": [{"path": "uid", "fieldRef": {"apiVersion": "v1", "fieldPath": "metadata.uid"}}],
                        },
                    },
                )
            self.assertEqual(mounts, before["volumeMounts"])
            self.assertEqual(volumes, original[name]["spec"]["volumes"])
            self.assertNotIn("envFrom", container)
            self.assertEqual(container["env"], before.get("env", []) + self.inputs[name].literal_env)

    def test_accepts_the_kind_builder_digit_leading_namespace(self):
        for pod in self.pods.values():
            pod["metadata"]["namespace"] = "1-fixture"
        result = build_receiver_deployments("1-fixture", self.pods, self.inputs)
        self.assertEqual({value["metadata"]["namespace"] for value in result.values()}, {"1-fixture"})

    def test_requires_the_complete_authored_staging_shape(self):
        for missing in ("annotation", "entrypoint", "mount", "volume", "args"):
            with self.subTest(missing=missing):
                pods = deepcopy(self.pods)
                pod = pods["game-session-service"]
                spec = pod["spec"]
                (container,) = spec["containers"]
                if missing == "annotation":
                    pod["metadata"].pop("annotations")
                elif missing == "entrypoint":
                    container.pop("command")
                elif missing == "mount":
                    container["volumeMounts"].pop()
                elif missing == "volume":
                    spec["volumes"].pop()
                else:
                    container["args"] = ["extra"]
                with self.assertRaisesRegex(ValueError, "authored staged entrypoint"):
                    build_receiver_deployments("fixture", pods, self.inputs)

    def test_readiness_probe_is_required_only_for_the_staged_receiver(self):
        spec = self.pods["game-session-service"]["spec"]
        (container,) = spec["containers"]
        readiness = container.pop("readinessProbe")
        with self.assertRaisesRegex(ValueError, "exec readiness probe"):
            build_receiver_deployments("fixture", self.pods, self.inputs)
        container["readinessProbe"] = readiness
        deployments = build_receiver_deployments("fixture", self.pods, self.inputs)
        staged = deployments["game-session-service"]["spec"]["template"]["spec"]["containers"][0]
        normal = deployments["account-service"]["spec"]["template"]["spec"]["containers"][0]
        self.assertEqual(staged["readinessProbe"]["exec"]["command"][4:], readiness["exec"]["command"])
        self.assertNotIn("readinessProbe", normal)

    def test_staged_readiness_gates_authored_argv_without_changing_startup(self):
        (staged,) = self.pods["game-session-service"]["spec"]["containers"]
        (normal,) = self.pods["account-service"]["spec"]["containers"]
        argv = ["/bin/sh", "-c", 'check-ready "$$TOKEN"']
        staged["readinessProbe"] = {"exec": {"command": argv}, "periodSeconds": 9, "timeoutSeconds": 3}
        normal["readinessProbe"] = {"exec": {"command": ["/bin/check-ready"]}}
        deployments = build_receiver_deployments("fixture", self.pods, self.inputs)
        (rendered,) = deployments["game-session-service"]["spec"]["template"]["spec"]["containers"]
        self.assertEqual(rendered["command"], staged["command"])
        probe = rendered["readinessProbe"]
        self.assertEqual({k: v for k, v in probe.items() if k != "exec"}, {
            "periodSeconds": 9, "timeoutSeconds": 3,
        })
        self.assertEqual(probe["exec"]["command"][:2], ["/bin/sh", "-ec"])
        self.assertEqual(probe["exec"]["command"][3:], ["receiver-readiness", *argv])
        self.assertEqual(probe["exec"]["command"][2].splitlines(), [
            f"test -s {RECEIVER_MOUNT}/pod-ip && test -s {RECEIVER_MOUNT}/pod-uid || exit 1",
            'test -n "$$FIREMUD_KIND_POD_IP" && test -n "$$FIREMUD_KIND_POD_UID" || exit 1',
            f'test "$$(cat {RECEIVER_MOUNT}/pod-ip)" = "$$FIREMUD_KIND_POD_IP" || exit 1',
            f'test "$$(cat {RECEIVER_MOUNT}/pod-uid)" = "$$FIREMUD_KIND_POD_UID" || exit 1',
            'exec "$$@"',
        ])
        (ordinary,) = deployments["account-service"]["spec"]["template"]["spec"]["containers"]
        self.assertEqual(ordinary["readinessProbe"], normal["readinessProbe"])

    def test_refuses_invalid_or_missing_account_signer_reader_group(self):
        name = "account-service"
        pin = self.inputs[name]
        for value in (None, "0", "023456", "1234567890"):
            with self.subTest(value=value):
                env = [entry for entry in pin.literal_env if entry["name"] != "FIREMUD_PRE_V1_SIGNER_READER_GID"]
                if value is not None:
                    env.append({"name": "FIREMUD_PRE_V1_SIGNER_READER_GID", "value": value})
                self.inputs[name] = replace(pin, literal_env=env, literal_env_sha256=pinned_digest(env))
                with self.assertRaisesRegex(ValueError, "Account signer-reader group"):
                    build_receiver_deployments("fixture", self.pods, self.inputs)

    def test_refuses_unpinned_values_and_signing_material(self):
        name = "account-service"
        pin = self.inputs[name]
        self.inputs[name] = replace(pin, literal_env_sha256="0" * 64)
        with self.assertRaisesRegex(ValueError, "independent pin"):
            build_receiver_deployments("fixture", self.pods, self.inputs)
        env = [*pin.literal_env, {"name": "FIREMUD_AUTH_JWT_SECRET", "value": "inert"}]
        self.inputs[name] = replace(pin, literal_env=env, literal_env_sha256=pinned_digest(env))
        with self.assertRaisesRegex(ValueError, "literal environment entries"):
            build_receiver_deployments("fixture", self.pods, self.inputs)


if __name__ == "__main__":
    unittest.main()
