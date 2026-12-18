#!/usr/bin/env python3
"""Exercise exact retained bytes and the actual staged PLAY workload shapes."""

import importlib
import json
import os
import runpy
import socket
import struct
import subprocess
import sys
import tempfile
import unittest
from base64 import b64decode, b64encode
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, nullcontext
from dataclasses import replace
from hashlib import sha256
from pathlib import Path
from threading import Event
from unittest.mock import Mock, patch
from uuid import UUID

import yaml
from kind_account_api_projection import AccountApiProjectionStage, verify_account_api_projection_stage
from kind_application_custody import FixtureCustodyUnavailable, FixtureInstallationCustody
from kind_application_manifest import (
    RECEIVER_COMMAND,
    RECEIVER_IDENTITY_ENV,
    RUNTIME_CATALOG_PROFILE,
    build_kind_manifest,
)
from kind_catalog_output_readback import CatalogOutputReadback, read_catalog_output
from kind_coordination_installation import coordination_backing, coordination_data_resources
from kind_coordination_tls import (
    REDIS_IMAGE,
    REDIS_ROOT,
    CoordinationTransport,
    receiver_coordination_prefix,
    receiver_coordination_reference,
)
from kind_first_open_lifecycle import (
    first_open_owner_families,
    read_committed_first_open,
    terminate_installed_first_open,
)
from kind_first_open_storage import (
    first_open_storage_environment,
    require_first_open_game_session_storage,
    stage_first_open_game_session_storage,
)
from kind_fixed_demo_observers import FixedDemoObserverInput, stage_fixed_demo_observers
from kind_installed_play_manifest import (
    InstalledPlayManifest,
    PreboundClaim,
    _stage_coordination_receivers,
    _uses_catalog_output_claim,
    _verify_catalog_bindings,
    build_installed_play_manifest,
    installed_coordination_receiver_environment,
    installed_fixture_websocket_environment,
    installed_signer_environment,
    serve_installed_play_fixture,
    stage_installed_fixture_websocket,
)
from kind_login_coordination_hold import HOLD_ENABLED, HOLD_SOCKET, SOCKET_DIRECTORY, SOCKET_PATH
from kind_receiver_deployments import CATALOG_OUTPUT_PATH, ReceiverDeploymentInput, catalog_capture_environment
from kind_receiver_lineage import VerifiedGameSessionPod
from kind_shared_backing import CATALOG_OUTPUT_CLAIM, COORDINATION_HOLD_CLAIM
from kind_shared_backing import declarations as shared_backing_declarations
from kind_world_socket_backing import CLAIM_NAME, WORLD_SOCKET_DIR, WORLD_SOCKET_PATH, world_socket_backing


class InstalledApplicationEndpointTest(unittest.TestCase):
    def test_wait_requires_all_exact_ready_application_endpoints(self):
        sys.path.insert(0, str(Path(__file__).with_name("installed-smoke")))
        self.addCleanup(sys.path.pop, 0)
        from kind_smoke_world_hold import _HELD_GRPC_SERVICES, application_endpoint_witness

        services = {}
        pods = {}
        slices = {
            "apiVersion": "discovery.k8s.io/v1",
            "kind": "EndpointSliceList",
            "metadata": {"resourceVersion": "101"},
            "items": [],
        }
        for index, name in enumerate(_HELD_GRPC_SERVICES, 1):
            service_uid, pod_uid, slice_uid = (str(UUID(int=index * 10 + suffix)) for suffix in range(3))
            ip = f"10.20.0.{index}"
            service_ports = [{"name": "grpc", "port": 6565, "targetPort": 6565, "protocol": "TCP"}]
            if name == "game-session-service":
                service_ports.append({"name": "fixture-wss", "port": 8444, "targetPort": 8444, "protocol": "TCP"})
            services[name] = {
                "metadata": {"uid": service_uid},
                "spec": {"clusterIP": f"10.30.0.{index}", "ports": service_ports},
            }
            pods[name] = {"metadata": {"uid": pod_uid, "name": name}, "status": {"podIP": ip}}
            slices["items"].append(
                {
                    "metadata": {
                        "namespace": "dev",
                        "uid": slice_uid,
                        "labels": {
                            "kubernetes.io/service-name": name,
                            "endpointslice.kubernetes.io/managed-by": "endpointslice-controller.k8s.io",
                        },
                        "ownerReferences": [
                            {
                                "apiVersion": "v1",
                                "kind": "Service",
                                "name": name,
                                "uid": service_uid,
                                "controller": True,
                            }
                        ],
                    },
                    "addressType": "IPv4",
                    "ports": [
                        {"name": port["name"], "port": port["targetPort"], "protocol": "TCP"} for port in service_ports
                    ],
                    "endpoints": [
                        {
                            "addresses": [ip],
                            "nodeName": "kind-node",
                            "targetRef": {"kind": "Pod", "namespace": "dev", "name": name, "uid": pod_uid},
                            "conditions": {"ready": True, "serving": True, "terminating": False},
                        }
                    ],
                }
            )

        selection = application_endpoint_witness(slices, services, pods, "kind-node")
        self.assertEqual(set(selection), set(_HELD_GRPC_SERVICES))
        [receiver] = [
            item
            for item in slices["items"]
            if item["metadata"]["labels"]["kubernetes.io/service-name"] == "game-session-service"
        ]
        endpoint = receiver["endpoints"][0]
        endpoint["conditions"]["ready"] = False
        with self.assertRaisesRegex(ValueError, "game-session-service.*not ready"):
            application_endpoint_witness(slices, services, pods, "kind-node")
        endpoint["conditions"]["ready"] = True
        endpoint["targetRef"]["uid"] = str(UUID(int=999))
        with self.assertRaisesRegex(ValueError, "game-session-service.*pinned Pod"):
            application_endpoint_witness(slices, services, pods, "kind-node")
        endpoint["targetRef"]["uid"] = pods["game-session-service"]["metadata"]["uid"]
        slices["items"].append(receiver)
        with self.assertRaisesRegex(ValueError, "game-session-service.*one installed EndpointSlice"):
            application_endpoint_witness(slices, services, pods, "kind-node")


class InstalledPlayManifestTest(unittest.TestCase):
    def setUp(self):
        profile = runpy.run_path(str(Path(__file__).with_name("test-kind-application-manifest.py")))
        rendered, mapping, inputs = profile["_profile"]()
        namespace = "dev"
        data = {"postgres", "redis-coord", "redis-cache", "minio", "minio-setup"}
        # Add the native Redis, PostgreSQL and MinIO Services to the fake old stage.
        for item in inputs["resources"]:
            item["metadata"]["namespace"] = namespace
        roots = {"repo_root": "/fixture/repo", "run_root": "/fixture/run"}
        base = build_kind_manifest(namespace, rendered, mapping, inputs, **roots)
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
        receivers = {}
        for name in ("account-service", "game-session-service"):
            literal_env = [{"name": "FIREMUD_JWT_VERIFIER_CONFIG", "value": "/app/fixture.json"}]
            if name == "account-service":
                literal_env.append({"name": "FIREMUD_PRE_V1_SIGNER_READER_GID", "value": "27001"})
            digest = sha256(json.dumps(literal_env, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
            receivers[name] = ReceiverDeploymentInput(profile["IMAGE"], inputs["environment"][name], literal_env, digest)
        world_environment = next(
            obj["stringData"] for obj in inputs["resources"]
            if obj["kind"] == "Secret" and obj["metadata"]["name"] == inputs["environment"]["world-management-service"]
        )
        self.world_environment = world_environment
        self.rendered_world_environment = rendered["services"]["world-management-service"]["environment"]
        self.set_world_input("FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED", "true")
        self.arguments = {
            "namespace": namespace,
            **roots,
            "node": "node",
            "node_uid": "node-uid",
            "rendered": rendered,
            "mapping": mapping,
            "inputs": inputs,
            "retained_stages": stages,
            "prebound_claims": claims,
            "receiver_inputs": receivers,
            "account_stage": AccountApiProjectionStage(
                namespace, "account-service", "account-service", "test-api", 600, "api-token", "api-trust", "api-trust"
            ),
        }

    def set_world_input(self, key, value):
        self.world_environment[key] = value
        self.rendered_world_environment[key] = value

    def test_installed_admission_capability_has_exact_five_authored_consumers(self):
        reference = "run:initial-admission-capability.json"
        consumers = {
            name for name, workload in self.arguments["mapping"]["workloads"].items()
            if any(mount["volumeRef"] == reference for mount in workload["mounts"])
        }
        self.assertEqual(consumers, {
            "account-service", "entity-management-service", "game-design-service",
            "game-session-service", "world-management-service",
        })

    def test_installed_websocket_seals_the_client_pin_in_the_same_run(self):
        pin = "a" * 64
        binding = {"runId": "owned-run", "composeProjectName": "owned-project", "claimDigest": "b" * 64}
        capability = json.dumps({
            **binding, "schema": "firemud.run-owned-initial-admission-fixture.v1",
        }).encode()
        settings = {
            **installed_signer_environment(capability, "c" * 64)["game-session-service"],
            **installed_fixture_websocket_environment(pin),
        }
        spec = {
            "volumes": [],
            "containers": [{"env": [{"name": k, "value": v} for k, v in settings.items()], "volumeMounts": []}],
        }
        deployment = {"metadata": {"namespace": "dev", "name": "game-session-service"},
                      "spec": {"template": {"spec": spec}}}
        with self.assertRaisesRegex(ValueError, "protected receiver settings"):
            stage_installed_fixture_websocket(deployment, capability, "d" * 64)
        config = stage_installed_fixture_websocket(deployment, capability, pin)
        name, = config["data"]
        self.assertTrue(config["immutable"])
        self.assertEqual(json.loads(config["data"][name]), {**binding, "fixtureWebSocketCertificateSha256": pin})
        self.assertEqual(spec["containers"][0]["volumeMounts"][0], {
            "name": config["metadata"]["name"], "mountPath": f"/app/{name}",
            "subPath": name, "readOnly": True,
        })
        self.assertEqual(spec["volumes"][0]["configMap"]["defaultMode"], 0o444)

    def test_installed_signer_receivers_share_the_exact_immutable_claim(self):
        capability = json.dumps(
            {
                "schema": "firemud.run-owned-initial-admission-fixture.v1",
                "runId": "kind-run",
                "composeProjectName": "owned-play",
            }
        ).encode()
        spki = "b" * 64
        environment = installed_signer_environment(capability, spki)
        inputs = self.arguments["inputs"]
        file = "initial-admission-capability.json"
        (volume,) = [
            volume for volume in inputs["podVolumes"]["game-session-service"]
            if any(item["key"] == file for item in volume.get("secret", {}).get("items", []))
        ]
        (item,) = volume["secret"]["items"]
        item["mode"] = 0o444
        (source,) = [obj for obj in inputs["resources"] if obj["metadata"]["name"] == volume["name"]]
        source.setdefault("stringData", {})[file] = capability.decode()
        pins = self.arguments["receiver_inputs"]
        for workload, fields in environment.items():
            entries = [*pins[workload].literal_env, *({"name": key, "value": value} for key, value in fields.items())]
            digest = sha256(json.dumps(entries, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
            pins[workload] = replace(pins[workload], literal_env=entries, literal_env_sha256=digest)

        with self.assertRaisesRegex(ValueError, "independent run and Account leaf pins"):
            build_installed_play_manifest(**self.arguments)
        arguments = {**self.arguments, "signer_capability": capability, "account_leaf_spki_sha256": spki}
        with self.assertRaisesRegex(ValueError, "retained, empty public JWKS ConfigMap"):
            build_installed_play_manifest(**arguments)
        public_jwks = {
            "apiVersion": "v1", "kind": "ConfigMap", "metadata": {"name": "jwt-jwks", "namespace": "dev"},
            "data": {"jwks.json": '{"keys":[]}'},
        }
        arguments["retained_stages"] = (
            *arguments["retained_stages"], yaml.safe_dump(public_jwks, explicit_start=True).encode(),
        )
        with self.assertRaisesRegex(ValueError, "Account reader group from its built image"):
            build_installed_play_manifest(**arguments)
        arguments["account_signer_reader_gid"] = 999
        manifest = build_installed_play_manifest(**arguments)
        self.assertNotIn("pre-v1-kube-api", manifest.workload_stages)
        self.assertFalse(any(
            (item["kind"], item["metadata"]["name"]) == ("Service", "pre-v1-kube-api")
            for item in yaml.safe_load_all(manifest.input_stage)
        ))
        receivers = {
            name: yaml.safe_load(manifest.workload_stages[name])["spec"]["template"]["spec"]
            for name in pins
        }
        self.assertEqual(receivers["account-service"]["securityContext"]["fsGroup"], 999)
        for workload, spec in receivers.items():
            (container,) = spec["containers"]
            self.assertEqual(container["env"][:2], RECEIVER_IDENTITY_ENV)
            self.assertIn({"name": "FIREMUD_PRE_V1_GATE_WAIVERS_ENABLED", "value": "false"}, container["env"])
            self.assertEqual(next(mount for mount in container["volumeMounts"] if mount["name"] == volume["name"]), {
                "name": volume["name"], "mountPath": "/app/run-owned-initial-admission-capability.json",
                "readOnly": True, "subPath": file,
            })
            self.assertEqual(next(item for item in spec["volumes"] if item["name"] == volume["name"]), volume, workload)
            (public_mount,) = [
                mount for mount in container["volumeMounts"] if mount["mountPath"] == "/var/run/secrets/firemud/jwks"
            ]
            self.assertEqual(next(item for item in spec["volumes"] if item["name"] == public_mount["name"]), {
                "name": public_mount["name"], "configMap": {"name": "jwt-jwks", "defaultMode": 0o444},
            })

        source["stringData"][file] = capability.decode() + "\n"
        with self.assertRaisesRegex(ValueError, "capability mode or bytes differ"):
            build_installed_play_manifest(**arguments)
        source["stringData"][file] = capability.decode()
        item["mode"] = 0o644
        with self.assertRaisesRegex(ValueError, "capability file with mode 0444"):
            build_installed_play_manifest(**arguments)

    def test_coordination_socket_requires_prebound_owner_stage_and_exact_receiver_literals(self):
        receivers = self.arguments["receiver_inputs"]
        previous = receivers["game-session-service"]
        literal_env = [
            *previous.literal_env,
            {"name": HOLD_ENABLED, "value": "true"},
            {"name": HOLD_SOCKET, "value": SOCKET_PATH},
        ]
        digest = sha256(json.dumps(literal_env, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
        receivers["game-session-service"] = replace(previous, literal_env=literal_env, literal_env_sha256=digest)
        with self.assertRaisesRegex(ValueError, "opt-in requires"):
            build_installed_play_manifest(**self.arguments)
        with self.assertRaisesRegex(ValueError, "exact retained socket backing"):
            build_installed_play_manifest(**self.arguments, coordination_socket_owner_uid=999)

        pv, claim = shared_backing_declarations("dev", "node", coordination_hold=True)[-1]
        arguments = {
            **self.arguments,
            "retained_stages": (
                *self.arguments["retained_stages"], yaml.safe_dump_all((pv, claim), explicit_start=True).encode(),
            ),
            "prebound_claims": {
                **self.arguments["prebound_claims"],
                COORDINATION_HOLD_CLAIM: PreboundClaim(pv["metadata"]["name"], "hold-pv", "hold-claim", "node-uid"),
            },
        }
        manifest = build_installed_play_manifest(**arguments, coordination_socket_owner_uid=999)
        spec = yaml.safe_load(manifest.workload_stages["game-session-service"])["spec"]["template"]["spec"]
        (container,) = spec["containers"]
        self.assertEqual(container["securityContext"]["runAsUser"], 999)
        self.assertIn({
            "name": COORDINATION_HOLD_CLAIM, "mountPath": SOCKET_DIRECTORY, "readOnly": True,
        }, container["volumeMounts"])

    def test_coordination_data_pair_requires_distinct_exact_retained_stages(self):
        transport = _coordination_transport()
        namespace = self.arguments["namespace"]
        node = self.arguments["node"]
        left, right = coordination_backing(namespace, node)
        self.assertNotEqual(left[0]["spec"]["local"]["path"], right[0]["spec"]["local"]["path"])
        resources = coordination_data_resources(namespace, transport)
        pods = {obj["metadata"]["name"]: obj for obj in resources if obj["kind"] == "Pod"}
        primary, replica = pods["redis-coord"], pods["redis-coord-replica"]
        self.assertEqual(primary["spec"]["containers"][0]["ports"][0]["name"], "tcp-6379")
        self.assertNotIn("ports", replica["spec"]["containers"][0])
        for name, pod in pods.items():
            spec = pod["spec"]
            self.assertEqual(spec["securityContext"]["runAsUser"], 999)
            self.assertEqual(spec["securityContext"]["fsGroup"], 999)
            self.assertEqual(spec["volumes"][0]["persistentVolumeClaim"]["claimName"], f"{name}-data")
            self.assertEqual(spec["volumes"][1]["secret"]["defaultMode"], 0o440)
        with self.assertRaisesRegex(ValueError, "backing workload roster"):
            build_installed_play_manifest(**self.arguments, coordination_transport=transport)

    def test_coordination_credentials_are_distinct_immutable_inputs_and_never_literals(self):
        transport = _coordination_transport()
        environment = installed_coordination_receiver_environment(transport)
        deployments = {
            name: {"spec": {"template": {"spec": {"containers": [{"env": [
                {"name": field, "value": value} for field, value in variables.items()
            ]}]}}}}
            for name, variables in environment.items()
        }
        with self.assertRaisesRegex(ValueError, "pinned protected transport"):
            _stage_coordination_receivers("dev", deployments, None, None, None)
        with self.assertRaisesRegex(ValueError, "retained hold and signer"):
            _stage_coordination_receivers("dev", deployments, transport, 999, None)
        secrets = _stage_coordination_receivers("dev", deployments, transport, 999, b"pinned")
        for (name, deployment), secret in zip(deployments.items(), secrets, strict=True):
            (container,) = deployment["spec"]["template"]["spec"]["containers"]
            ref = receiver_coordination_reference(name)
            self.assertEqual(container["env"][-1], ref)
            self.assertEqual(secret["metadata"]["name"], ref["valueFrom"]["secretKeyRef"]["name"])
            self.assertTrue(secret["immutable"])
            credential = transport.client_env[name][ref["name"]]
            self.assertEqual(b64decode(secret["data"]["uri"]).decode(), credential)
            self.assertNotIn(credential, json.dumps(container))
        self.assertEqual(len({secret["data"]["uri"] for secret in secrets}), 2)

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
        self.assertEqual(configuration["firemud"]["grpc"]["workload-namespace"], "dev")
        self.assertEqual(
            configuration["firemud"]["world"]["kind-installation"],
            {"socket": WORLD_SOCKET_PATH, "late-pin": True},
        )
        account = workloads["account-service"]["spec"]["template"]["spec"]
        self.assertEqual(account["serviceAccountName"], "account-service")
        trust = next(volume["configMap"] for volume in account["volumes"] if volume["name"] == "api-trust")
        self.assertIs(trust["optional"], True)
        receiver = workloads["game-session-service"]["spec"]["template"]["spec"]
        self.assertEqual(receiver["containers"][0]["command"], RECEIVER_COMMAND)

    def test_account_projection_verifies_the_full_rendered_pod_roster(self):
        with patch(
            "kind_installed_play_manifest.verify_account_api_projection_stage", wraps=verify_account_api_projection_stage,
        ) as verify:
            build_installed_play_manifest(**self.arguments)
        roster = verify.call_args.args[0]
        self.assertEqual(len(roster), 21)
        self.assertTrue(
            {"postgres", "redis-coord", "redis-cache", "minio", "minio-setup"}
            <= {pod["metadata"]["name"] for pod in roster}
        )

    def test_trust_and_receiver_marker_must_have_distinct_names(self):
        from kind_application_manifest import RECEIVER_MARKER

        stage = replace(self.arguments["account_stage"], trust_config_map=RECEIVER_MARKER)
        with self.assertRaisesRegex(ValueError, "must not share the Game Session startup marker"):
            build_installed_play_manifest(**dict(self.arguments, account_stage=stage))

    def test_missing_claim_or_unapplied_stage_refuses_manifest(self):
        arguments = dict(self.arguments, prebound_claims={})
        with self.assertRaisesRegex(ValueError, "witness roster"):
            build_installed_play_manifest(**arguments)
        manifest = build_installed_play_manifest(**self.arguments)
        with self.assertRaisesRegex(ValueError, "each assembled input and workload stage"):
            manifest.rendered_bytes((manifest.input_stage,))

    def test_catalog_reader_and_protected_installation_use_the_same_world_pod(self):
        request = UUID("c4c43eb3-7359-473f-880c-166192a8c922")
        with self.assertRaisesRegex(ValueError, "nonroot socket owner UID"):
            build_installed_play_manifest(**self.arguments, catalog_capture_request_id=request)
        with self.assertRaisesRegex(ValueError, "exact retained output backing"):
            build_installed_play_manifest(
                **self.arguments, catalog_capture_request_id=request, world_socket_owner_uid=10001, catalog_writer_uid=10001,
            )
        catalog_pv, catalog_claim = shared_backing_declarations("dev", "node", catalog_output=True)[-1]
        retained = (*self.arguments["retained_stages"],
                    yaml.safe_dump_all((catalog_pv, catalog_claim), explicit_start=True).encode())
        claims = {
            **self.arguments["prebound_claims"],
            CATALOG_OUTPUT_CLAIM: PreboundClaim(
                catalog_pv["metadata"]["name"], "catalog-pv-uid", "catalog-claim-uid", "node-uid",
            ),
        }
        receivers = dict(self.arguments["receiver_inputs"])
        previous = receivers["game-session-service"]
        environment = [*previous.literal_env, *catalog_capture_environment(request)]
        receivers["game-session-service"] = replace(
            previous,
            literal_env=environment,
            literal_env_sha256=sha256(json.dumps(environment, sort_keys=True, separators=(",", ":")).encode()).hexdigest(),
        )
        manifest = build_installed_play_manifest(
            **dict(self.arguments, retained_stages=retained, prebound_claims=claims, receiver_inputs=receivers),
            catalog_capture_request_id=request,
            world_socket_owner_uid=10001, catalog_writer_uid=10001,
        )
        world = yaml.safe_load(manifest.workload_stages["world-management-service"])
        self.assertEqual(world["spec"]["containers"][0]["securityContext"]["runAsUser"], 10001)
        self.assertTrue(world["spec"]["containers"][0]["securityContext"]["runAsNonRoot"])
        world_config = json.loads(world["spec"]["containers"][0]["env"][0]["value"])
        self.assertEqual(
            world_config["spring"]["profiles"]["include"],
            [RUNTIME_CATALOG_PROFILE, "run-owned-kind-world-installation"],
        )
        self.assertEqual(world_config["firemud"]["grpc"]["workload-namespace"], "dev")
        self.assertTrue(world_config["firemud"]["smoke"]["kind-runtime-catalog"]["enabled"])
        self.assertTrue(world_config["firemud"]["world"]["kind-installation"]["late-pin"])
        receiver = yaml.safe_load(manifest.workload_stages["game-session-service"])
        receiver_spec = receiver["spec"]["template"]["spec"]
        self.assertIn(
            {"name": CATALOG_OUTPUT_CLAIM, "persistentVolumeClaim": {"claimName": CATALOG_OUTPUT_CLAIM}},
            receiver_spec["volumes"],
        )
        self.assertIn(
            {"name": CATALOG_OUTPUT_CLAIM, "mountPath": CATALOG_OUTPUT_PATH, "readOnly": False},
            receiver_spec["containers"][0]["volumeMounts"],
        )
        self.assertTrue(_uses_catalog_output_claim(receiver_spec))
        config = self.arguments["rendered"]["services"]["game-session-service"]["environment"]
        source = next(
            obj["stringData"] for obj in self.arguments["inputs"]["resources"]
            if obj["kind"] == "Secret" and obj["metadata"]["name"] == previous.environment_source
        )
        config["SPRING_PROFILES_ACTIVE_0"] = source["SPRING_PROFILES_ACTIVE_0"] = "prod"
        with self.assertRaisesRegex(ValueError, "requires fixture-only Spring profiles"):
            build_installed_play_manifest(
                **dict(self.arguments, retained_stages=retained, prebound_claims=claims, receiver_inputs=receivers),
                catalog_capture_request_id=request, world_socket_owner_uid=10001, catalog_writer_uid=10001,
            )

        del config["SPRING_PROFILES_ACTIVE_0"]
        del source["SPRING_PROFILES_ACTIVE_0"]
        self.assertFalse(_uses_catalog_output_claim(world["spec"]))

        arguments = dict(
            self.arguments, retained_stages=retained, prebound_claims=claims, receiver_inputs=receivers,
            catalog_capture_request_id=request, world_socket_owner_uid=10001, catalog_writer_uid=10001,
        )
        observers = {}
        for name in ("automation-scripting-service", "social-groups-service"):
            raw = json.dumps({
                "schema": "firemud-fixed-demo-catalog-observer/v1", "workload": name, "namespace": "dev",
                "runId": "fixed-demo", "catalogRequestId": str(request),
            }).encode()
            observers[name] = FixedDemoObserverInput(
                raw, dict.fromkeys(("ca.crt", "client.crt", "client.key", "password"), "unit-test-data"),
            )
        fixed = build_installed_play_manifest(**arguments, fixed_demo_observers=observers)
        self.assertEqual(fixed.workload_stages.keys(), manifest.workload_stages.keys())
        staged_inputs = {
            (obj["kind"], obj["metadata"]["name"]): obj for obj in yaml.safe_load_all(fixed.input_stage)
        }
        for name, source in observers.items():
            original = yaml.safe_load(manifest.workload_stages[name])["spec"]
            spec = yaml.safe_load(fixed.workload_stages[name])["spec"]
            container, = spec["containers"]
            self.assertEqual(container["image"], original["containers"][0]["image"])
            port, = container["ports"]
            self.assertEqual(port["containerPort"], 6565)
            self.assertIn(port, original["containers"][0]["ports"])
            endpoint, = staged_inputs["Service", name]["spec"]["ports"]
            self.assertEqual(endpoint["targetPort"], port["name"])
            self.assertNotIn("envFrom", container)
            self.assertFalse(spec["automountServiceAccountToken"])
            self.assertNotIn("serviceAccountName", spec)
            self.assertEqual(
                {vol["name"] for vol in spec["volumes"]}, {"configuration", "private-inputs", "temporary"},
            )
            self.assertIn(
                {"name": "FIREMUD_SMOKE_FIXED_DEMO_OBSERVER_BINDING_SHA256",
                 "value": "sha256:" + sha256(source.binding).hexdigest()}, container["env"],
            )
            self.assertTrue(staged_inputs["Secret", f"{name}-fixed-demo"]["immutable"])
            self.assertNotIn(("Secret", self.arguments["inputs"]["environment"][name]), staged_inputs)
        with self.assertRaisesRegex(ValueError, "requires both observers"):
            build_installed_play_manifest(
                **arguments, fixed_demo_observers={"automation-scripting-service": observers["automation-scripting-service"]},
            )
        with self.assertRaisesRegex(ValueError, "does not match the installation"):
            build_installed_play_manifest(
                **arguments, fixed_demo_observers=dict.fromkeys(observers, observers["automation-scripting-service"]),
            )

        entity = "entity-management-service"
        raw = json.loads(observers["social-groups-service"].binding)
        raw["workload"] = entity
        candidate = {
            **observers,
            entity: FixedDemoObserverInput(json.dumps(raw).encode(), observers["social-groups-service"].private_files),
        }
        pods = {name: yaml.safe_load(manifest.workload_stages[name]) for name in candidate}
        services = {
            obj["metadata"]["name"]: obj
            for obj in yaml.safe_load_all(manifest.input_stage) if obj["kind"] == "Service"
        }
        with self.assertRaisesRegex(ValueError, "requires both observers"):
            stage_fixed_demo_observers(pods, services, candidate, "node", request)
        stage_fixed_demo_observers(pods, services, candidate, "node", request, include_entity=True)
        container, = pods[entity]["spec"]["containers"]
        self.assertIn(
            "-Dloader.main=net.firedevops.firemud.entitymanagement.runtimecatalog.InstalledFixedDemoEntityObserver",
            container["command"],
        )
        self.assertFalse(pods[entity]["spec"]["automountServiceAccountToken"])

    def test_world_socket_claim_validation_includes_retained_data_pods(self):
        with self.assertRaisesRegex(ValueError, "postgres.*exclusive World socket claim"):
            build_installed_play_manifest(**self.retained_postgres_with_claim(CLAIM_NAME))

    def test_catalog_claim_validation_includes_retained_data_pods(self):
        with self.assertRaisesRegex(ValueError, "postgres.*exclusive Game Session catalog output claim"):
            build_installed_play_manifest(**self.retained_postgres_with_claim(CATALOG_OUTPUT_CLAIM))

    def retained_postgres_with_claim(self, claim_name):
        stages = list(self.arguments["retained_stages"])
        backing = list(yaml.safe_load_all(stages[1]))
        postgres = next(
            item["spec"] for item in backing
            if item["kind"] == "Pod" and item["metadata"]["name"] == "postgres"
        )
        postgres.setdefault("volumes", []).append({
            "name": "ordinary-postgres-data-alias",
            "persistentVolumeClaim": {"claimName": claim_name},
        })
        stages[1] = yaml.safe_dump_all(backing, explicit_start=True).encode()
        return dict(self.arguments, retained_stages=tuple(stages))

    def test_declines_world_late_pin_without_opt_in_or_with_conflicting_environment(self):
        flag = "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED"
        self.set_world_input(flag, "false")
        with self.assertRaisesRegex(ValueError, "explicitly enabled"):
            build_installed_play_manifest(**self.arguments)
        self.set_world_input(flag, "true")
        self.set_world_input("SPRING_PROFILES_ACTIVE_0", "local-fixture")
        build_installed_play_manifest(**self.arguments)
        self.set_world_input("SPRING_PROFILES_ACTIVE_0", "prod")
        with self.assertRaisesRegex(ValueError, "World late registration requires fixture-only Spring profiles"):
            build_installed_play_manifest(**self.arguments)
        self.set_world_input("SPRING_PROFILES_ACTIVE_0", "local-fixture")
        self.set_world_input("SPRING_APPLICATION_JSON", "{}")
        with self.assertRaisesRegex(ValueError, "World late registration requires fixture-only Spring profiles"):
            build_installed_play_manifest(**self.arguments)


class ProtectedPlayFixtureTest(unittest.TestCase):
    def test_first_open_cleanup_rechecks_each_owner_and_committed_terminal(self):
        operation = UUID("11111111-1111-4111-8111-111111111111")
        request = UUID("22222222-2222-4222-8222-222222222222")
        digest = "sha256:" + "a" * 64
        owner_identity = {
            "instance": str(operation), "tenant": str(operation), "realm": str(operation),
            "playable_namespace": str(operation), "scope": "SHARED", "world_id": 23,
            "private_instance": 76, "epoch": 2, "revision": 1, "digest": digest,
        }
        ack = b"committed Game Session acknowledgement"
        ack_digest = "sha256:" + sha256(ack).hexdigest()
        read_sql = Mock(side_effect=(
            json.dumps(owner_identity), '{"runtime_version":5,"pointer_version":1}',
            "11", "22", ack.hex(), "4",
        ))
        execute_sql = Mock(side_effect=("t", "TERMINATING", "t", ack_digest, digest, "TERMINATED"))
        current = Mock()
        self.assertEqual(terminate_installed_first_open(
            read_sql, execute_sql, current, operation_id=operation, digest=digest, termination_request_id=request,
        ), (str(request), digest, "terminated"))
        self.assertEqual([call.args[0] for call in execute_sql.call_args_list], [
            "game-session-service", "world-management-service", "game-session-service",
            "world-management-service", "world-management-service", "world-management-service",
        ])
        self.assertEqual(current.call_count, 24)
        execute_sql.reset_mock(side_effect=True)
        with self.assertRaisesRegex(ValueError, "Required native world-management-service termination readback"):
            terminate_installed_first_open(
                Mock(return_value=""), execute_sql, current,
                operation_id=operation, digest=digest, termination_request_id=request,
            )
        execute_sql.assert_not_called()

    def test_first_open_binding_requires_exact_observers_and_cleanup_contract(self):
        request = UUID("c4c43eb3-7359-473f-880c-166192a8c922")
        source = {"catalogEpoch": 2, "catalogDigest": "sha256:" + "b" * 64}
        workloads = ("automation-scripting-service", "entity-management-service", "game-session-service",
                     "social-groups-service", "world-management-service")
        raw = json.dumps({"sources": dict.fromkeys(workloads, source)}).encode()
        digest = "sha256:" + sha256(raw).hexdigest()
        writer = VerifiedGameSessionPod("dev", "writer", "writer-uid", "10.1.2.3", "runtime", "rs", "rs-uid")
        capture = CatalogOutputReadback(request, writer, (2, 4), raw, digest)
        installation = {
            "inputBindings": {"configurations": [
                {"name": "run-owned-runtime-family-catalog-capture", "version": str(request), "digest": digest},
            ]},
            "members": [
                {
                    "workloadName": workload, "containerName": workload, "ownership": "RUNTIME_OWNER",
                    "catalogSources": [{
                        "sourceId": "native-sql", "epoch": "2", "digest": source["catalogDigest"],
                        "contract": "world-runtime-family-catalog/v1" if workload == "world-management-service" else (
                            f"{workload.removesuffix('-service')}-runtime-family-catalog/v1"
                        ),
                    }],
                } for workload in workloads
            ],
        }
        with self.assertRaisesRegex(ValueError, "does not match the applied capture request"):
            _verify_catalog_bindings(installation, request, replace(capture, exact_bytes=raw + b" "), first_open_only=True)
        with self.assertRaisesRegex(ValueError, "first-OPEN catalog observer"):
            _verify_catalog_bindings(installation, request, capture, first_open_only=True)
        for member in installation["members"]:
            if member["workloadName"] in (
                "automation-scripting-service", "entity-management-service", "social-groups-service",
            ):
                member.update(ownership="NO_INSTANCE_STATE", catalogSources=[])
            else:
                member["families"] = first_open_owner_families(member["workloadName"], "native-sql")
        _verify_catalog_bindings(installation, request, capture, first_open_only=True)
        family = installation["members"][-1]["families"][0]
        family["replacementClass"] = "S1"
        with self.assertRaisesRegex(ValueError, "world-management-service first-OPEN cleanup contract"):
            _verify_catalog_bindings(installation, request, capture, first_open_only=True)
        family["replacementClass"] = "S3"
        installation["members"][-1]["catalogSources"][0]["epoch"] = "3"
        with self.assertRaisesRegex(ValueError, "world-management-service catalog"):
            _verify_catalog_bindings(installation, request, capture, first_open_only=True)

    def captured_installation(self):
        request = UUID("c4c43eb3-7359-473f-880c-166192a8c922")
        tags = {
            "automation-scripting-service": b"A",
            "entity-management-service": b"E",
            "game-session-service": b"G",
            "social-groups-service": b"S",
            "world-management-service": b"W",
        }
        family_ids = {
            workload: ["first", "second"] if workload == "entity-management-service" else ["first"]
            for workload in tags
        }
        world = "world-management-service"
        family_ids[world] = ["region_instance", "zone_instance"]

        def field(value):
            return struct.pack(">I", len(value)) + value

        def encode_source(workload, tag, families):
            catalog = json.dumps({
                "owner": workload,
                "catalogEpoch": "2",
                "families": families,
            }).encode()
            catalog_digest = "sha256:" + sha256(catalog).hexdigest()
            request_frame = tag + b"CR1" + request.bytes + field(b"dev")
            frame = (
                tag + b"CE1" + field(request_frame) + UUID(int=1).bytes
                + field(catalog_digest.encode()) + field(catalog)
            )
            return {"catalogEpoch": 2, "catalogDigest": catalog_digest, "exactFrame": b64encode(frame).decode()}

        sources = {}
        for workload, tag in tags.items():
            families = [{"familyId": identifier} for identifier in family_ids[workload]]
            if workload == world:
                families = [
                    *[{**family, "stateClass": "S3"} for family in families],
                    {"familyId": "termination_ledger", "stateClass": "NOT_PAYLOAD"},
                ]
            if workload == "game-session-service":
                families = [
                    {**family, "stateClass": "NOT_PAYLOAD", "freshDisposition": "SOURCE_ONLY"}
                    for family in families
                ]
            sources[workload] = encode_source(workload, tag, families)
        raw = json.dumps({
            "schema": "firemud-run-owned-runtime-catalog-capture/v1",
            "targetNamespace": "dev",
            "readRequestId": str(request),
            "sources": sources,
        }).encode()
        digest = "sha256:" + sha256(raw).hexdigest()
        writer = VerifiedGameSessionPod("dev", "writer", "writer-uid", "10.1.2.3", "runtime", "rs", "rs-uid")
        capture = CatalogOutputReadback(request, writer, (2, 4), raw, digest)
        installation = {
            "inputBindings": {"configurations": [
                {"name": "run-owned-runtime-family-catalog-capture", "version": str(request), "digest": digest},
            ]},
            "members": [
                {
                    "workloadName": workload, "containerName": workload,
                    "ownership": "RUNTIME_OWNER", "ownerId": workload,
                    "catalogSources": [{
                        "sourceId": "captured",
                        "epoch": "2",
                        "digest": sources[workload]["catalogDigest"],
                        "contract": "world-runtime-family-catalog/v1" if workload == "world-management-service"
                        else f"{workload}-catalog/v1",
                    }],
                    "families": [
                        {
                            "familyId": identifier, "catalogSourceId": "captured",
                            "replacementClass": "S2" if workload == "automation-scripting-service" else "S3",
                        }
                        for identifier in family_ids[workload]
                    ],
                } for workload in tags
            ],
        }
        return installation, capture

    def test_owner_binding_requires_publication_digest_and_each_workload_source(self):
        installation, capture = self.captured_installation()
        request, raw = capture.request_id, capture.exact_bytes
        _verify_catalog_bindings(installation, request, capture)
        with self.assertRaisesRegex(ValueError, "does not match the applied capture request"):
            _verify_catalog_bindings(installation, request, replace(capture, exact_bytes=raw + b" "))
        entity_owner = installation["members"][1]
        second_family = entity_owner["families"].pop()
        with self.assertRaisesRegex(ValueError, "entity-management-service.*exact captured family inventory"):
            _verify_catalog_bindings(installation, request, capture)
        entity_owner["families"].extend((second_family, second_family))
        with self.assertRaisesRegex(ValueError, "entity-management-service.*exact captured family inventory"):
            _verify_catalog_bindings(installation, request, capture)
        entity_owner["families"].pop()
        _verify_catalog_bindings(installation, request, capture)
        world_owner = installation["members"][-1]
        world_source = world_owner["catalogSources"][0]
        world_families = world_owner["families"]
        world_families.append({
            "familyId": "termination_ledger", "catalogSourceId": "captured", "replacementClass": "S3",
        })
        with self.assertRaisesRegex(ValueError, "world-management-service.*exact captured family inventory"):
            _verify_catalog_bindings(installation, request, capture)
        world_families.pop()
        world_owner["catalogSources"].append({**world_source, "sourceId": "other-exact-source"})
        _verify_catalog_bindings(installation, request, capture)
        supplemental = {
            "familyId": "termination_ledger", "catalogSourceId": "other-exact-source", "replacementClass": "UNRESOLVED",
        }
        world_families.append(supplemental)
        with self.assertRaisesRegex(ValueError, "runtime owners are unresolved"):
            _verify_catalog_bindings(installation, request, capture)
        world_families.pop()
        world_families[1]["replacementClass"] = "UNRESOLVED"
        with self.assertRaisesRegex(ValueError, "runtime owners are unresolved"):
            _verify_catalog_bindings(installation, request, capture)
        world_families[1]["replacementClass"] = "S3"
        world_families[1]["catalogSourceId"] = "other-exact-source"
        with self.assertRaisesRegex(ValueError, "World S3 roster.*one exact"):
            _verify_catalog_bindings(installation, request, capture)
        world_families[1]["catalogSourceId"] = "captured"
        world_owner["catalogSources"].pop()
        world_families[1]["replacementClass"] = "S2"
        with self.assertRaisesRegex(ValueError, "World S3 roster.*one exact"):
            _verify_catalog_bindings(installation, request, capture)
        world_families[1]["replacementClass"] = "S3"
        _verify_catalog_bindings(installation, request, capture)
        for record, field, wrong_value, diagnostic in (
            (world_owner, "ownerId", "unrelated-owner", "canonical world-management-service owner"),
            (world_source, "contract", "unrelated-catalog/v1", "world-management-service catalog"),
        ):
            with self.subTest(field=field):
                original = record[field]
                record[field] = wrong_value
                with self.assertRaisesRegex(ValueError, diagnostic):
                    _verify_catalog_bindings(installation, request, capture)
                record[field] = original
        _verify_catalog_bindings(installation, request, capture)
        world_owner["catalogSources"].append(
            {
                "sourceId": "other", "epoch": "2", "digest": "sha256:" + "c" * 64,
                "contract": "world-runtime-family-catalog/v1",
            },
        )
        _verify_catalog_bindings(installation, request, capture)
        world_owner["families"][0]["catalogSourceId"] = "other"
        with self.assertRaisesRegex(ValueError, "world-management-service family.*uncaptured catalog source"):
            _verify_catalog_bindings(installation, request, capture)
        world_owner["families"][0]["catalogSourceId"] = "captured"
        _verify_catalog_bindings(installation, request, capture)
        world_owner["catalogSources"].pop()
        installation["members"][-1]["catalogSources"][0]["epoch"] = "3"
        with self.assertRaisesRegex(ValueError, "world-management-service catalog"):
            _verify_catalog_bindings(installation, request, capture)

    def installed_inputs(self, replacement_class="S1"):
        vector = Path(__file__).resolve().parents[2] / "deploy/fixtures/runtime-installation"
        workload = b"---\n" + (vector / "rendered.yaml").read_bytes().replace(
            b"namespace: firemud", b"namespace: dev",
        )
        inputs = (
            b"---\napiVersion: v1\nkind: ConfigMap\n"
            b"metadata: {name: owner-input, namespace: dev}\n"
            b"immutable: true\ndata: {test: controlled-fixture}\n"
        )
        manifest = InstalledPlayManifest((), inputs, {"workload-0": workload})
        declarations = json.loads((vector / "declarations.json").read_bytes())
        declarations.update(
            environment="local-dev", namespace="dev",
            nonWorkloadKinds=[{"apiVersion": "v1", "kind": "ConfigMap"}],
        )
        for member in declarations["members"]:
            member["workloadNamespace"] = "dev"
            for family in member["families"]:
                family["replacementClass"] = replacement_class
        return manifest, (inputs, workload), json.dumps(declarations).encode()

    def test_applied_bytes_are_held_on_the_same_listener_until_terminal(self):
        manifest, stages, declarations = self.installed_inputs()
        operation = UUID("11111111-1111-4111-8111-111111111111")
        identity = json.dumps([str(operation)] * 5 + [1, 1, 2, "sha256:" + "1" * 64])
        custody = FixtureInstallationCustody("controlled-local-proof")
        installed = custody.mutate_installation(lambda: stages)
        listening = Event()
        committed = Event()
        abort_test = Event()
        observed = []
        with tempfile.TemporaryDirectory() as temp, ThreadPoolExecutor() as worker, ExitStack() as cleanup:
            # Signal the test-only abort before the executor starts joining its worker.
            cleanup.callback(abort_test.set)
            path = Path(temp) / "world-installation.sock"
            pin = path.with_name("expected-digest")

            def verify(artifact, mounted_socket):
                self.assertEqual(mounted_socket, path)
                self.assertTrue(path.is_socket())
                self.assertEqual(
                    json.loads(artifact)["renderedManifestDigest"],
                    "sha256:" + sha256(b"".join(stages)).hexdigest(),
                )
                observed.append((artifact, path.lstat().st_ino, pin.is_file()))

            def read_first_open_sql(workload, sql, params):
                self.assertEqual(params["operation"], str(operation))
                if workload == "world-management-service":
                    self.assertIn("world_runtime_required_owner_snapshot", sql)
                    self.assertEqual(params["digest"], pin.read_text().strip())
                else:
                    self.assertEqual(workload, "game-session-service")
                    self.assertIn("game_session_run_owned_fixture_runtime_completion", sql)
                listening.set()
                if abort_test.is_set():
                    raise RuntimeError("Fixture test stopped before obtaining terminal evidence")
                if committed.is_set():
                    return identity
                return ""

            future = worker.submit(
                serve_installed_play_fixture,
                custody, manifest, installed, declarations,
                socket_path=path, operation_id=operation,
                verify_installation=verify, read_first_open_sql=read_first_open_sql,
            )
            self.assertTrue(listening.wait(5), "Protected listener never published its pin")
            self.assertEqual(pin.stat().st_mode & 0o777, 0o400)
            with (
                socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as client,
                client.makefile("rb") as reader,
            ):
                client.settimeout(3)
                client.connect(str(path))
                client.sendall(b"ACQUIRE\n")
                status, size = reader.readline().split()
                self.assertEqual(status, b"OK")
                artifact = reader.read(int(size))
                self.assertEqual(pin.read_text(), "sha256:" + sha256(artifact).hexdigest() + "\n")
                client.sendall(b"CURRENT\n")
                self.assertEqual(reader.readline(), b"OK\n")
                committed.set()
                client.sendall(b"CLOSE\n")
                self.assertEqual(reader.readline(), b"OK\n")
            self.assertEqual(future.result(timeout=5), (str(operation), pin.read_text().strip(), "committed"))
            self.assertFalse(path.exists())
            self.assertTrue(pin.exists())
        self.assertFalse(observed[0][2])
        self.assertTrue(all(entry[0] == artifact and entry[1] == observed[0][1] for entry in observed))
        with self.assertRaises(FixtureCustodyUnavailable):
            custody.mutate_installation(lambda: None)

    @unittest.skipUnless(hasattr(os, "geteuid") and os.geteuid() != 0, "requires a nonroot POSIX fixture writer")
    def test_capture_current_rejects_only_changed_publication_identity(self):
        operation = UUID("11111111-1111-4111-8111-111111111111")
        installation, fixture = self.captured_installation()
        installation.update(environment="local-dev", namespace="dev")
        raw_artifact = json.dumps(installation).encode()
        manifest, stages, declarations = self.installed_inputs()
        manifest = replace(manifest, catalog_capture_request_id=fixture.request_id)
        custody = FixtureInstallationCustody("controlled-catalog-currentness")
        installed = custody.mutate_installation(lambda: stages)
        listening, committed, abort_test = Event(), Event(), Event()

        # Existing tests cover parsing the installation inventory. Here only the
        # producer's inert bytes are supplied; digest binding, readback and socket are real.
        def produce(rendered, declared):
            self.assertEqual(rendered, b"".join(stages))
            self.assertEqual(declared, declarations)
            return raw_artifact

        with (
            tempfile.TemporaryDirectory() as temp,
            patch("kind_installed_play_manifest.runpy.run_path", return_value={"produce": produce}),
            ExitStack() as owner,
            ThreadPoolExecutor() as worker,
            ExitStack() as cleanup,
        ):
            cleanup.callback(abort_test.set)
            root = Path(temp)
            path = root / "world-installation.sock"
            pin = root / "expected-digest"
            publication = root / "catalogs.json"
            publication.write_bytes(fixture.exact_bytes)
            publication.chmod(0o600)
            directory = os.open(root, os.O_RDONLY | os.O_DIRECTORY)
            # Keep the native directory descriptor open until the worker has exited.
            owner.callback(os.close, directory)

            def read_capture():
                return read_catalog_output(
                    directory, request_id=fixture.request_id, writer=fixture.writer,
                    writer_uid=os.geteuid(), verify_current_writer=lambda: fixture.writer,
                )

            def verify_installation(artifact, mounted_socket):
                self.assertEqual(artifact, raw_artifact)
                self.assertEqual(mounted_socket, path)

            def read_terminal(*_args):
                listening.set()
                if abort_test.is_set():
                    raise RuntimeError("Fixture test stopped before terminal evidence")
                if committed.is_set():
                    return json.dumps([str(operation)] * 5 + [1, 1, 2, pin.read_text().strip()])
                return ""

            initial = read_capture()
            future = worker.submit(
                serve_installed_play_fixture, custody, manifest, installed, declarations,
                socket_path=path, operation_id=operation, verify_installation=verify_installation,
                read_first_open_sql=read_terminal, read_catalog_capture=read_capture,
            )
            self.assertTrue(listening.wait(5), "Capture-enabled listener never published its pin")
            with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as client, client.makefile("rb") as reader:
                client.settimeout(3)
                client.connect(str(path))
                client.sendall(b"ACQUIRE\n")
                status, size = reader.readline().split()
                self.assertEqual(status, b"OK")
                self.assertEqual(reader.read(int(size)), raw_artifact)
                client.sendall(b"CURRENT\n")
                self.assertEqual(reader.readline(), b"OK\n")

                replacement = root / "new-ordinary-publication"
                replacement.write_bytes(fixture.exact_bytes)
                replacement.chmod(0o600)
                replacement.replace(publication)
                changed = read_capture()
                self.assertNotEqual(initial.file_identity, changed.file_identity)
                self.assertEqual(replace(changed, file_identity=initial.file_identity), initial)

                client.sendall(b"CURRENT\n")
                self.assertEqual(reader.readline(), b"UNAVAILABLE\n")
            committed.set()
            self.assertEqual(future.result(timeout=5), (str(operation), pin.read_text().strip(), "committed"))

    def test_does_not_publish_a_pin_for_unresolved_owner_or_failed_custody(self):
        for replacement, expected in (("UNRESOLVED", "runtime owners are unresolved"), ("S1", "owner_changed")):
            manifest, stages, declarations = self.installed_inputs(replacement)
            with self.subTest(replacement=replacement), tempfile.TemporaryDirectory() as temp:
                path = Path(temp) / "world-installation.sock"
                verify = Mock(side_effect=ValueError("owner_changed"))
                with self.assertRaisesRegex(ValueError, expected):
                    serve_installed_play_fixture(
                        FixtureInstallationCustody("controlled-local-proof"),
                        manifest, stages, declarations,
                        socket_path=path, operation_id=UUID("11111111-1111-4111-8111-111111111111"),
                        verify_installation=verify, read_first_open_sql=Mock(),
                    )
                self.assertFalse(path.exists())
                self.assertFalse(path.with_name("expected-digest").exists())
                self.assertEqual(verify.call_count, int(replacement != "UNRESOLVED"))

    def test_first_open_does_not_accept_one_owner_or_disagreeing_instance(self):
        operation = UUID("11111111-1111-4111-8111-111111111111")
        digest = "sha256:" + "1" * 64
        world = [str(operation)] * 5 + [1, 1, 2, digest]
        different_game_session = ["22222222-2222-4222-8222-222222222222", *world[1:]]
        read_sql = Mock(side_effect=(json.dumps(world), ""))
        self.assertIsNone(read_committed_first_open(read_sql, operation, digest))
        world_call, game_session_call = [call.args for call in read_sql.call_args_list]
        self.assertEqual(world_call[0], "world-management-service")
        self.assertIn("FROM world_management_service.world_canonical_instance_association", world_call[1])
        self.assertEqual(world_call[2], {"operation": str(operation), "digest": digest})
        self.assertEqual(game_session_call[0], "game-session-service")
        self.assertIn("FROM game_session_service.game_session_run_owned_fixture_runtime_completion", game_session_call[1])
        self.assertEqual(game_session_call[2], {"operation": str(operation)})
        read_sql = Mock(side_effect=(json.dumps(world), json.dumps(different_game_session)))
        with self.assertRaisesRegex(ValueError, "first-OPEN identities differ"):
            read_committed_first_open(read_sql, operation, digest)

    def test_first_open_receiver_uses_a_separate_storage_boundary(self):
        entries = [{"name": name, "value": value} for name, value in first_open_storage_environment().items()]
        container = {"env": entries, "readinessProbe": {"tcpSocket": {"port": 6565}, "periodSeconds": 2}}
        deployment = {
            "metadata": {"namespace": "dev"}, "spec": {"template": {"spec": {"containers": [container]}}},
        }
        password = b"fixture-only-password"
        secret = stage_first_open_game_session_storage(deployment, password)
        self.assertTrue(secret["immutable"])
        self.assertEqual(b64decode(secret["data"]["password"]), password)
        self.assertEqual(entries[-1]["valueFrom"]["secretKeyRef"]["name"], secret["metadata"]["name"])
        self.assertEqual(container["readinessProbe"], {
            "httpGet": {"path": "/actuator/health/firstopen", "port": 8080}, "periodSeconds": 2,
        })
        with self.assertRaisesRegex(ValueError, "exact pinned Game Session storage environment"):
            stage_first_open_game_session_storage(deployment, password)
        with self.assertRaisesRegex(ValueError, "outside the first-OPEN SQL boundary"):
            require_first_open_game_session_storage(Mock(return_value="f"))



def _coordination_transport():
    ca = b"independent public fixture CA"
    digest = sha256(ca).hexdigest()
    return CoordinationTransport(
        REDIS_IMAGE, ("redis-server", str(REDIS_ROOT / "redis.conf")), digest, "a" * 64, "b" * 64,
        {name: ca for name in ("ca.crt", "tls.crt", "tls.key", "redis.conf", "users.acl")},
        {name: ca for name in ("ca.crt", "tls.crt", "tls.key", "redis.conf", "users.acl")},
        {
            name: {
                receiver_coordination_prefix(name) + "INSTALLED_CA_PEM_BASE64": b64encode(ca).decode(),
                receiver_coordination_prefix(name) + "INSTALLED_CA_SHA256": digest,
                receiver_coordination_prefix(name) + "URI": f"rediss://{name}:fixture@redis-coord:6379/0",
            }
            for name in ("account-service", "game-session-service")
        },
    )


class InstalledSmokeCleanupTest(unittest.TestCase):
    def setUp(self):
        self.directory = tempfile.TemporaryDirectory()
        self.addCleanup(self.directory.cleanup)
        self.root = Path(self.directory.name)
        installed_smoke = Path(__file__).with_name("installed-smoke")
        python_path = patch.object(sys, "path", [str(installed_smoke), *sys.path])
        python_path.start()
        self.addCleanup(python_path.stop)
        self.scope_module = importlib.import_module("kind_smoke_scope")
        self.runner = runpy.run_path(str(installed_smoke / "run_installed_smoke.py"))
        self.scope = self.scope_module.InstalledSmokeScope(
            self.root,
            Path("/fake/kind"),
            "firemud-play-01234567",
            "firemud-play-01234567-control-plane",
            "f" * 64,
            str(UUID(int=1)),
            str(UUID(int=2)),
            self.root / "kubeconfig",
        )
        self.scope_record = {
            "cluster": self.scope.name,
            "directory": str(self.root),
            "node": self.scope.node,
            "containerId": self.scope.container_id,
            "nodeUid": self.scope.node_uid,
            "namespaceUid": self.scope.namespace_uid,
        }
        self.opened = {
            "fixture": self.scope.name,
            "outcome": "committed",
            "artifactDigest": "sha256:" + "d" * 64,
            "operation": str(UUID(int=3)),
        }
        self.terminated = {**self.opened, "operation": str(UUID(int=4)), "outcome": "terminated"}
        self.volume = {
            "Name": "a" * 64,
            "Driver": "local",
            "Scope": "local",
            "Labels": {"com.docker.volume.anonymous": ""},
            "CreatedAt": "2026-12-17T00:00:00Z",
        }
        self.seal("scope.json", self.scope_record)
        self.seal("first-open-terminal-receipt.json", self.opened)
        self.seal("first-open-termination-receipt.json", self.terminated)

    def seal(self, name, value):
        path = self.root / name
        path.write_text(json.dumps(value))
        path.chmod(0o600)

    def test_before_open_diagnostic_is_separate_from_authenticated_owner_lifecycle(self):
        finish = self.runner["finish_installed_smoke"]
        smoke = Path(__file__).resolve().parents[2] / "smoke"
        with patch.object(sys, "path", [str(smoke), *sys.path]):
            smoke_world = importlib.import_module("kind_smoke_world_hold")
            coordination = importlib.import_module("kind_login_coordination_hold")
            ingress = importlib.import_module("kind_smoke_ingress")
            with (
                patch.object(ingress, "selected_pod", side_effect=lambda _scope, name: name),
                patch.object(self.scope_module.RetainedPod, "read", return_value=Mock(uid="retained-game-session")),
                patch.object(self.scope_module, "port_forward", return_value=nullcontext(Mock(port=6379))),
                patch.object(coordination, "private_coordination_socket", return_value=nullcontext(Mock())),
            ):
                for outcome in ("empty", "visible", "receiver-mismatch", "upstream-refusal"):
                    with self.subTest(outcome=outcome):
                        self._check_before_open_diagnostic(finish, smoke_world, outcome)

    def _check_before_open_diagnostic(self, finish, smoke_world, outcome):
        for name in ("first-open-terminal-receipt.json", "first-open-termination-receipt.json",
                     "smoke-cleanup-intent.json", "smoke-cleanup-receipt.json"):
            (self.root / name).unlink(missing_ok=True)
        self.seal("authored-source-owner-receipt.json", {"sourceEvidence": {
            "tenantSlug": "fixture", "worldSlug": "exact-world",
        }})
        events = []

        def probe(scope, pod, plan, *, timeout):
            events.append("WORLDS")
            self.assertIs(scope, self.scope)
            self.assertEqual(pod.uid, "retained-game-session")
            self.assertEqual(plan, [("WORLDS", ["OK WORLDS"], "WORLDS")])
            self.assertEqual(timeout, 10)
            self.assertFalse((self.root / "first-open-terminal-receipt.json").exists())
            if outcome == "receiver-mismatch":
                raise ValueError("Installed Smoke observed a different current Pod")
            if outcome == "upstream-refusal":
                smoke = importlib.import_module("smoke_common")
                smoke.raise_for_explicit_failure(
                    "ERROR UNAVAILABLE private-fixture-sentinel",
                    ("ERROR ",),
                    ["OK WORLDS"],
                    True,
                    None,
                )
            return ["OK WORLDS"] if outcome == "empty" else ["OK WORLDS fixture/exact-world"]

        def hold(_repo, _root, *, after_terminal, **_scope):
            events.append("OPEN")
            self.seal("first-open-terminal-receipt.json", self.opened)
            after_terminal(self.opened)
            self.seal("first-open-termination-receipt.json", self.terminated)

        def disposed(_scope, _volume):
            events.append("authenticated-cleanup")

        def log(line, **_kwargs):
            self.assertNotIn("private-fixture-sentinel", line)
            if line.endswith(": TransientUpstreamSmokeFailure"):
                self.assertEqual(line, "Unqualified before-first-OPEN diagnostic unavailable: TransientUpstreamSmokeFailure")
                events.append("diagnostic-refusal")
            if line.startswith("Unqualified installed before-first-OPEN diagnostic: "):
                self.assertTrue((self.root / "smoke-cleanup-receipt.json").exists())
                self.assertIn('"world": "fixture/exact-world"', line)
                events.append("diagnostic-success")

        with (
            patch.dict(finish.__globals__, {
                "pods_ready": Mock(), "wait_for": Mock(), "fixture_websocket_probe": probe,
                "prove_held_clients": lambda *_args: events.append("held-clients"), "print": log,
            }),
            patch.object(smoke_world, "hold_installed_world", side_effect=hold),
            patch.object(self.scope_module, "capture_cleanup_volume", return_value=self.volume),
            patch.object(self.scope_module, "delete_completed_smoke_scope"),
            patch.object(self.scope_module, "verify_smoke_scope_disposed", side_effect=disposed),
        ):
            finish(Path("/fixture"), self.scope, Mock(), Mock())

        expected = ["WORLDS", "OPEN", "held-clients", "authenticated-cleanup"]
        if outcome == "empty":
            expected.append("diagnostic-success")
        if outcome == "upstream-refusal":
            expected.insert(1, "diagnostic-refusal")
        self.assertEqual(events, expected)

    def test_cleanup_retry_reuses_durable_exact_intent_after_partial_failure(self):
        intent = self.root / "smoke-cleanup-intent.json"
        receipt = self.root / "smoke-cleanup-receipt.json"

        def fail_after_observing_intent(scope, volume):
            self.assertEqual(scope, self.scope_record)
            self.assertEqual(volume, self.volume)
            self.assertEqual(
                json.loads(intent.read_text()),
                {
                    "scope": self.scope_record,
                    "firstOpen": self.opened,
                    "world": self.terminated,
                    "volume": self.volume,
                },
            )
            raise subprocess.CalledProcessError(1, ["docker", "container", "rm"])

        with (
            patch.object(self.scope_module, "capture_cleanup_volume", return_value=self.volume) as capture,
            patch.object(self.scope_module, "delete_completed_smoke_scope", side_effect=fail_after_observing_intent),
            self.assertRaises(subprocess.CalledProcessError),
        ):
            self.runner["complete_cleanup"](self.root, live_scope=self.scope)
        capture.assert_called_once_with(self.scope_record)
        self.assertTrue(intent.is_file())
        self.assertFalse(receipt.exists())
        retained_intent = intent.read_bytes()

        with (
            patch.object(self.scope_module, "capture_cleanup_volume") as capture,
            patch.object(self.scope_module, "delete_completed_smoke_scope") as delete,
            patch.object(self.scope_module, "verify_smoke_scope_disposed") as verify,
        ):
            self.runner["complete_cleanup"](self.root)
            self.runner["verify_cleanup"](self.root)
        capture.assert_not_called()
        delete.assert_called_once_with(self.scope_record, self.volume)
        self.assertEqual(verify.call_count, 2)
        verify.assert_called_with(self.scope_record, self.volume)
        self.assertEqual(intent.read_bytes(), retained_intent)
        self.assertEqual(
            json.loads(receipt.read_text()),
            {
                "world": self.terminated,
                "node": self.scope.node,
                "container": self.scope.container_id,
                "disposed": True,
            },
        )

    def test_recovery_cannot_recreate_the_original_cleanup_authority(self):
        with (
            patch.object(self.scope_module, "capture_cleanup_volume") as capture,
            patch.object(self.scope_module, "delete_completed_smoke_scope") as delete,
            self.assertRaisesRegex(ValueError, "retained cleanup-only intent"),
        ):
            self.runner["complete_cleanup"](self.root)
        capture.assert_not_called()
        delete.assert_not_called()

    def test_recovery_refuses_a_different_termination(self):
        self.seal(
            "smoke-cleanup-intent.json",
            {
                "scope": self.scope_record,
                "firstOpen": self.opened,
                "world": self.terminated,
                "volume": self.volume,
            },
        )
        self.seal("first-open-termination-receipt.json", {**self.terminated, "operation": str(UUID(int=5))})
        with (
            patch.object(self.scope_module, "delete_completed_smoke_scope") as delete,
            self.assertRaisesRegex(ValueError, "cleanup intent differs"),
        ):
            self.runner["complete_cleanup"](self.root)
        delete.assert_not_called()

    def test_physical_recovery_removes_a_residual_volume_after_partial_node_delete(self):
        docker_scope = self.scope_module
        node = {"Mounts": [{"Type": "volume", "Destination": "/var", "Name": self.volume["Name"]}]}
        with (
            patch.object(docker_scope, "_cleanup_node", side_effect=[node, None, None]),
            patch.object(docker_scope, "_read_cleanup_volume", side_effect=[self.volume, self.volume, None]),
            patch.object(
                docker_scope.subprocess,
                "run",
                side_effect=[
                    subprocess.CalledProcessError(1, ["docker", "container", "rm"]),
                    None,
                ],
            ) as remove,
        ):
            docker_scope.delete_completed_smoke_scope(self.scope_record, self.volume)
            docker_scope.verify_smoke_scope_disposed(self.scope_record, self.volume)
        self.assertEqual(
            [entry.args[0][-5:] for entry in remove.call_args_list[:1]],
            [("container", "rm", "--force", "--volumes", self.scope.container_id)],
        )
        self.assertEqual(remove.call_args_list[1].args[0][-3:], ("volume", "rm", self.volume["Name"]))

    def test_physical_recovery_refuses_a_replacement_node_or_volume(self):
        docker_scope = self.scope_module
        with (
            patch.object(docker_scope, "_docker_names", side_effect=[[], ["b" * 64], ["b" * 64]]),
            patch.object(docker_scope.subprocess, "run") as remove,
            self.assertRaisesRegex(RuntimeError, "conflicting native node"),
        ):
            docker_scope.delete_completed_smoke_scope(self.scope_record, self.volume)
        remove.assert_not_called()

        wrong_volume = {**self.volume, "CreatedAt": "2026-12-17T01:00:00Z"}
        with (
            patch.object(docker_scope, "_cleanup_node", return_value=None),
            patch.object(docker_scope, "_read_cleanup_volume", return_value=wrong_volume),
            patch.object(docker_scope.subprocess, "run") as remove,
            self.assertRaisesRegex(RuntimeError, "lost the exact anonymous volume"),
        ):
            docker_scope.delete_completed_smoke_scope(self.scope_record, self.volume)
        remove.assert_not_called()


class PostOpenStageDiagnosticTest(unittest.TestCase):
    def test_outcomes_do_not_expose_exceptions_or_claim_completion(self):
        import kind_installed_play_manifest as installed

        with (
            patch.object(installed.time, "monotonic_ns", side_effect=(1_000_000, 3_000_000, 4_000_000, 9_000_000)),
            patch("builtins.print") as output,
        ):
            with installed._post_open_stage("post-client-custody"):
                pass
            with (
                self.assertRaisesRegex(ValueError, "private-fixture-sentinel"),
                installed._post_open_stage("native-termination-before-receiver-join"),
            ):
                raise ValueError("private-fixture-sentinel")
        self.assertEqual([record.args[0] for record in output.call_args_list], [
            "Installed post-OPEN stage=post-client-custody outcome=returned elapsed_ms=2",
            "Installed post-OPEN stage=native-termination-before-receiver-join outcome=raised elapsed_ms=5",
        ])


class NativeCurrentReadDeadlineTest(unittest.TestCase):
    def test_scoped_kubectl_read_caps_and_refuses_prelaunch_at_expiry(self):
        import kind_serial_hold

        installed_smoke = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
            world = importlib.import_module("kind_smoke_world_hold")
        kube = ["kubectl", "--request-timeout=8s"]

        def serve(_connection, *, idle_seconds):
            self.assertEqual(3, idle_seconds)
            return world._read_current_resource_list(kube, ("pods",))

        with (
            patch.object(kind_serial_hold.time, "monotonic", side_effect=(7, 10)),
            patch.object(world.subprocess, "check_output", return_value=b'{"items": []}') as invoke,
        ):
            self.assertEqual(
                world._read_current_resource_list(kube, ("pods",)), {"items": []},
            )
            kind_serial_hold._serve_current(Mock(serve=serve), None, 3, 10)
            with self.assertRaises(kind_serial_hold.TerminalHoldUnavailable):
                kind_serial_hold._serve_current(Mock(serve=serve), None, 3, 10)
            self.assertEqual([c.kwargs["timeout"] for c in invoke.call_args_list], [15, 3])
            self.assertEqual(invoke.call_args.args[0], [
                "kubectl", "--request-timeout=3000ms", "get", "pods", "-o", "json",
            ])
            self.assertEqual(kind_serial_hold.current_read_seconds(15), 15)


    def test_owned_content_and_socket_reads_recompute_remaining_budget(self):
        import kind_serial_hold

        installed_smoke = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
            world = importlib.import_module("kind_smoke_world_hold")
        commands = (
            ["docker", "exec", "fixture-node", "ctr", "content", "get", "manifest"],
            ["docker", "exec", "fixture-node", "stat", "/fixture/socket"],
            ["kubectl", "exec", "fixture-pod", "--", "id", "-u"],
        )
        outputs = []

        def serve(_connection, *, idle_seconds):
            for command in commands:
                outputs.append(world._read_owned_content(command))

        with (
            patch.object(kind_serial_hold.time, "monotonic", side_effect=(7, 9, 10)),
            patch.object(world.subprocess, "check_output", side_effect=(b"manifest", b"socket", b"preflight")) as run,
        ):
            with self.assertRaises(kind_serial_hold.TerminalHoldUnavailable):
                kind_serial_hold._serve_current(Mock(serve=serve), None, 2, 10)
            self.assertEqual(outputs, [b"manifest", b"socket"])
            self.assertEqual(world._read_owned_content(commands[2]), b"preflight")
            self.assertEqual(run.call_count, 3)
            for call, command, timeout in zip(run.call_args_list, commands, (3, 1, 15), strict=True):
                self.assertEqual(call.args, (command,))
                self.assertEqual(call.kwargs, {"timeout": timeout})

    def test_exact_fence_object_uses_remaining_and_refuses_before_launch(self):
        import kind_serial_hold

        installed_smoke = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
            world = importlib.import_module("kind_smoke_world_hold")
        kube = ["kubectl", "-n", "dev", "--request-timeout=8s"]
        selector = ("validatingadmissionpolicy", "exact-fixture-fence")

        def serve(_connection, *, idle_seconds):
            return world._read_current_resource_list(kube, selector)

        with (
            patch.object(kind_serial_hold.time, "monotonic", side_effect=(8, 10)),
            patch.object(world.subprocess, "check_output", return_value=b'{"kind":"ValidatingAdmissionPolicy"}') as run,
        ):
            kind_serial_hold._serve_current(Mock(serve=serve), None, 2, 10)
            with self.assertRaises(kind_serial_hold.TerminalHoldUnavailable):
                kind_serial_hold._serve_current(Mock(serve=serve), None, 2, 10)
            run.assert_called_once_with([
                "kubectl", "-n", "dev", "--request-timeout=2000ms", "get", *selector, "-o", "json",
            ], timeout=2)

    def test_scoped_mounted_digest_preserves_input_and_uses_remaining(self):
        import kind_serial_hold

        installed_smoke = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
            world = importlib.import_module("kind_smoke_world_hold")
        argv = ["docker", "exec", "fixture-node", "sha256sum", "/fixture/config"]
        expected = b"fixture digest"
        calls = []

        def serve(_connection, *, idle_seconds):
            self.assertEqual(2, idle_seconds)
            calls.append(world._read_owned_content(argv))

        with (
            patch.object(kind_serial_hold.time, "monotonic", side_effect=(8, 10)),
            patch.object(world.subprocess, "check_output", return_value=expected) as invoke,
        ):
            kind_serial_hold._serve_current(Mock(serve=serve), None, 2, 10)
            with self.assertRaises(kind_serial_hold.TerminalHoldUnavailable):
                kind_serial_hold._serve_current(Mock(serve=serve), None, 2, 10)
            invoke.assert_called_once_with(argv, timeout=2)
            self.assertEqual(calls, [expected])


if __name__ == "__main__":
    unittest.main()
