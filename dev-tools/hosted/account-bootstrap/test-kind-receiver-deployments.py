import json
import unittest
from copy import deepcopy
from dataclasses import replace
from hashlib import sha256
from uuid import UUID

from kind_application_manifest import (
    ANNOTATION_PREFIX,
    RECEIVER_COMMAND,
    RECEIVER_IDENTITY_ENV,
    RECEIVER_MARKER,
    RECEIVER_MOUNT,
)
from kind_receiver_deployments import (
    CATALOG_OUTPUT_PATH,
    ReceiverDeploymentInput,
    _mount_catalog_output,
    build_receiver_deployments,
    catalog_capture_environment,
)
from kind_shared_backing import CATALOG_OUTPUT_CLAIM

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
                env.append({"name": "FIREMUD_PRE_V1_SIGNER_READER_GID", "value": "27001"})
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
        for value in (None, "", "0", "023456", "1234567890"):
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


    def test_catalog_capture_only_mounts_on_the_exact_pinned_receiver(self):
        for pod in self.pods.values():
            pod["metadata"]["namespace"] = "dev"
        name = "game-session-service"
        request = UUID("11f4457b-e228-4ac7-a056-4869f3bb335d")
        pin = self.inputs[name]
        env = [*pin.literal_env, *catalog_capture_environment(request)]
        self.inputs[name] = replace(pin, literal_env=env, literal_env_sha256=pinned_digest(env))
        deployments = build_receiver_deployments(
            "dev", self.pods, self.inputs, catalog_capture_request_id=request, catalog_writer_uid=10001,
        )
        writer = deployments[name]["spec"]["template"]["spec"]
        self.assertEqual(writer["containers"][0]["securityContext"]["runAsUser"], 10001)
        self.assertTrue(writer["containers"][0]["securityContext"]["runAsNonRoot"])
        authored_probe = self.pods[name]["spec"]["containers"][0]["readinessProbe"]["exec"]["command"]
        probe = writer["containers"][0]["readinessProbe"]["exec"]["command"]
        self.assertEqual(probe[3:], ["receiver-readiness", *authored_probe])
        with self.assertRaisesRegex(ValueError, "retained nonroot writer UID"):
            build_receiver_deployments("dev", self.pods, self.inputs, catalog_capture_request_id=request)
        original = self.pods[name]["spec"]["containers"][0]
        original.setdefault("securityContext", {})["runAsUser"] = 10002
        with self.assertRaisesRegex(ValueError, "differs from its retained catalog writer UID"):
            build_receiver_deployments(
                "dev", self.pods, self.inputs, catalog_capture_request_id=request, catalog_writer_uid=10001,
            )
        del original["securityContext"]["runAsUser"]
        self.assertIn(
            {"name": CATALOG_OUTPUT_CLAIM, "persistentVolumeClaim": {"claimName": CATALOG_OUTPUT_CLAIM}},
            writer["volumes"],
        )
        self.assertIn(
            {"name": CATALOG_OUTPUT_CLAIM, "mountPath": CATALOG_OUTPUT_PATH, "readOnly": False},
            writer["containers"][0]["volumeMounts"],
        )
        self.assertEqual(writer["containers"][0]["env"], RECEIVER_IDENTITY_ENV + env)
        # Capture controls are retained as the exact independently pinned literals.
        literals = {entry["name"]: entry["value"] for entry in writer["containers"][0]["env"] if "value" in entry}
        self.assertEqual(literals["SPRING_PROFILES_INCLUDE"], "run-owned-kind-runtime-catalog")
        self.assertEqual(literals["FIREMUD_SMOKE_KINDRUNTIMECATALOG_CAPTUREENABLED"], "true")
        self.assertEqual(literals["FIREMUD_SMOKE_KINDRUNTIMECATALOG_CAPTUREREQUESTID"], str(request))
        self.assertNotIn("SPRING_APPLICATION_JSON", literals)
        other = deployments["account-service"]["spec"]["template"]["spec"]
        self.assertFalse(any(volume["name"] == CATALOG_OUTPUT_CLAIM for volume in other["volumes"]))
        with self.assertRaisesRegex(ValueError, "pinned literal environment entries"):
            build_receiver_deployments("dev", self.pods, self.inputs)
        with self.assertRaisesRegex(ValueError, "exact pinned inputs"):
            build_receiver_deployments(
                "dev", self.pods, self.inputs, catalog_capture_request_id=UUID(int=1), catalog_writer_uid=10001,
            )
        for selector in (
            "SPRING_PROFILES_ACTIVE", "SPRING_PROFILES_INCLUDE",
            "SPRING_PROFILES_ACTIVE_0", "SPRING_PROFILES_DEFAULT_0",
        ):
            with self.subTest(selector=selector):
                prod = [*env, {"name": selector, "value": "local, prod"}]
                self.inputs[name] = replace(pin, literal_env=prod, literal_env_sha256=pinned_digest(prod))
                with self.assertRaisesRegex(ValueError, "requires fixture-only Spring profiles|unambiguous pinned literal"):
                    build_receiver_deployments("dev", self.pods, self.inputs, catalog_capture_request_id=request, catalog_writer_uid=10001)
        allowed = [*env, {"name": "SPRING_PROFILES_ACTIVE_0", "value": "local-fixture"}]
        self.inputs[name] = replace(pin, literal_env=allowed, literal_env_sha256=pinned_digest(allowed))
        result = build_receiver_deployments("dev", self.pods, self.inputs, catalog_capture_request_id=request, catalog_writer_uid=10001)
        self.assertEqual(
            result[name]["spec"]["template"]["spec"]["containers"][0]["env"],
            RECEIVER_IDENTITY_ENV + allowed,
        )
        ordinary = [
            *pin.literal_env,
            {"name": "SPRING_PROFILES_ACTIVE", "value": "prod"},
            {"name": "SPRING_PROFILES_INCLUDE", "value": "observability"},
        ]
        self.inputs[name] = replace(pin, literal_env=ordinary, literal_env_sha256=pinned_digest(ordinary))
        result = build_receiver_deployments("dev", self.pods, self.inputs)
        self.assertEqual(
            result[name]["spec"]["template"]["spec"]["containers"][0]["env"],
            RECEIVER_IDENTITY_ENV + ordinary,
        )
        self.inputs[name] = replace(pin, literal_env=env, literal_env_sha256=pinned_digest(env))
        self.pods["account-service"]["spec"]["volumes"].append(
            {"name": "foreign", "persistentVolumeClaim": {"claimName": CATALOG_OUTPUT_CLAIM}}
        )
        with self.assertRaisesRegex(ValueError, "authored fixed Pod template"):
            build_receiver_deployments("dev", self.pods, self.inputs, catalog_capture_request_id=request, catalog_writer_uid=10001)


    def test_first_open_requires_the_exact_installed_active_profile(self):
        for pod in self.pods.values():
            pod["metadata"]["namespace"] = "dev"
        name = "game-session-service"
        request = UUID(int=7)
        pin = self.inputs[name]
        env = [*pin.literal_env, *catalog_capture_environment(request, first_open_only=True)]
        self.inputs[name] = replace(pin, literal_env=env, literal_env_sha256=pinned_digest(env))
        kwargs = {
            "catalog_capture_request_id": request,
            "catalog_writer_uid": 10001,
            "first_open_only": True,
        }
        with self.assertRaisesRegex(ValueError, "requires the installed-play-kind profile"):
            build_receiver_deployments("dev", self.pods, self.inputs, **kwargs)
        with self.assertRaisesRegex(ValueError, "requires the pinned installed-play-kind profile"):
            build_receiver_deployments("dev", self.pods, self.inputs, installed_signer=True, **kwargs)

        active = {"name": "SPRING_PROFILES_ACTIVE", "value": "installed-play-kind"}
        env = [*env, active]
        self.inputs[name] = replace(pin, literal_env=env, literal_env_sha256=pinned_digest(env))
        deployments = build_receiver_deployments("dev", self.pods, self.inputs, installed_signer=True, **kwargs)
        actual = deployments[name]["spec"]["template"]["spec"]["containers"][0]["env"]
        self.assertIn(active, actual)
        self.assertIn(
            {"name": "SPRING_PROFILES_INCLUDE", "value": "run-owned-kind-runtime-catalog,installed-play-first-open-only"},
            actual,
        )

    def test_catalog_capture_pin_render_is_idempotent(self):
        request = UUID(int=1)
        for key in ("SPRING_PROFILES_DEFAULT", "SPRING_PROFILES_DEFAULT_0"):
            with self.subTest(key=key):
                authored = [{"name": key, "value": "local-fixture"}]
                generated = catalog_capture_environment(request, environment=authored)
                self.assertIn(
                    {"name": "SPRING_PROFILES_INCLUDE", "value": "run-owned-kind-runtime-catalog,local-fixture"},
                    generated,
                )
                self.assertEqual(
                    catalog_capture_environment(request, environment=[*authored, *generated]),
                    generated,
                )

    def test_catalog_writer_uses_kubernetes_uid_bound(self):
        for pod in self.pods.values():
            pod["metadata"]["namespace"] = "dev"
        name = "game-session-service"
        request = UUID(int=1)
        pin = self.inputs[name]
        env = [*pin.literal_env, *catalog_capture_environment(request)]
        self.inputs[name] = replace(pin, literal_env=env, literal_env_sha256=pinned_digest(env))
        for uid in (True, 0, 2**31):
            with self.subTest(uid=uid), self.assertRaisesRegex(ValueError, "retained nonroot writer UID"):
                build_receiver_deployments("dev", self.pods, self.inputs,
                                           catalog_capture_request_id=request, catalog_writer_uid=uid)
        rendered = build_receiver_deployments("dev", self.pods, self.inputs,
                                              catalog_capture_request_id=request, catalog_writer_uid=2**31 - 1)
        self.assertEqual(
            rendered[name]["spec"]["template"]["spec"]["containers"][0]["securityContext"]["runAsUser"],
            2**31 - 1,
        )

    def test_receiver_literals_cannot_activate_capture(self):
        for pod in self.pods.values():
            pod["metadata"]["namespace"] = "dev"
        name = "game-session-service"
        pin = self.inputs[name]
        request = UUID(int=1)
        for capture in (False, True):
            args = {"catalog_capture_request_id": request, "catalog_writer_uid": 10001} if capture else {}
            base = [*pin.literal_env, *catalog_capture_environment(request)] if capture else pin.literal_env
            for key, value in (
                ("SPRING_PROFILES_ACTIVE", "local-fixture, run-owned-kind-runtime-catalog"),
                ("SPRING_PROFILES_INCLUDE_0", "run-owned-kind-runtime-catalog"),
                ("FIREMUD_SMOKE_KIND_RUNTIME_CATALOG_ENABLED", "true"),
                ("FIREMUD_SMOKE_KINDRUNTIMECATALOG_CAPTUREENABLED", "true"),
                ("FIREMUD_SMOKE_KIND_RUNTIME_CATALOG_CAPTURE_REQUEST_ID", str(request)),
            ):
                with self.subTest(capture=capture, key=key):
                    env = [*base, {"name": key, "value": value}]
                    self.inputs[name] = replace(pin, literal_env=env, literal_env_sha256=pinned_digest(env))
                    expected = (
                        "unambiguous pinned literal environment"
                        if key == "FIREMUD_SMOKE_KINDRUNTIMECATALOG_CAPTUREENABLED"
                        else "explicit fixture opt-in"
                    )
                    with self.assertRaisesRegex(ValueError, expected):
                        build_receiver_deployments("dev", self.pods, self.inputs, **args)

    def test_receiver_literals_reject_case_variant_spring_json(self):
        name = "account-service"
        pin = self.inputs[name]
        for key in ("SPRING_APPLICATION_JSON", "spring_application_json", "Spring_Application_Json"):
            with self.subTest(key=key), self.assertRaisesRegex(ValueError, "literal environment entries"):
                env = [*pin.literal_env, {"name": key, "value": "{}"}]
                self.inputs[name] = replace(pin, literal_env=env, literal_env_sha256=pinned_digest(env))
                build_receiver_deployments("fixture", self.pods, self.inputs)

    def test_capture_refuses_alternate_workload_namespace_literals(self):
        for pod in self.pods.values():
            pod["metadata"]["namespace"] = "dev"
        name = "game-session-service"
        pin = self.inputs[name]
        request = UUID(int=1)
        capture = catalog_capture_environment(request)
        base = [*pin.literal_env, *capture]
        for key in ("firemud_grpc_workload_namespace", "FIREMUD_GRPC_WORKLOADNAMESPACE",
                    "firemud_grpc_workloadnamespace"):
            with self.subTest(key=key), self.assertRaisesRegex(ValueError, "exact generated workload namespace"):
                env = [*base, {"name": key, "value": "other"}]
                self.inputs[name] = replace(pin, literal_env=env, literal_env_sha256=pinned_digest(env))
                build_receiver_deployments(
                    "dev", self.pods, self.inputs, catalog_capture_request_id=request, catalog_writer_uid=10001,
                )
        self.inputs[name] = replace(pin, literal_env=base, literal_env_sha256=pinned_digest(base))
        self.assertIn(name, build_receiver_deployments(
            "dev", self.pods, self.inputs, catalog_capture_request_id=request, catalog_writer_uid=10001,
        ))

    def test_catalog_output_requires_canonical_existing_mounts(self):
        for path in ("//fixture-cache", "/fixture//cache", "fixture-cache"):
            with self.subTest(path=path):
                spec = {"volumes": []}
                container = {"volumeMounts": [{"name": "cache", "mountPath": path}]}
                before = deepcopy(container["volumeMounts"])
                with self.assertRaisesRegex(ValueError, "canonical absolute mount paths"):
                    _mount_catalog_output(spec, container)
                self.assertEqual(spec["volumes"], [])
                self.assertEqual(container["volumeMounts"], before)
        spec = {"volumes": []}
        unrelated = {"name": "cache", "mountPath": "/fixture/cache"}
        container = {"volumeMounts": [unrelated]}
        before = deepcopy(container["volumeMounts"])
        _mount_catalog_output(spec, container)
        self.assertEqual(container["volumeMounts"][:-1], before)
        self.assertEqual(container["volumeMounts"][-1], {
            "name": CATALOG_OUTPUT_CLAIM, "mountPath": CATALOG_OUTPUT_PATH, "readOnly": False,
        })


if __name__ == "__main__":
    unittest.main()
