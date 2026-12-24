#!/usr/bin/env python3
"""Exercise exact retained bytes and the actual staged PLAY workload shapes."""

import importlib
import json
import os
import re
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
from threading import Barrier, Event
from unittest.mock import Mock, patch
from uuid import UUID

import yaml
from kind_account_api_projection import AccountApiProjectionStage, verify_account_api_projection_stage
from kind_application_custody import FixtureCustodyUnavailable, FixtureInstallationCustody
from kind_application_manifest import (
    RECEIVER_COMMAND,
    RECEIVER_IDENTITY_ENV,
    RECEIVER_MARKER,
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
    _verified_placement_cleanup,
    first_open_owner_families,
    read_committed_first_open,
    terminate_installed_first_open,
)
from kind_first_open_storage import (
    _ROLE_READBACK,
    FIRST_OPEN_ROLE_BOOTSTRAP,
    POSITIVE_JOIN_ROLE_GRANTS,
    first_open_storage_environment,
    require_first_open_game_session_storage,
    stage_first_open_game_session_storage,
)
from kind_fixed_demo_observers import FixedDemoObserverInput, stage_fixed_demo_observers
from kind_installed_play_manifest import (
    InstalledPlayManifest,
    PreboundClaim,
    _configure_world_late_pin,
    _inputs_for,
    _require_retained_fixture_active_profile,
    _stage_coordination_receivers,
    _uses_catalog_output_claim,
    _verify_catalog_bindings,
    _verify_coordination_data_claim_owners,
    _verify_no_catalog_capture_binding,
    build_installed_play_manifest,
    installed_coordination_receiver_environment,
    installed_fixture_websocket_environment,
    installed_signer_environment,
    serve_installed_play_fixture,
    stage_installed_fixture_websocket,
)
from kind_login_coordination_hold import HOLD_ENABLED, HOLD_SOCKET, SOCKET_DIRECTORY, SOCKET_PATH
from kind_receiver_deployments import (
    _STAGED_READINESS_PREFIX,
    CATALOG_OUTPUT_PATH,
    ReceiverDeploymentInput,
    catalog_capture_environment,
)
from kind_receiver_lineage import VerifiedGameSessionPod
from kind_shared_backing import CATALOG_OUTPUT_CLAIM, COORDINATION_HOLD_CLAIM
from kind_shared_backing import declarations as shared_backing_declarations
from kind_world_socket_backing import CLAIM_NAME, SOCKET_NAME, WORLD_SOCKET_DIR, WORLD_SOCKET_PATH, world_socket_backing


def _socket_test_directory():
    # AF_UNIX limits the encoded path, and CI TMPDIR can be deeply nested.
    # TemporaryDirectory still creates an exclusive private directory.
    return tempfile.TemporaryDirectory(prefix="fm-", dir="/tmp" if os.name == "posix" else None)


class FirstOpenTableReadbackTest(unittest.TestCase):
    def test_readback_requires_both_table_operations_from_the_authored_roster(self):
        granted = FIRST_OPEN_ROLE_BOOTSTRAP.split("GRANT INSERT, UPDATE ON\n", 1)[1].split(
            "\nTO game_session_first_open;", 1
        )[0]
        names = [entry.strip().removeprefix("game_session_service.") for entry in granted.split(",")]
        self.assertIn("gameplay_admission_pointer_event", names)
        expected_values = ", ".join(f"('{name}')" for name in names)
        self.assertIn(f"writable(name) AS (VALUES {expected_values})", _ROLE_READBACK)
        positive_readback = (
            "SELECT FROM writable w\n"
            "        LEFT JOIN pg_namespace n ON n.nspname = 'game_session_service'\n"
            "        LEFT JOIN pg_class c ON c.relnamespace = n.oid AND c.relname = w.name\n"
            "        WHERE c.oid IS NULL\n"
            "            OR NOT has_table_privilege(c.oid, 'INSERT')\n"
            "            OR NOT has_table_privilege(c.oid, 'UPDATE')"
        )
        self.assertIn(positive_readback, _ROLE_READBACK)


class FirstOpenSequenceReadbackTest(unittest.TestCase):
    def test_sequence_readback_uses_the_authored_grant_allowlist(self):
        granted = FIRST_OPEN_ROLE_BOOTSTRAP.split("GRANT USAGE ON SEQUENCE\n", 1)[1].split(
            "\nTO game_session_first_open;", 1
        )[0]
        names = [entry.strip().removeprefix("game_session_service.") for entry in granted.split(",")]
        expected_values = ", ".join(f"('{name}')" for name in names)
        self.assertIn("gameplay_admission_pointer_id_seq", names)
        self.assertIn(f"allowed_sequence(name) AS (VALUES {expected_values})", _ROLE_READBACK)
        self.assertIn("s.relname = a.name AND has_sequence_privilege(s.oid, 'USAGE')", _ROLE_READBACK)
        self.assertIn("has_sequence_privilege(s.oid, 'UPDATE')", _ROLE_READBACK)

    def test_sequence_readback_does_not_accept_a_failed_owner_verdict(self):
        read = Mock(return_value="t")
        require_first_open_game_session_storage(read)
        self.assertEqual(read.call_args.args[:2], ("game-session-service", _ROLE_READBACK))
        for unavailable in ("f", ""):
            with self.subTest(unavailable=unavailable):
                read.return_value = unavailable
                with self.assertRaisesRegex(ValueError, "first-OPEN SQL boundary"):
                    require_first_open_game_session_storage(read)


class RetainedEnvironmentInputsTest(unittest.TestCase):
    def test_secret_and_config_map_are_retained_environment_inputs(self):
        spec = {"containers": [{
            "envFrom": [
                {"secretRef": {"name": "backing-secret"}},
                {"configMapRef": {"name": "backing-config"}},
            ],
        }]}
        self.assertEqual(list(_inputs_for(spec)), [
            ("Secret", "backing-secret"), ("ConfigMap", "backing-config"),
        ])


class NoCatalogCaptureBindingTest(unittest.TestCase):
    def test_accepts_empty_configurations(self):
        _verify_no_catalog_capture_binding({"inputBindings": {"configurations": []}})

    def test_accepts_a_separate_source_only_configuration(self):
        _verify_no_catalog_capture_binding({
            "inputBindings": {"configurations": [{"name": "run-owned-runtime-family-catalog-source"}]},
        })

    def test_refuses_the_reserved_capture_configuration(self):
        with self.assertRaisesRegex(
            ValueError, "catalog capture binding requires an applied capture request",
        ):
            _verify_no_catalog_capture_binding({
                "inputBindings": {
                    "configurations": [{"name": "run-owned-runtime-family-catalog-capture"}],
                },
            })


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
        retained = [
            world_pv,
            world_claim,
            {"apiVersion": "v1", "kind": "ServiceAccount",
             "metadata": {"name": "account-service", "namespace": namespace}},
        ]
        for claim in storage:
            name = claim["metadata"]["name"]
            claim["spec"]["volumeName"] = f"dev-{name}"
            volume = json.loads(json.dumps(world_pv))
            volume["metadata"]["name"] = f"dev-{name}"
            volume["spec"]["claimRef"]["name"] = name
            volume["spec"]["local"]["path"] = f"/local/{name}"
            retained.extend([volume, claim])
        data_objects = [obj for obj in base if obj["kind"] == "Pod" and obj["metadata"]["name"] in data]
        dependencies = {ref for pod in data_objects for ref in _inputs_for(pod["spec"])}
        data_objects.extend(
            obj for obj in base
            if obj["kind"] in {"Secret", "ConfigMap"}
            and (obj["kind"], obj["metadata"]["name"]) in dependencies
        )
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
            if workload == "game-session-service":
                config = {
                    "algorithm": "RS256", "jwksUri": "https://fixture.invalid/jwks",
                    "maxCacheAgeSeconds": 60,
                    "profiles": [{"tokenProfile": "game-session-account-delegation", "audience": "account-service"}],
                }
                entries[0] = {**entries[0], "value": json.dumps(config, sort_keys=True, separators=(",", ":"))}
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
        with self.assertRaisesRegex(ValueError, "differs from the pinned launcher environment"):
            build_installed_play_manifest(**arguments)
        arguments["account_signer_reader_gid"] = 27001
        game_pin = pins["game-session-service"]
        for value in (game_pin.literal_env[0]["value"].replace('"maxCacheAgeSeconds":60', '"maxCacheAgeSeconds":30'),
                      "/app/fixture.json"):
            entries = [{**game_pin.literal_env[0], "value": value}, *game_pin.literal_env[1:]]
            digest = sha256(json.dumps(entries, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
            invalid_receivers = {**pins, "game-session-service": replace(
                game_pin, literal_env=entries, literal_env_sha256=digest,
            )}
            with self.assertRaisesRegex(ValueError, "verifier cache must match the inventory policy"):
                build_installed_play_manifest(**{**arguments, "receiver_inputs": invalid_receivers})
        account = pins["account-service"]
        literals = [*account.literal_env, {"name": "SPRING_PROFILES_INCLUDE_0", "value": "local-fixture"}]
        alternate = replace(
            account, literal_env=literals,
            literal_env_sha256=sha256(json.dumps(literals, sort_keys=True, separators=(",", ":")).encode()).hexdigest(),
        )
        with self.assertRaisesRegex(ValueError, "account-service installed signer requires its exact authored"):
            build_installed_play_manifest(**{
                **arguments, "receiver_inputs": {**pins, "account-service": alternate},
            })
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
        self.assertEqual(receivers["account-service"]["securityContext"]["fsGroup"], 27001)
        account = receivers["account-service"]
        signer_mount, = [item for item in account["containers"][0]["volumeMounts"]
                         if item["mountPath"] == "/var/run/secrets/firemud/jwt"]
        signer_volume, = [item for item in account["volumes"] if item["name"] == signer_mount["name"]]
        self.assertIs(signer_mount["readOnly"], True)
        self.assertIs(signer_volume["persistentVolumeClaim"]["readOnly"], True)
        source_volume, = [item for item in inputs["podVolumes"]["account-service"]
                          if item["name"] == signer_mount["name"]]
        self.assertEqual(
            signer_volume["persistentVolumeClaim"]["claimName"], source_volume["persistentVolumeClaim"]["claimName"],
        )
        self.assertNotIn("readOnly", source_volume["persistentVolumeClaim"])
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

        request = UUID("c4c43eb3-7359-473f-880c-166192a8c922")
        catalog_pv, catalog_claim = shared_backing_declarations("dev", "node", catalog_output=True)[-1]
        game = pins["game-session-service"]
        capture = catalog_capture_environment(request)
        entries = [*game.literal_env, *(entry for entry in capture if entry not in game.literal_env)]
        combined = dict(
            arguments,
            retained_stages=(*arguments["retained_stages"],
                            yaml.safe_dump_all((catalog_pv, catalog_claim), explicit_start=True).encode()),
            prebound_claims={**arguments["prebound_claims"], CATALOG_OUTPUT_CLAIM: PreboundClaim(
                catalog_pv["metadata"]["name"], "catalog-pv-uid", "catalog-claim-uid", "node-uid",
            )},
            receiver_inputs={**pins, "game-session-service": replace(
                game, literal_env=entries,
                literal_env_sha256=sha256(json.dumps(entries, sort_keys=True, separators=(",", ":")).encode()).hexdigest(),
            )},
            catalog_capture_request_id=request, world_socket_owner_uid=10001, catalog_writer_uid=10001,
        )
        staged = build_installed_play_manifest(**combined)
        game_spec = yaml.safe_load(staged.workload_stages["game-session-service"])["spec"]["template"]["spec"]
        game_env = game_spec["containers"][0]["env"]
        self.assertTrue(all(entry in game_env for entry in capture))
        self.assertIn({"name": "SPRING_PROFILES_ACTIVE", "value": "installed-play-kind"}, game_env)
        self.assertTrue(_uses_catalog_output_claim(game_spec))
        with self.assertRaisesRegex(ValueError, "fixture-only Spring profiles"):
            build_installed_play_manifest(**{
                key: value for key, value in combined.items()
                if key not in {"signer_capability", "account_leaf_spki_sha256", "account_signer_reader_gid"}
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

        competing = self.retained_postgres_with_claim(COORDINATION_HOLD_CLAIM, arguments["retained_stages"])
        with self.assertRaisesRegex(ValueError, "Only the staged Game Session"):
            build_installed_play_manifest(
                **dict(arguments, retained_stages=competing["retained_stages"]), coordination_socket_owner_uid=999,
            )

    def test_coordination_claim_requires_its_selected_owner(self):
        competing = self.retained_postgres_with_claim(COORDINATION_HOLD_CLAIM)
        pv, claim = shared_backing_declarations("dev", "node", coordination_hold=True)[-1]
        competing["retained_stages"] += (yaml.safe_dump_all((pv, claim), explicit_start=True).encode(),)
        competing["prebound_claims"] = {
            **competing["prebound_claims"],
            COORDINATION_HOLD_CLAIM: PreboundClaim(pv["metadata"]["name"], "hold-pv", "hold-claim", "node-uid"),
        }
        with self.assertRaisesRegex(ValueError, "Unexpected Coordination socket backing without its selected owner UID"):
            build_installed_play_manifest(**competing)

    def test_coordination_data_claims_have_one_exact_owner(self):
        def workload(kind, name, *claims):
            spec = {"containers": [{}], "volumes": [
                {"persistentVolumeClaim": {"claimName": claim}} for claim in claims
            ]}
            if kind == "Deployment":
                spec = {"template": {"spec": spec}}
            return {"kind": kind, "metadata": {"name": name}, "spec": spec}

        primary = workload("Pod", "redis-coord", "redis-coord-data")
        replica = workload("Pod", "redis-coord-replica", "redis-coord-replica-data")
        duplicate = workload("Pod", "redis-coord", "redis-coord-data", "redis-coord-data")
        wrong = workload("Deployment", "test-workload", "redis-coord-replica-data")
        _verify_coordination_data_claim_owners((primary, replica), transport_enabled=True)
        for invalid in ((primary,), (duplicate, replica), (primary, replica, wrong)):
            with self.subTest(invalid=invalid), self.assertRaisesRegex(ValueError, "one exact Redis Pod owner"):
                _verify_coordination_data_claim_owners(invalid, transport_enabled=True)

        def unused():
            raise AssertionError("disabled qualification must not inspect workloads")
            yield
        _verify_coordination_data_claim_owners(unused(), transport_enabled=False)

    def test_coordination_data_pair_requires_distinct_exact_retained_stages(self):
        transport = _coordination_transport()
        namespace = self.arguments["namespace"]
        node = self.arguments["node"]
        left, right = coordination_backing(namespace, node)
        self.assertNotEqual(left[0]["spec"]["local"]["path"], right[0]["spec"]["local"]["path"])
        resources = coordination_data_resources(namespace, transport)
        pods = {obj["metadata"]["name"]: obj for obj in resources if obj["kind"] == "Pod"}
        primary, replica = pods["redis-coord"], pods["redis-coord-replica"]
        self.assertEqual(primary["spec"]["containers"][0]["ports"][0]["name"], "tcp-6380")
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
        workload_documents = [obj for obj in objects if obj["kind"] in {"Deployment", "Pod"}]
        self.assertCountEqual(
            [obj["metadata"]["name"] for obj in workload_documents], self.arguments["mapping"]["workloads"].keys(),
        )
        workloads = {obj["metadata"]["name"]: obj for obj in workload_documents}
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

    def test_account_service_account_must_already_be_retained(self):
        first, *following = self.arguments["retained_stages"]
        absent = yaml.safe_dump_all(
            [obj for obj in yaml.safe_load_all(first) if obj["kind"] != "ServiceAccount"], explicit_start=True,
        ).encode()
        with self.assertRaisesRegex(ValueError, "ServiceAccount in the already-applied retained stages"):
            build_installed_play_manifest(**dict(self.arguments, retained_stages=(absent, *following)))
        manifest = build_installed_play_manifest(**self.arguments)
        self.assertFalse(any(obj["kind"] == "ServiceAccount" for obj in yaml.safe_load_all(manifest.input_stage)))

    def test_assembly_rejects_duplicate_mapping_keys_in_retained_stages(self):
        stages = self.arguments["retained_stages"]
        duplicate = stages[0].replace(b"apiVersion: v1\n", b"apiVersion: v1\napiVersion: v1\n", 1)
        self.assertNotEqual(stages[0], duplicate)
        with self.assertRaisesRegex(ValueError, "duplicate YAML mapping key: apiVersion"):
            build_installed_play_manifest(**{**self.arguments, "retained_stages": (duplicate, *stages[1:])})

    def test_account_projection_verifies_the_full_rendered_pod_roster(self):
        with patch(
            "kind_installed_play_manifest.verify_account_api_projection_stage", wraps=verify_account_api_projection_stage,
        ) as verify:
            build_installed_play_manifest(**self.arguments)
        roster = verify.call_args.args[0]
        self.assertCountEqual(
            [pod["metadata"]["name"] for pod in roster],
            self.arguments["mapping"]["workloads"].keys(),
        )

    def test_retained_postgres_claim_requires_witness(self):
        first, workloads = self.arguments["retained_stages"]
        objects = list(yaml.safe_load_all(workloads))
        postgres = next(obj for obj in objects if obj["kind"] == "Pod" and obj["metadata"]["name"] == "postgres")
        postgres["spec"]["volumes"].append({
            "name": "fixture-extra-data", "persistentVolumeClaim": {"claimName": "fixture-extra-data"},
        })
        changed = yaml.safe_dump_all(objects, explicit_start=True).encode()
        with self.assertRaisesRegex(ValueError, "postgres retained storage requires an exact prebound claim witness"):
            build_installed_play_manifest(**dict(self.arguments, retained_stages=(first, changed)))

    def test_world_late_pin_preserves_default_only_without_active_selector(self):
        flag = {"FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED": "true"}
        for overrides, expected in (
            ({"SPRING_PROFILES_DEFAULT": "local-fixture"}, ["run-owned-kind-world-installation", "local-fixture"]),
            ({"SPRING_PROFILES_DEFAULT_0": "local-fixture"}, ["run-owned-kind-world-installation", "local-fixture"]),
            ({"SPRING_PROFILES_DEFAULT": "local-fixture", "SPRING_PROFILES_ACTIVE": "local-fixture"},
             "run-owned-kind-world-installation"),
        ):
            with self.subTest(overrides=overrides):
                container = {}
                _configure_world_late_pin(container, {"stringData": flag | overrides})
                profiles = json.loads(container["env"][0]["value"])["spring"]["profiles"]
                self.assertEqual(profiles["include"], expected)

    def test_game_session_capture_requires_authored_active_fixture_profile_in_pin(self):
        fallback = {"name": "SPRING_PROFILES_DEFAULT", "value": "local-fixture"}
        for key in ("SPRING_PROFILES_ACTIVE", "spring.profiles.active", "spring_profiles_active"):
            for selected, wrong in (("local-fixture", "default"), ("default", "local-fixture")):
                authored = {key: selected, fallback["name"]: fallback["value"]}
                entry = {"name": "SPRING_PROFILES_ACTIVE", "value": selected}
                with self.subTest(key=key, selected=selected):
                    _require_retained_fixture_active_profile(authored, [entry, fallback])
                    for spelling in ("SPRINGPROFILES_ACTIVE", "SPRINGPROFILESACTIVE"):
                        with self.assertRaisesRegex(ValueError, "active selector in its pin"):
                            _require_retained_fixture_active_profile(authored, [entry | {"name": spelling}, fallback])
                    with self.assertRaisesRegex(ValueError, "active selector in its pin"):
                        _require_retained_fixture_active_profile(authored, [fallback])
                    with self.assertRaisesRegex(ValueError, "active selector in its pin"):
                        _require_retained_fixture_active_profile(authored, [entry | {"value": wrong}, fallback])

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

    def test_seal_requires_both_late_config_maps_without_changing_initial_render(self):
        manifest = build_installed_play_manifest(**self.arguments)
        self.assertEqual(manifest.late_config_maps, (("dev", RECEIVER_MARKER), ("dev", "api-trust")))
        order = (manifest.input_stage, *manifest.workload_stages.values())
        self.assertEqual(manifest.rendered_bytes(order), b"".join((*manifest.retained_stages, *order)))

        inventory = runpy.run_path(str(Path(__file__).resolve().parents[2] / "deploy/runtime-installation-inventory.py"))

        def check(*stages):
            return manifest.sealing_bytes(
                stages, loader=inventory["ClosedLoader"], limit=inventory["MAX_MANIFEST_BYTES"],
            )

        def config_map(name, namespace="dev"):
            return (
                f"---\napiVersion: v1\nkind: ConfigMap\nmetadata: {{name: {name}, namespace: {namespace}}}\n"
                "# owner-published bytes\nimmutable: true\ndata: {value: unchanged}\n"
            ).encode()

        startup = config_map(RECEIVER_MARKER)
        trust = config_map("api-trust")
        for stages, missing in (
            (order, RECEIVER_MARKER),
            ((*order, startup), "api-trust"),
            ((*order, trust), RECEIVER_MARKER),
        ):
            with (
                self.subTest(missing=missing),
                self.assertRaisesRegex(ValueError, f"missing required late.*{missing}"),
            ):
                check(*stages)
        for config, other, receiver in (
            (startup, trust, "game-session-service"),
            (trust, startup, "account-service"),
        ):
            position = order.index(manifest.workload_stages[receiver])
            with self.subTest(receiver=receiver), self.assertRaisesRegex(ValueError, f"must follow {receiver}"):
                check(*order[:position], config, *order[position:], other)
        with self.assertRaisesRegex(ValueError, "repeats required late ConfigMap.*api-trust"):
            check(*order, startup, trust, trust)
        with self.assertRaisesRegex(ValueError, "outside the declared roster"):
            check(*order, startup, config_map("api-trust", "other"))
        unrelated = b"---\napiVersion: v1\nkind: Pod\nmetadata: {name: inert, namespace: dev}\n"
        with self.assertRaisesRegex(ValueError, "Only declared owner ConfigMaps"):
            check(*order, startup, trust + unrelated)
        applied = (*order, trust, startup)
        raw = b"".join((*manifest.retained_stages, *applied))
        self.assertEqual(check(*applied), raw)

        # Exercise the serving entry point without opening a socket or publishing a pin.
        producer = Mock(side_effect=lambda applied_bytes, _declarations: json.dumps({
            "environment": "local-dev",
            "namespace": "dev",
            "manifest_sha256": sha256(applied_bytes).hexdigest(),
            "inputBindings": {"configurations": []},
            "members": [{"ownership": "RUNTIME_OWNER", "families": []}],
        }).encode())
        callbacks = {"verify_installation": Mock(), "read_first_open_sql": Mock()}
        custody = Mock()
        socket_path = Path(WORLD_SOCKET_PATH)

        def serve(stages):
            return serve_installed_play_fixture(
                custody, manifest, stages, b"fixture declarations", socket_path=socket_path,
                operation_id=UUID("11111111-1111-4111-8111-111111111111"), **callbacks,
            )

        with (
            patch("kind_installed_play_manifest._inventory_producer", return_value={**inventory, "produce": producer}),
            patch("kind_installed_play_manifest.serve_late_pinned_installation") as hold,
        ):
            for stages, missing in (
                ((*order, trust), RECEIVER_MARKER),
                ((*order, startup), "api-trust"),
            ):
                with (
                    self.subTest(serving_missing=missing),
                    self.assertRaisesRegex(ValueError, f"missing required late.*{missing}"),
                ):
                    serve(stages)
            producer.assert_not_called()
            hold.assert_not_called()
            self.assertIs(serve(applied), hold.return_value)
            producer.assert_called_once_with(raw, b"fixture declarations")
            hold.assert_called_once()
            callbacks["read_first_open_sql"].assert_not_called()
            served = hold.call_args.args[2]
            self.assertEqual(json.loads(served)["manifest_sha256"], sha256(raw).hexdigest())
            self.assertEqual(hold.call_args.kwargs["digest"], "sha256:" + sha256(served).hexdigest())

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
        self.assertIs(world_config["spring"]["grpc"]["server"]["ssl"]["enabled"], True)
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
        competing = self.retained_postgres_with_claim(CATALOG_OUTPUT_CLAIM, retained)
        with self.assertRaisesRegex(ValueError, "postgres.*exclusive Game Session catalog output claim"):
            build_installed_play_manifest(
                **dict(competing, prebound_claims=claims, receiver_inputs=receivers),
                catalog_capture_request_id=request, world_socket_owner_uid=10001, catalog_writer_uid=10001,
            )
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
                "database": "firemud", "databaseId": 10, "sqlSchema": "public", "schemaId": 20,
                "schemaOwnerId": 30, "login": "observer", "loginId": 40, "relationIds": {"example": 50},
            }).encode()
            observers[name] = FixedDemoObserverInput(
                raw, {
                    **{filename: f"{name}:{filename}:unit-test-data" for filename in ("ca.crt", "client.crt", "client.key")},
                    "password": ("a" if name == "automation-scripting-service" else "s") * 32,
                },
            )
        automation = observers["automation-scripting-service"]
        missing = json.loads(automation.binding)
        del missing["databaseId"]
        with self.assertRaisesRegex(ValueError, "binding does not match"):
            build_installed_play_manifest(**arguments, fixed_demo_observers={
                **observers, "automation-scripting-service": replace(automation, binding=json.dumps(missing).encode()),
            })
        social = observers["social-groups-service"]
        with self.assertRaisesRegex(ValueError, "observer startup grammar"):
            build_installed_play_manifest(**arguments, fixed_demo_observers={
                **observers, "social-groups-service": replace(
                    social, private_files={**social.private_files, "password": "p" * 32 + "\n"},
                ),
            })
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
            secret = staged_inputs["Secret", f"{name}-fixed-demo"]
            self.assertTrue(secret["immutable"])
            self.assertEqual(secret["stringData"], dict(source.private_files))
            private_volume, = [vol for vol in spec["volumes"] if vol["name"] == "private-inputs"]
            self.assertEqual(private_volume["secret"]["secretName"], f"{name}-fixed-demo")
            self.assertCountEqual(
                [mount["subPath"] for mount in container["volumeMounts"] if mount["name"] == "private-inputs"],
                source.private_files,
            )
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

    def retained_postgres_with_claim(self, claim_name, retained=None):
        stages = list(self.arguments["retained_stages"] if retained is None else retained)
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

    def test_declines_conflicting_world_installation_input(self):
        settings = {
            "FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED": "true",
            "SPRING_PROFILES_ACTIVE": "local-fixture",
        }
        container = {}
        _configure_world_late_pin(container, {"stringData": settings})
        self.assertEqual(container["env"][0]["name"], "SPRING_APPLICATION_JSON")
        settings["firemud.world.kind-installation.artifact-digest"] = "0" * 64
        with self.assertRaisesRegex(ValueError, "World late registration settings collide"):
            _configure_world_late_pin({}, {"stringData": settings})


class ProtectedPlayFixtureTest(unittest.TestCase):
    def test_placement_cleanup_read_pins_the_owner_hash_timezone(self):
        from kind_first_open_lifecycle import _READ_WORLD_PLACEMENT_CLEANUP
        self.assertTrue(_READ_WORLD_PLACEMENT_CLEANUP.lstrip().startswith("SET LOCAL TIME ZONE 'UTC';"))
        self.assertIn("to_jsonb(l)::text", _READ_WORLD_PLACEMENT_CLEANUP)

    def test_placement_cleanup_replay_matches_the_independent_owner_read(self):
        operation_id = str(UUID(int=71))
        for placed in (False, True):
            with self.subTest(placed=placed):
                location = {"operationId": operation_id, "locationRowDigest": "sha256:" + "a" * 64}
                operation = {
                    "operationId": operation_id, "requestDigest": "sha256:" + "b" * 64,
                    "resultDigest": "sha256:" + "c" * 64, "outcome": "APPLIED",
                }
                disposition = "RETAINED_FENCED_INITIAL_LOCATION" if placed else "ABSENT"
                location_evidence = {"disposition": disposition}
                if placed:
                    location_evidence.update(
                        location, requestDigest=operation["requestDigest"], resultDigest=operation["resultDigest"],
                    )
                ack = json.dumps({
                    "schema": "world-run-owned-fixed-preset-cleanup-ack/v2",
                    "characterLocation": location_evidence,
                }).encode()
                current = {
                    "ack": ack.hex(), "digest": "sha256:" + sha256(ack).hexdigest(),
                    "locations": [location] if placed else [], "operations": [operation] if placed else [],
                }
                self.assertEqual(_verified_placement_cleanup(json.dumps(current), ack.hex()), disposition)
                with self.assertRaisesRegex(ValueError, "acknowledgement bytes changed"):
                    _verified_placement_cleanup(json.dumps(current), b"different replay".hex())
                current["locations"] = [location, location]
                with self.assertRaisesRegex(ValueError, "unexpected location history"):
                    _verified_placement_cleanup(json.dumps(current), ack.hex())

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
        admission = {
            "runtime_version": 5, "pointer_version": 1,
            "admission_request": "run-owned-fixture-" + str(operation), "admission_digest": "b" * 64,
            "hold_id": str(operation), "hold_fence": str(request), "hold_binding_digest": digest,
            "admission_audit_event": 99,
        }
        read_sql = Mock(side_effect=(
            json.dumps(owner_identity), json.dumps(admission), "COMMITTED", "11", "22", ack.hex(), "4",
        ))
        execute_sql = Mock(side_effect=("t", "TERMINATING", "t", ack_digest, digest, "TERMINATED"))
        native = Mock()
        native.attach_mock(read_sql, "read")
        native.attach_mock(execute_sql, "write")
        current = Mock()
        self.assertEqual(terminate_installed_first_open(
            read_sql, execute_sql, current, operation_id=operation, digest=digest, termination_request_id=request,
        ), (str(request), digest, "terminated"))
        self.assertEqual([call.args[0] for call in execute_sql.call_args_list], [
            "game-session-service", "world-management-service", "game-session-service",
            "world-management-service", "world-management-service", "world-management-service",
        ])
        self.assertEqual(current.call_count, 26)
        # There is no script-pin write in the ordinary first-OPEN cleanup flow.
        # Game Session's acknowledgement is recorded separately from World cleanup.
        expected_writes = [
            "gs_begin_run_owned_fixture_draining",
            "world_begin_run_owned_fixture_termination",
            "gs_ack_run_owned_first_open_cleanup",
            "world_runtime_record_termination_owner_ack",
            "world_cleanup_run_owned_fixed_preset",
            "world_finish_run_owned_fixture_termination",
        ]
        for recorded, expected in zip(execute_sql.call_args_list, expected_writes, strict=True):
            self.assertIn(expected + "(", recorded.args[1])
        self.assertIn("'game-session-service'", execute_sql.call_args_list[3].args[1])
        record_ack, cleanup, finish, terminal = native.mock_calls[-4:]
        final_calls = (record_ack, cleanup, finish, terminal)
        self.assertEqual([call[0] for call in final_calls], ["write", "write", "write", "read"])
        self.assertEqual([call.args[0] for call in final_calls], ["world-management-service"] * 4)
        self.assertIn("world_fixture_termination_completion", terminal.args[1])
        hold_owner, hold_sql, hold_params = read_sql.call_args_list[2].args
        self.assertEqual(hold_owner, "world-management-service")
        self.assertIn("initial_admission_bind_hold", hold_sql)
        self.assertEqual({key: hold_params[key] for key in admission}, admission)
        execute_sql.reset_mock(side_effect=True)
        for receipt in ("", "PENDING", "ABORTED"):
            with self.subTest(receipt=receipt):
                no_proof = Mock(side_effect=(json.dumps(owner_identity), json.dumps(admission), receipt))
                with self.assertRaisesRegex(ValueError, "World has not settled|Required native world"):
                    terminate_installed_first_open(
                        no_proof, execute_sql, current,
                        operation_id=operation, digest=digest, termination_request_id=request,
                    )
                self.assertEqual(no_proof.call_count, 3)
                execute_sql.assert_not_called()
        with self.assertRaisesRegex(ValueError, "Required native world-management-service termination readback"):
            terminate_installed_first_open(
                Mock(return_value=""), execute_sql, current,
                operation_id=operation, digest=digest, termination_request_id=request,
            )
        execute_sql.assert_not_called()
        # Beginning termination does not authorize topology work without committed readback.
        execute_sql.reset_mock(side_effect=True)
        execute_sql.side_effect = ("t", "TERMINATING")
        missing_snapshot = Mock(side_effect=(
            json.dumps(owner_identity), json.dumps(admission), "COMMITTED", "11", "",
        ))
        with self.assertRaisesRegex(ValueError, "Required native world-management-service termination readback"):
            terminate_installed_first_open(
                missing_snapshot, execute_sql, current,
                operation_id=operation, digest=digest, termination_request_id=request,
            )
        self.assertEqual(execute_sql.call_count, 2)
        self.assertIn("gs_begin_run_owned_fixture_draining", execute_sql.call_args_list[0].args[1])
        self.assertIn("world_begin_run_owned_fixture_termination", execute_sql.call_args_list[1].args[1])
        self.assertEqual(missing_snapshot.call_count, 5)
        self.assertIn("world_runtime_termination_owner_snapshot", missing_snapshot.call_args.args[1])

        # Normal completed reruns verify terminal evidence without repeating cleanup.
        execute_sql.reset_mock(side_effect=True)
        execute_sql.side_effect = ("f", "TERMINATED")
        terminal = Mock(side_effect=(json.dumps(owner_identity), json.dumps(admission), "COMMITTED", "11", "4"))
        self.assertEqual(terminate_installed_first_open(
            terminal, execute_sql, current, operation_id=operation, digest=digest, termination_request_id=request,
        ), (str(request), digest, "terminated"))
        self.assertEqual(execute_sql.call_count, 2)
        self.assertIn("world_fixture_termination_completion", terminal.call_args.args[1])


    def test_first_open_binding_requires_exact_observers_and_cleanup_contract(self):
        request = UUID("c4c43eb3-7359-473f-880c-166192a8c922")
        source = {"catalogEpoch": 2, "catalogDigest": "sha256:" + "b" * 64}
        workloads = ("automation-scripting-service", "entity-management-service", "game-session-service",
                     "social-groups-service", "world-management-service")
        raw = json.dumps({"sources": dict.fromkeys(workloads, source)}).encode()
        digest = "sha256:" + sha256(raw).hexdigest()
        writer = VerifiedGameSessionPod(
            "dev", "writer", "writer-uid", "10.1.2.3", "runtime", "rs", "rs-uid",
            ("/bin/sh", "-ec", "test -f /run/fixture/readiness"),
        )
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
        with self.assertRaisesRegex(ValueError, "world-management-service first-OPEN cleanup contract"):
            _verify_catalog_bindings(
                installation, request, capture, first_open_only=True, include_actor_placement=True,
            )
        v1_world = installation["members"][-1]["families"]
        installation["members"][-1]["families"] = first_open_owner_families(
            "world-management-service", "native-sql", include_actor_placement=True,
        )
        _verify_catalog_bindings(
            installation, request, capture, first_open_only=True, include_actor_placement=True,
        )
        with self.assertRaisesRegex(ValueError, "world-management-service first-OPEN cleanup contract"):
            _verify_catalog_bindings(installation, request, capture, first_open_only=True)
        installation["members"][-1]["families"] = v1_world
        installation["members"][-1]["catalogSources"][0]["epoch"] = "3"
        with self.assertRaisesRegex(ValueError, "world-management-service catalog"):
            _verify_catalog_bindings(installation, request, capture, first_open_only=True)

    def test_first_open_placement_manifest_adds_only_the_exact_world_location_family(self):
        world = "world-management-service"
        gs = "game-session-service"
        source = "world-native-postgresql"
        v1 = first_open_owner_families(world, source)
        placed = first_open_owner_families(world, source, include_actor_placement=True)
        self.assertNotIn("character_location", {family["familyId"] for family in v1})
        self.assertEqual(
            {family["familyId"] for family in placed},
            {family["familyId"] for family in v1} | {"character_location"},
        )
        location = next(family for family in placed if family["familyId"] == "character_location")
        self.assertEqual(location, {
            "familyId": "character_location",
            "catalogSourceId": source,
            "replacementClass": "S3",
            "cleanupContract": {
                "operation": "world-cleanup-run-owned-fixed-preset/v2",
                "requestIdentity": "world-runtime-termination-snapshot/v1",
                "acknowledgement": "world-run-owned-fixed-preset-cleanup-ack/v2",
                "retention": "world-run-owned-fixed-preset-retain-fenced-placement/v2",
            },
        })
        self.assertEqual(
            first_open_owner_families(gs, "gs-native-postgresql", include_actor_placement=True),
            first_open_owner_families(gs, "gs-native-postgresql"),
        )

    def captured_installation(
        self, *, entity_state="S2", entity_disposition="TEMPLATE_MAPPING_REQUIRED",
        automation_state=None, automation_disposition="STATE_CLASS_UNKNOWN_BLOCKING",
    ):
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
        entity = "entity-management-service"
        game_session = "game-session-service"
        social = "social-groups-service"
        contracts = {
            "automation-scripting-service": "automation-runtime-family-catalog/v1",
            entity: "entity-runtime-family-catalog/v1",
            game_session: "game-session-runtime-family-catalog/v1",
            social: "social-runtime-family-catalog/v1",
            world: "world-runtime-family-catalog/v1",
        }
        allocation = "game_session_private_fresh_runtime_allocations"
        family_ids[world] = ["region_instance", "zone_instance"]
        family_ids[entity] = ["inventory", "character_equipment"]
        family_ids[game_session] = []

        def field(value):
            return struct.pack(">I", len(value)) + value

        def encode_source(workload, tag, families):
            payload = {
                "schema": contracts[workload],
                "owner": workload,
                "catalogEpoch": "2",
                "families": families,
            }
            if workload in {"automation-scripting-service", game_session}:
                payload["nonSqlGaps"] = []
            catalog = json.dumps(payload).encode()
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
            if workload == entity:
                families = [
                    {**family, "stateClass": entity_state, "freshDisposition": entity_disposition}
                    for family in families
                ]
            if workload == "automation-scripting-service" and automation_state is not None:
                families = [{**family, "stateClass": automation_state,
                             "freshDisposition": automation_disposition} for family in families]
            if workload == social:
                families = [
                    {**family, "role": "CATALOG", "freshDisposition": "CATALOG_ONLY", "targetOwner": "NONE"}
                    for family in families
                ]
            if workload == game_session:
                families = [{
                    "familyId": allocation, "stateClass": "NOT_PAYLOAD", "freshDisposition": "CONTROL_ONLY",
                }]
            sources[workload] = encode_source(workload, tag, families)
        raw = json.dumps({
            "schema": "firemud-run-owned-runtime-catalog-capture/v1",
            "targetNamespace": "dev",
            "readRequestId": str(request),
            "sources": sources,
        }).encode()
        digest = "sha256:" + sha256(raw).hexdigest()
        writer = VerifiedGameSessionPod(
            "dev", "writer", "writer-uid", "10.1.2.3", "runtime", "rs", "rs-uid",
            ("/bin/sh", "-ec", "test -f /run/fixture/readiness"),
        )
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
                        "contract": contracts[workload],
                    }],
                    "families": [
                        {
                            "familyId": identifier, "catalogSourceId": "captured",
                            "replacementClass": "S3" if workload == world else "S2",
                        }
                        for identifier in family_ids[workload] if workload != social
                    ],
                } for workload in tags
            ],
        }
        return installation, capture

    def test_replacement_roster_respects_owner_payload_and_inventory_class(self):
        installation, capture = self.captured_installation()
        _verify_catalog_bindings(installation, capture.request_id, capture)
        entity, game_session = installation["members"][1:3]
        inventory = next(family for family in entity["families"] if family["familyId"] == "inventory")
        self.assertEqual(inventory["replacementClass"], "S2")
        for override in ("S1", "S3"):
            with self.subTest(override=override):
                inventory["replacementClass"] = override
                with self.assertRaisesRegex(ValueError, "entity-management-service family class conflicts"):
                    _verify_catalog_bindings(installation, capture.request_id, capture)
        inventory["replacementClass"] = "S2"
        _verify_catalog_bindings(installation, capture.request_id, capture)
        self.assertTrue(game_session["catalogSources"])
        self.assertEqual(game_session["families"], [])
        game_session["families"].append({
            "familyId": "game_session_private_fresh_runtime_allocations",
            "catalogSourceId": "captured",
            "replacementClass": "S3",
        })
        with self.assertRaisesRegex(ValueError, "game-session-service S3 roster conflicts"):
            _verify_catalog_bindings(installation, capture.request_id, capture)

    def test_unknown_automation_cannot_qualify_as_resolved_payload(self):
        for state in ("UNKNOWN", "UNRESOLVED"):
            installation, capture = self.captured_installation(automation_state=state)
            for proposed in ("S1", "S2"):
                with self.subTest(state=state, proposed=proposed):
                    installation["members"][0]["families"][0]["replacementClass"] = proposed
                    with self.assertRaisesRegex(ValueError, "Automation catalog requires owner resolution"):
                        _verify_catalog_bindings(installation, capture.request_id, capture)

    def test_automation_mapping_family_retains_explicit_s2_class(self):
        installation, capture = self.captured_installation(
            automation_state="S2", automation_disposition="NAMESPACE_MAPPING_BLOCKING",
        )
        automation = installation["members"][0]["families"][0]
        self.assertEqual(automation["replacementClass"], "S2")
        _verify_catalog_bindings(installation, capture.request_id, capture)
        automation["replacementClass"] = "S1"
        with self.assertRaisesRegex(ValueError, "automation-scripting-service family class conflicts"):
            _verify_catalog_bindings(installation, capture.request_id, capture)

    def test_social_catalog_does_not_authorize_any_replacement_class(self):
        installation, capture = self.captured_installation()
        social = next(member for member in installation["members"]
                      if member["workloadName"] == "social-groups-service")
        self.assertEqual(social["families"], [])
        _verify_catalog_bindings(installation, capture.request_id, capture)
        for state in ("S1", "S2", "S3"):
            social["families"] = [{
                "familyId": "first", "catalogSourceId": "captured", "replacementClass": state,
            }]
            with (
                self.subTest(state=state),
                self.assertRaisesRegex(ValueError, "social-groups-service.*conflicts|social-groups-service families differ"),
            ):
                _verify_catalog_bindings(installation, capture.request_id, capture)

    def test_conditional_entity_requires_owner_resolution_before_installation_binding(self):
        installation, capture = self.captured_installation(
            entity_state="CONDITIONAL_HOLDER", entity_disposition="BLOCKING_HOLDER_CLOSURE",
        )
        entity = next(member for member in installation["members"]
                      if member["workloadName"] == "entity-management-service")
        for replacement in ("S1", "S2", "S3"):
            with self.subTest(replacement=replacement):
                for family in entity["families"]:
                    family["replacementClass"] = replacement
                with self.assertRaisesRegex(ValueError, "Installed Entity catalog requires owner resolution"):
                    _verify_catalog_bindings(installation, capture.request_id, capture)

    def test_captured_bindings_require_each_canonical_owner_and_contract(self):
        installation, capture = self.captured_installation()
        for member in installation["members"]:
            workload = member["workloadName"]
            for record, field, unrelated, diagnostic in (
                (member, "ownerId", "unrelated-owner", f"canonical {workload} owner"),
                (member["catalogSources"][0], "contract", "unrelated-catalog/v1", f"{workload} catalog"),
            ):
                with self.subTest(workload=workload, field=field):
                    original = record[field]
                    record[field] = unrelated
                    try:
                        with self.assertRaisesRegex(ValueError, diagnostic):
                            _verify_catalog_bindings(installation, capture.request_id, capture)
                    finally:
                        record[field] = original
        _verify_catalog_bindings(installation, capture.request_id, capture)

    def test_owner_binding_requires_publication_digest_and_each_workload_source(self):
        installation, capture = self.captured_installation()
        request, raw = capture.request_id, capture.exact_bytes
        _verify_catalog_bindings(installation, request, capture)
        with self.assertRaisesRegex(ValueError, "does not match the applied capture request"):
            _verify_catalog_bindings(installation, request, replace(capture, exact_bytes=raw + b" "))
        publication, = installation["inputBindings"]["configurations"]
        published_digest = publication["digest"]
        publication["digest"] = "sha256:" + "0" * 64
        with self.assertRaisesRegex(ValueError, "Installation must bind the exact catalog publication"):
            _verify_catalog_bindings(installation, request, capture)
        publication["digest"] = published_digest
        _verify_catalog_bindings(installation, request, capture)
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
        terminal_observed = Event()
        active_receiver_join = Event()
        abort_test = Event()
        observed = []
        with _socket_test_directory() as temp, ThreadPoolExecutor() as worker, ExitStack() as cleanup:
            # Signal the test-only abort before the executor starts joining its worker.
            cleanup.callback(abort_test.set)
            path = Path(temp).resolve() / SOCKET_NAME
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
                    if workload == "game-session-service":
                        terminal_observed.set()
                    return identity
                return ""

            class ObserveReceiverJoin(ThreadPoolExecutor):
                def submit(self, fn, /, *args, **kwargs):
                    receiver = super().submit(fn, *args, **kwargs)
                    result = receiver.result

                    def observe_result(*args, **kwargs):
                        # The serial loop has left its polling loop and is joining
                        # the still-active receiver, not merely reading terminal.
                        if terminal_observed.is_set() and not receiver.done():
                            active_receiver_join.set()
                        return result(*args, **kwargs)

                    receiver.result = observe_result
                    return receiver

            cleanup.enter_context(patch("kind_serial_hold.ThreadPoolExecutor", ObserveReceiverJoin))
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
                client.sendall(b"CURRENT 00000000000000000000000000000001\n")
                self.assertEqual(reader.readline(), b"OK CURRENT 00000000000000000000000000000001\n")
                committed.set()
                self.assertTrue(
                    active_receiver_join.wait(2),
                    "Serial loop did not join the active receiver before CLOSE",
                )
                client.sendall(b"CLOSE 00000000000000000000000000000002\n")
                self.assertEqual(reader.readline(), b"OK CLOSE 00000000000000000000000000000002\n")
            self.assertEqual(future.result(timeout=5), (str(operation), pin.read_text().strip(), "committed"))
            self.assertFalse(path.exists())
            self.assertTrue(pin.exists())
        self.assertFalse(observed[0][2])
        self.assertTrue(all(entry[0] == artifact and entry[1] == observed[0][1] for entry in observed))
        with self.assertRaises(FixtureCustodyUnavailable):
            custody.mutate_installation(lambda: None)

    def captured_inventory_inputs(self, installation, fixture):
        base, _, encoded = self.installed_inputs()
        declarations = json.loads(encoded)
        declarations["inputBindings"] = {
            **declarations["inputBindings"], **installation["inputBindings"],
        }
        declarations["members"] = installation["members"]
        workloads = {}
        for member in declarations["members"]:
            name = member["workloadName"]
            member.update(workloadApiVersion="apps/v1", workloadKind="Deployment",
                          workloadNamespace="dev", containerKind="APPLICATION")
            for family in member["families"]:
                family["cleanupContract"] = {
                    key: f"fixture/{key}/v1"
                    for key in ("operation", "requestIdentity", "acknowledgement", "retention")
                }
            workloads[name] = yaml.safe_dump({
                "apiVersion": "apps/v1", "kind": "Deployment",
                "metadata": {"name": name, "namespace": "dev"},
                "spec": {"template": {"spec": {"containers": [{
                    "name": member["containerName"],
                    "image": "example.invalid/fixture@sha256:" + "a" * 64,
                }]}}},
            }, explicit_start=True).encode()
        manifest = replace(base, workload_stages=workloads, catalog_capture_request_id=fixture.request_id)
        stages = (manifest.input_stage, *workloads.values())
        return manifest, stages, json.dumps(declarations).encode()

    def produce_captured_inventory(self, stages, declarations):
        producer = Path(__file__).resolve().parents[2] / "deploy/runtime-installation-inventory.py"
        return runpy.run_path(str(producer))["produce"](b"".join(stages), declarations)

    def test_real_inventory_producer_binds_all_captured_owners(self):
        installation, fixture = self.captured_installation()
        _, stages, declarations = self.captured_inventory_inputs(installation, fixture)
        artifact = json.loads(self.produce_captured_inventory(stages, declarations))
        self.assertCountEqual(
            [item["workloadName"] for item in artifact["members"]],
            [item["workloadName"] for item in installation["members"]],
        )
        _verify_catalog_bindings(artifact, fixture.request_id, fixture)

    @unittest.skipUnless(hasattr(os, "geteuid") and os.geteuid() != 0, "requires a nonroot POSIX fixture writer")
    def test_capture_current_rejects_only_changed_publication_identity(self):
        operation = UUID("11111111-1111-4111-8111-111111111111")
        installation, fixture = self.captured_installation()
        manifest, stages, declarations = self.captured_inventory_inputs(installation, fixture)
        raw_artifact = self.produce_captured_inventory(stages, declarations)
        custody = FixtureInstallationCustody("controlled-catalog-currentness")
        installed = custody.mutate_installation(lambda: stages)
        listening, committed, abort_test = Event(), Event(), Event()

        served_file_identities = []
        with (
            _socket_test_directory() as temp,
            ExitStack() as owner,
            ThreadPoolExecutor() as worker,
            ExitStack() as cleanup,
        ):
            cleanup.callback(abort_test.set)
            root = Path(temp).resolve()
            path = root / SOCKET_NAME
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

            def read_served_capture():
                result = read_capture()
                served_file_identities.append(result.file_identity)
                return result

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
                read_first_open_sql=read_terminal, read_catalog_capture=read_served_capture,
            )
            self.assertTrue(listening.wait(5), "Capture-enabled listener never published its pin")
            with socket.socket(socket.AF_UNIX, socket.SOCK_STREAM) as client, client.makefile("rb") as reader:
                client.settimeout(3)
                client.connect(str(path))
                client.sendall(b"ACQUIRE\n")
                status, size = reader.readline().split()
                self.assertEqual(status, b"OK")
                self.assertEqual(reader.read(int(size)), raw_artifact)
                client.sendall(b"CURRENT 00000000000000000000000000000001\n")
                self.assertEqual(reader.readline(), b"OK CURRENT 00000000000000000000000000000001\n")
                client.sendall(b"CURRENT 00000000000000000000000000000002\n")
                self.assertEqual(reader.readline(), b"OK CURRENT 00000000000000000000000000000002\n")

                replacement = root / "new-ordinary-publication"
                replacement.write_bytes(fixture.exact_bytes)
                replacement.chmod(0o600)
                replacement.replace(publication)
                changed = read_capture()
                self.assertNotEqual(initial.file_identity, changed.file_identity)
                self.assertEqual(replace(changed, file_identity=initial.file_identity), initial)

                client.sendall(b"CURRENT 00000000000000000000000000000003\n")
                self.assertEqual(reader.readline(), b"UNAVAILABLE\n")
                self.assertIn(changed.file_identity, served_file_identities)
            committed.set()
            self.assertEqual(future.result(timeout=5), (str(operation), pin.read_text().strip(), "committed"))

    def test_does_not_publish_a_pin_for_unresolved_owner_or_failed_custody(self):
        for replacement, expected in (("UNRESOLVED", "runtime owners are unresolved"), ("S1", "owner_changed")):
            manifest, stages, declarations = self.installed_inputs(replacement)
            with self.subTest(replacement=replacement), _socket_test_directory() as temp:
                path = Path(temp).resolve() / SOCKET_NAME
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
        container = {
            "env": entries,
            "readinessProbe": {
                "exec": {"command": [*_STAGED_READINESS_PREFIX, "/bin/sh", "-ec", "true"]},
                "periodSeconds": 2,
            },
        }
        deployment = {
            "metadata": {"namespace": "dev"}, "spec": {"template": {"spec": {"containers": [container]}}},
        }
        password = b"fixture-only-password"
        secret = stage_first_open_game_session_storage(deployment, password)
        self.assertTrue(secret["immutable"])
        self.assertEqual(b64decode(secret["data"]["password"]), password)
        self.assertEqual(entries[-1]["valueFrom"]["secretKeyRef"]["name"], secret["metadata"]["name"])
        self.assertEqual(container["readinessProbe"], {
            "exec": {"command": [
                *_STAGED_READINESS_PREFIX,
                "/bin/sh", "-ec", "curl -fsS http://localhost:8080/actuator/health/firstopen >/dev/null",
            ]},
            "periodSeconds": 2,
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
                receiver_coordination_prefix(name) + "URI": f"rediss://{name}:fixture@redis-coord:6380/0",
            }
            for name in ("account-service", "game-session-service")
        },
    )


class HeldLoginStorageReadbackContractTest(unittest.TestCase):
    def test_strict_first_open_query_is_unchanged(self):
        read_sql = Mock(return_value="t")
        require_first_open_game_session_storage(read_sql)

        workload, query, variables = read_sql.call_args.args
        self.assertEqual(workload, "game-session-service")
        self.assertEqual(variables["role"], "game_session_first_open")
        self.assertEqual(
            sha256(query.encode()).hexdigest(),
            "c13f6b45bf1b01857ecf62f09b204b868779409221c822a7326ffc24cb609465",
        )

    def test_held_login_query_checks_exact_operations_and_refuses_false_readback(self):
        read_sql = Mock(return_value="t")
        require_first_open_game_session_storage(read_sql, held_login=True)

        _, query, _ = read_sql.call_args.args
        operations = query.partition("writable(name, can_update) AS (VALUES ")[2].partition(
            "),\nallowed_sequence"
        )[0]
        self.assertIn("('game_session_initial_gameplay_login_journal', TRUE)", operations)
        self.assertIn("('game_session_direct_text_authenticated_lobby_current', TRUE)", operations)
        self.assertIn("('game_session_direct_text_authenticated_lobby_scope', FALSE)", operations)
        for table in ("gameplay_command", "tick_batch", "game_session_direct_text_authenticated_lobby_join"):
            self.assertNotIn(f"('{table}',", operations)
        for clause in (
            "NOT has_table_privilege(c.oid, 'INSERT')",
            "w.can_update AND NOT has_table_privilege(c.oid, 'UPDATE')",
            "NOT EXISTS (SELECT FROM writable w WHERE w.name = c.relname AND w.can_update)",
            "has_any_column_privilege(c.oid, 'INSERT')",
            "has_any_column_privilege(c.oid, 'UPDATE')",
        ):
            self.assertIn(clause, query)

        # The readback adapter reports false for missing required or forbidden extra operations.
        read_sql.return_value = "f"
        with self.assertRaisesRegex(ValueError, "outside the first-OPEN SQL boundary"):
            require_first_open_game_session_storage(read_sql, held_login=True)

    def test_positive_join_grants_only_the_original_insert_and_transition_columns(self):
        table = "game_session_direct_text_authenticated_lobby_join"
        target = f"ON game_session_service.{table} TO game_session_first_open;"
        self.assertEqual(
            POSITIVE_JOIN_ROLE_GRANTS.splitlines(),
            [
                f"GRANT INSERT (scope_record_id, join_request_id, request_bytes, state) {target}",
                f"GRANT UPDATE (state, reply_bytes) {target}",
            ],
        )
        read_sql = Mock(return_value="t")
        require_first_open_game_session_storage(read_sql, held_login=True, positive_join=True)
        _, query, _ = read_sql.call_args.args
        self.assertIn(f"c.relname = '{table}'", query)
        self.assertIn(f"c.relname <> '{table}'", query)
        self.assertIn("ARRAY['join_request_id', 'request_bytes', 'scope_record_id', 'state']", query)
        self.assertIn("ARRAY['reply_bytes', 'state']", query)
        self.assertIn("'INSERT,UPDATE,DELETE,TRUNCATE,TRIGGER'", query)
        read_sql.return_value = "f"
        with self.assertRaisesRegex(ValueError, "outside the first-OPEN SQL boundary"):
            require_first_open_game_session_storage(read_sql, held_login=True, positive_join=True)
        read_sql.reset_mock()
        with self.assertRaisesRegex(ValueError, "requires the installed LOGIN storage boundary"):
            require_first_open_game_session_storage(read_sql, positive_join=True)
        read_sql.assert_not_called()


class InstalledFinalAdmissionStorageTest(unittest.TestCase):
    def test_ordinary_issuer_open_does_not_grant_bootstrap_or_cutoff_writes(self):
        installed_smoke = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
            storage = importlib.import_module("kind_installed_final_admission_storage")
        with patch.object(storage, "provision_pinned_game_session_storage") as provision:
            storage.provision_final_admission_storage(Mock())

        grants = provision.call_args.kwargs
        prefix = "game_session_canonical_"
        initializer = prefix + "issuer_admission_initializer"
        receipt = prefix + "issuer_admission_initializer_receipt"
        control = prefix + "issuer_admission_control"
        self.assertIn(initializer, grants["table_select"])
        self.assertIn(receipt, grants["table_select"])
        self.assertEqual(grants["column_grants"]["UPDATE"][initializer], ("initialization_state",))
        self.assertEqual(grants["column_grants"]["UPDATE"][receipt], ("operation_id",))
        self.assertEqual(grants["column_grants"]["UPDATE"][control], ("issuer_id",))
        counter = "game_session_canonical_issuer_binding_local_ack_gen_counter"
        self.assertEqual(
            grants["column_grants"]["SELECT"][counter],
            ("issuer_id", "last_issued_binding_local_acknowledgement_generation"),
        )
        self.assertNotIn(counter, grants["table_select"])
        issuer_inserts = {
            table for table in grants["column_grants"]["INSERT"]
            if table.startswith(prefix + "issuer_")
        }
        self.assertEqual(issuer_inserts, {initializer, receipt})
        cutoff = prefix + "issuer_admission_cutoff_target"
        self.assertNotIn(cutoff, grants["table_select"])
        self.assertFalse(any(cutoff in tables for tables in grants["column_grants"].values()))

    def test_both_admission_owners_read_only_the_fence_columns_of_the_fixture_completion(self):
        installed_smoke = Path(__file__).with_name("installed-smoke")
        completion = "game_session_run_owned_fixture_runtime_completion"
        migration = (
            Path(__file__).resolve().parents[3]
            / "services/game-session-service/src/main/resources/db/migration"
            / "V1073__run_owned_fixture_binding_runtime_fence.sql"
        ).read_text(encoding="utf-8")
        compared = set(re.findall(r"\bcompletion\.([a-z_]+)", migration))
        self.assertTrue(compared)
        for module, provision_name in (
            ("kind_installed_original_new_storage", "provision_original_new_storage"),
            ("kind_installed_final_admission_storage", "provision_final_admission_storage"),
        ):
            with self.subTest(module=module):
                with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
                    storage = importlib.import_module(module)
                with patch.object(storage, "provision_pinned_game_session_storage") as provision:
                    getattr(storage, provision_name)(Mock())
                grants = provision.call_args.kwargs
                columns = grants["column_grants"]
                self.assertEqual(set(columns["SELECT"][completion]), compared)
                self.assertNotIn(completion, grants["table_select"])
                self.assertNotIn(completion, columns["INSERT"])
                self.assertNotIn(completion, columns["UPDATE"])


class InstalledFenceCleanupTest(unittest.TestCase):
    def test_fence_cleanup_attempts_both_owned_deletions_and_reports_failure(self):
        from types import SimpleNamespace

        with patch.object(sys, "path", [str(Path(__file__).with_name("installed-smoke")), *sys.path]):
            from kind_smoke_world_hold import _delete_uncommitted_fence

        fence = (
            {"kind": "ValidatingAdmissionPolicy", "metadata": {"name": "fixture-policy"}},
            {"kind": "ValidatingAdmissionPolicyBinding", "metadata": {"name": "fixture-binding"}},
        )
        pins = (SimpleNamespace(uid="policy-uid"), SimpleNamespace(uid="binding-uid"))
        for failed in ((), (0,), (1,), (0, 1)):
            with self.subTest(failed=failed):
                error = OSError("synthetic")
                runner = Mock(side_effect=[error if index in failed else b"" for index in range(2)])
                args = (runner, ["fake"], fence, pins, json.dumps)
                if failed:
                    with self.assertRaises(RuntimeError if len(failed) == 2 else OSError) as caught:
                        _delete_uncommitted_fence(*args)
                    failure = caught.exception.__cause__ if len(failed) == 2 else caught.exception
                    self.assertIs(failure, error)
                else:
                    _delete_uncommitted_fence(*args)
                self.assertEqual([
                    (call.args[0][3].rsplit("/", 2)[-2:], json.loads(call.args[1])["preconditions"])
                    for call in runner.call_args_list
                ], [
                    (["validatingadmissionpolicybindings", "fixture-binding"], {"uid": "binding-uid"}),
                    (["validatingadmissionpolicies", "fixture-policy"], {"uid": "policy-uid"}),
                ])

    def test_held_client_failure_propagates_only_after_termination(self):
        with patch.object(sys, "path", [str(Path(__file__).with_name("installed-smoke")), *sys.path]):
            from kind_smoke_world_hold import _complete_with_held_client_check

        first_open = object()
        terminated = object()
        retained = object()
        for refuses in (False, True):
            with self.subTest(refuses=refuses):
                events = []
                original = RuntimeError("synthetic held client refusal")

                def record_first_open(result, events=events):
                    self.assertIs(result, first_open)
                    events.append("first-open")

                def held_client(result, events=events, refuses=refuses, original=original):
                    self.assertIs(result, first_open)
                    events.append("held-client")
                    if refuses:
                        raise original

                def serve(check_clients, events=events):
                    check_clients(first_open)
                    events.append("terminate")
                    return terminated

                def retain_termination(result, events=events):
                    self.assertIs(result, terminated)
                    events.append("retain-termination")
                    return retained

                with patch("builtins.print"):
                    if refuses:
                        with self.assertRaises(RuntimeError) as caught:
                            _complete_with_held_client_check(serve, record_first_open, held_client, retain_termination)
                        self.assertIs(caught.exception, original)
                    else:
                        self.assertIs(
                            _complete_with_held_client_check(serve, record_first_open, held_client, retain_termination),
                            retained,
                        )
                self.assertEqual(events, ["first-open", "held-client", "terminate", "retain-termination"])

    def test_held_client_and_termination_retention_failures_preserve_both(self):
        with patch.object(sys, "path", [str(Path(__file__).with_name("installed-smoke")), *sys.path]):
            from kind_smoke_world_hold import _complete_with_held_client_check

        first_open, terminated = object(), object()
        cleanup_failure = RuntimeError("synthetic placement cleanup proof failure")
        for refuses in (False, True):
            with self.subTest(refuses=refuses):
                events = []
                original = RuntimeError("synthetic held client refusal")

                def record_first_open(result, events=events):
                    self.assertIs(result, first_open)
                    events.append("first-open")

                def held_client(result, events=events, refuses=refuses, original=original):
                    self.assertIs(result, first_open)
                    events.append("held-client")
                    if refuses:
                        raise original

                def serve(check_clients, events=events):
                    check_clients(first_open)
                    events.append("terminate")
                    return terminated

                def retain_termination(result, events=events):
                    self.assertIs(result, terminated)
                    events.append("retain-termination")
                    # The actual owner can retain logical termination before placement proof fails.
                    raise cleanup_failure

                with patch("builtins.print"), self.assertRaises(RuntimeError) as caught:
                    _complete_with_held_client_check(serve, record_first_open, held_client, retain_termination)
                self.assertIs(caught.exception, original if refuses else cleanup_failure)
                if refuses:
                    self.assertIs(caught.exception.__cause__, cleanup_failure)
                self.assertEqual(events, ["first-open", "held-client", "terminate", "retain-termination"])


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
        self.terminated = {**self.opened, "operation": str(UUID(int=4)), "outcome": "terminated",
                           "placementCleanupRequired": False}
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

    def test_game_design_rollout_failure_retains_only_bounded_startup_evidence(self):
        wait = self.runner["require_installed_game_design_ready"]
        original = subprocess.CalledProcessError(1, ["kubectl", "rollout", "status"])
        pod = {
            "spec": {"nodeName": self.scope.node, "serviceAccountName": "game-design-service"},
            "status": {
                "phase": "Running",
                "containerStatuses": [{
                    "name": "game-design-service",
                    "state": {"waiting": {
                        "reason": "CrashLoopBackOff", "message": "SecretValue",
                    }},
                    "lastState": {"terminated": {"reason": "Error", "exitCode": 1}},
                    "restartCount": 2,
                }],
            },
        }
        slices = [{
            "metadata": {"labels": {"kubernetes.io/service-name": service}},
            "endpoints": [{"conditions": {"ready": True}}],
        } for service in ("postgres", "redis-cache")]

        with (
            patch.dict(wait.__globals__, {"pods_ready": Mock(side_effect=original)}),
            patch.object(subprocess, "check_output", side_effect=[
                json.dumps({"items": [pod]}), json.dumps({"items": slices}),
            ]) as read,
            patch("builtins.print") as report,
            self.assertRaises(subprocess.CalledProcessError) as failure,
        ):
            wait(self.scope)
        self.assertIs(failure.exception, original)
        self.assertEqual(read.call_args_list[0].args[0], self.scope.kubectl(
            "get", "pods", "-l", "firemud.dev/workload=game-design-service", "-o", "json",
        ))
        messages = [call.args[0] for call in report.call_args_list]
        self.assertEqual(messages, [
            "Game Design startup: Pod phase=Running",
            "Game Design startup: state=waiting reason=CrashLoopBackOff lastState=terminated reason=Error exit=1 restarts=2",
            "Game Design startup: redis-coord has no ready endpoint",
        ])

    def test_game_design_diagnostics_failure_preserves_rollout_timeout(self):
        wait = self.runner["require_installed_game_design_ready"]
        original = subprocess.TimeoutExpired(["kubectl", "rollout", "status"], 182)
        with (
            patch.dict(wait.__globals__, {"pods_ready": Mock(side_effect=original)}),
            patch.object(subprocess, "check_output", side_effect=subprocess.TimeoutExpired(["kubectl"], 8)),
            patch("builtins.print") as report,
            self.assertRaises(subprocess.TimeoutExpired) as failure,
        ):
            wait(self.scope)
        self.assertIs(failure.exception, original)
        report.assert_called_once_with("Game Design startup diagnostics unavailable", file=sys.stderr)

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
                patch.object(self.scope_module, "port_forward", return_value=nullcontext(Mock(port=6380))),
                patch.object(coordination, "private_coordination_socket", return_value=nullcontext(Mock())),
            ):
                for outcome in ("empty", "visible", "receiver-mismatch", "upstream-refusal", "placement-failure",
                                "stopped"):
                    with self.subTest(outcome=outcome):
                        self._check_before_open_diagnostic(finish, smoke_world, outcome)

    def _check_before_open_diagnostic(self, finish, smoke_world, outcome):
        for name in ("first-open-terminal-receipt.json", "first-open-termination-receipt.json",
                     "smoke-cleanup-intent.json", "smoke-cleanup-receipt.json", "stopped-cleanup-receipt.json"):
            (self.root / name).unlink(missing_ok=True)
        self.seal("authored-source-owner-receipt.json", {"sourceEvidence": {
            "tenantSlug": "fixture", "worldSlug": "exact-world",
        }})
        events = []
        placement_failure = RuntimeError("original placement replay failed")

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
            if outcome == "stopped":
                raise SystemExit(143)
            if outcome == "placement-failure":
                self.seal("first-open-termination-receipt.json", {
                    **self.terminated, "placementCleanupRequired": True,
                })
                raise placement_failure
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
            cleanup = Mock()
            cleanup.handoff.side_effect = lambda: events.append("handoff")
            if outcome == "placement-failure":
                with self.assertRaises(RuntimeError) as caught:
                    finish(Path("/fixture"), self.scope, Mock(), Mock(), cleanup=cleanup)
                self.assertIs(caught.exception, placement_failure)
                self.assertFalse((self.root / "smoke-cleanup-intent.json").exists())
                self.assertTrue((self.root / "first-open-termination-receipt.json").exists())
                self.assertEqual(events, ["WORLDS", "handoff", "OPEN", "held-clients"])
                return
            if outcome == "stopped":
                with (
                    patch.dict(finish.__globals__, {"retain_pre_open_logs": Mock(side_effect=TimeoutError)}),
                    self.assertRaises(SystemExit) as stopped,
                ):
                    finish(Path("/fixture"), self.scope, Mock(), Mock(), cleanup=cleanup)
                self.assertEqual(stopped.exception.code, 143)
                self.assertIn("its fixture was disposed", stopped.exception.__notes__[-1])
                self.assertFalse((self.root / "smoke-cleanup-receipt.json").exists())
                finish.__globals__["verify_cleanup"](self.root)
                self.assertEqual(events, ["WORLDS", "handoff", "OPEN", "held-clients",
                                          "authenticated-cleanup", "authenticated-cleanup"])
                return
            finish(Path("/fixture"), self.scope, Mock(), Mock(), cleanup=cleanup)

        expected = ["WORLDS", "handoff", "OPEN", "held-clients", "authenticated-cleanup"]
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

    def test_placement_proof_pending_never_creates_or_reuses_disposal_intent(self):
        terminal = {**self.terminated, "placementCleanupRequired": True}
        self.seal("first-open-termination-receipt.json", terminal)
        complete = self.runner["complete_cleanup"]
        with (
            patch.object(self.scope_module, "capture_cleanup_volume", return_value=self.volume) as capture,
            patch.object(self.scope_module, "delete_completed_smoke_scope") as delete,
        ):
            for live in (self.scope, None):
                with self.assertRaisesRegex(ValueError, "placement cleanup proof is pending"):
                    complete(self.root, live_scope=live)
            capture.assert_not_called()
            delete.assert_not_called()
            self.assertFalse((self.root / "smoke-cleanup-intent.json").exists())
            self.seal("first-open-placement-cleanup-receipt.json", {
                "operation": str(UUID(int=9)), "artifactDigest": terminal["artifactDigest"],
                "fixture": terminal["fixture"], "outcome": "verified",
            })
            with self.assertRaisesRegex(ValueError, "placement cleanup proof differs"):
                complete(self.root, live_scope=self.scope)
            delete.assert_not_called()
            self.seal("first-open-placement-cleanup-receipt.json", {
                "operation": terminal["operation"], "artifactDigest": terminal["artifactDigest"],
                "fixture": terminal["fixture"], "outcome": "verified",
            })
            with patch.object(self.scope_module, "verify_smoke_scope_disposed"):
                complete(self.root, live_scope=self.scope)
            delete.assert_called_once_with(self.scope_record, self.volume)

    def test_legacy_termination_without_placement_requirement_refuses_disposal(self):
        self.seal("first-open-termination-receipt.json", {
            key: value for key, value in self.terminated.items() if key != "placementCleanupRequired"
        })
        with (
            patch.object(self.scope_module, "capture_cleanup_volume") as capture,
            patch.object(self.scope_module, "delete_completed_smoke_scope") as delete,
            self.assertRaisesRegex(ValueError, "lacks the retained placement cleanup requirement"),
        ):
            self.runner["complete_cleanup"](self.root, live_scope=self.scope)
        capture.assert_not_called()
        delete.assert_not_called()

    def test_legacy_disposed_cleanup_verification_is_read_only(self):
        terminal = {key: value for key, value in self.terminated.items() if key != "placementCleanupRequired"}
        intent = {"scope": self.scope_record, "firstOpen": self.opened, "world": terminal, "volume": self.volume}
        receipt = {"world": terminal, "node": self.scope.node, "container": self.scope.container_id, "disposed": True}
        self.seal("first-open-termination-receipt.json", terminal)
        self.seal("smoke-cleanup-intent.json", intent)
        self.seal("smoke-cleanup-receipt.json", receipt)
        original = {path: path.read_bytes() for path in self.root.iterdir() if path.is_file()}
        with (
            patch.object(self.scope_module, "capture_cleanup_volume") as capture,
            patch.object(self.scope_module, "delete_completed_smoke_scope") as delete,
            patch.object(self.scope_module, "verify_smoke_scope_disposed") as verify,
        ):
            self.runner["verify_cleanup"](self.root)
            verify.assert_called_once_with(self.scope_record, self.volume)
            for live in (self.scope, None):
                with self.assertRaisesRegex(ValueError, "lacks the retained placement cleanup requirement"):
                    self.runner["complete_cleanup"](self.root, live_scope=live)
            self.assertEqual({path: path.read_bytes() for path in original}, original)
            self.seal("smoke-cleanup-receipt.json", {**receipt, "disposed": False})
            with self.assertRaisesRegex(ValueError, "cleanup evidence differs"):
                self.runner["verify_cleanup"](self.root)
            self.seal("smoke-cleanup-receipt.json", receipt)
            self.seal("smoke-cleanup-intent.json", {**intent, "world": self.terminated})
            with self.assertRaisesRegex(ValueError, "cleanup intent differs"):
                self.runner["verify_cleanup"](self.root)
            self.seal("smoke-cleanup-intent.json", intent)
            self.seal("first-open-termination-receipt.json", {**terminal, "placementCleanupRequired": None})
            with self.assertRaisesRegex(ValueError, "lacks the retained placement cleanup requirement"):
                self.runner["verify_cleanup"](self.root)
            verify.assert_called_once()
            capture.assert_not_called()
            delete.assert_not_called()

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


    def test_provisional_region_poll_is_only_a_signal_before_fresh_custody(self):
        installed_smoke = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
            region = importlib.import_module("kind_installed_region_hold")

        actor = {"actor": "exact"}
        provisional = {"transitionId": "original"}
        for latest in (provisional, {"transitionId": "changed"}):
            with self.subTest(latest=latest):
                stop = Mock()
                stop.wait.return_value = stop.is_set.return_value = False
                receipt = Mock(side_effect=[RuntimeError("not provisional"), provisional, latest])

                def verify_signal_before_custody(*, current_receipt=receipt):
                    self.assertEqual(current_receipt.call_count, 2)

                custody = Mock(side_effect=verify_signal_before_custody)
                with (
                    patch.object(region, "read_installed_fixture_actor", return_value=actor),
                    patch.object(region, "read_installed_original_new_receipt", receipt),
                ):
                    if latest == provisional:
                        self.assertEqual(region._await_installed_provisional({}, {}, custody, stop), actor)
                    else:
                        with self.assertRaisesRegex(RuntimeError, "candidate changed before region qualification"):
                            region._await_installed_provisional({}, {}, custody, stop)
                stop.wait.assert_called_once_with(0.25)
                custody.assert_called_once()
                self.assertEqual(receipt.call_count, 3)

    def test_initial_account_owner_reads_overlap_between_custody_and_sql_rereads(self):
        installed_smoke = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
            module = importlib.import_module("kind_initial_account_barrier_attestor")

        exact_binding = {name: name for name in module._BINDING_FIELDS}
        private_key = Mock()
        private_key.sign.return_value = b"fixed test signature"
        attestor = module.InstalledInitialAccountAttestor(
            Mock(), {}, private_key, "key", lambda: exact_binding, lambda: None, Mock(),
        )
        owner_reads = Barrier(3)
        custody_calls = iter((None, owner_reads))
        owner = {"originalRequestId": "request", "accountId": "account"}
        target = {"tenantGameplayTag": "tenant", "playableStateNamespaceId": "namespace"}
        original_owner = Mock(return_value=(owner, target))

        def custody():
            concurrent_read = next(custody_calls)
            if concurrent_read is not None:
                concurrent_read.wait(2)

        def deployment():
            original_owner.assert_called_once()
            owner_reads.wait(2)
            return exact_binding

        def permissions(*identity):
            original_owner.assert_called_once()
            self.assertEqual(identity, ("tenant", "account", "namespace"))
            owner_reads.wait(2)

        attestor.require_current = custody
        attestor.read_current_binding = deployment
        attestor.require_initial_account_access = permissions
        now = module._now_millis()
        challenge = {
            **exact_binding, "schema": module._REQUEST, "owner": owner, "target": target,
            "observationNonce": "a" * 43, "observationIssuedAtEpochMillis": now,
            "observationExpiresAtEpochMillis": now + 10_000,
        }
        with patch.object(module, "read_original_initial_account_context", original_owner):
            attestor._reply(challenge, Event(), lambda phase: None)
        self.assertEqual(original_owner.call_count, 2)
        private_key.sign.assert_called_once()
        self.assertEqual(attestor.original_request_id, "request")
        self.assertEqual(list(custody_calls), [])

    def test_command_failure_retains_only_the_pinned_players_bounded_diagnostic(self):
        installed_smoke = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
            scope_module = importlib.import_module("kind_smoke_scope")
            runner = runpy.run_path(str(installed_smoke / "run_installed_smoke.py"))
        pod = scope_module.RetainedPod("game-session", "uid", "container")
        scope = Mock()
        diagnostic = (
            "Installed fixture command unavailable command=PLAY "
            "type=DataAccessException origin=net.firedevops.firemud.gamesession.Owner.ensure:34 sqlState=42501"
        )
        observation = (
            "Installed INITIAL Account observation transport failed reason=RESPONSE_EOF "
            "deadlineExpired=false"
        )
        refusal = "Installed fixture initial Account barrier was refused reason=PROTECTED_OBSERVATION_UNAVAILABLE"
        create_failure = (
            "Initial Account OPEN create attempt did not complete"
            " originalRequestId=11111111-1111-1111-1111-111111111111"
            " initializerId=22222222-2222-2222-2222-222222222222 failureType=java.lang.IllegalStateException"
        )
        create_diagnostic = "Installed fixture initial Account OPEN create failureType=java.lang.IllegalStateException"
        with (
            patch.object(scope_module.RetainedPod, "read", return_value=pod) as read,
            patch.object(subprocess, "check_output", return_value=(
                f"private test text\nWARN {diagnostic}\nWARN {observation}\n"
                f"WARN {diagnostic} private suffix\n"
                f"WARN {observation} private suffix\nWARN {refusal}\n"
                f"WARN {refusal} private suffix\nWARN {create_failure}\n"
            )),
            patch("builtins.print") as output,
        ):
            runner["report_installed_fixture_command_failure"](scope, pod, lambda value: value)

        self.assertEqual(read.call_count, 2)
        self.assertEqual(
            [record.args[0] for record in output.call_args_list],
            [diagnostic, observation, refusal, create_diagnostic],
        )


    def test_malformed_diagnostic_pod_does_not_mask_the_original_command_failure(self):
        installed_smoke = Path(__file__).with_name("installed-smoke")
        smoke = installed_smoke.parents[2] / "smoke"
        with patch.object(sys, "path", [str(installed_smoke), str(smoke), *sys.path]):
            scope_module = importlib.import_module("kind_smoke_scope")
            runner = runpy.run_path(str(installed_smoke / "run_installed_smoke.py"))
            pod = scope_module.RetainedPod("game-session", "uid", "container")
            scope = Mock(node="fixture-node")
            scope.kubectl.return_value = ["fixture-kubectl"]
            current = {
                "metadata": {"name": pod.name, "namespace": "dev", "uid": pod.uid},
                "spec": {"nodeName": scope.node},
                "status": {
                    "phase": "Running",
                    "containerStatuses": [{"containerID": pod.container_id, "state": {"running": {}}}],
                },
            }
            diagnostic = (
                "Installed fixture command unavailable command=JOIN "
                "type=IllegalStateException origin=net.firedevops.firemud.gamesession.Owner.ensure:34"
            )
            prove = runner["prove_installed_positive_player"]
            for malformed_status in (
                {"phase": "Pending"},
                {"phase": "Running", "containerStatuses": None},
                {"phase": "Running", "containerStatuses": [{"containerID": pod.container_id, "state": None}]},
            ):
                malformed = json.dumps({**current, "status": malformed_status})
                for after_logs in (False, True):
                    responses = [json.dumps(current), diagnostic, malformed] if after_logs else [malformed]
                    original = RuntimeError("original fixture command failure")
                    with self.subTest(status=malformed_status, after_logs=after_logs):
                        with (
                            patch.dict(prove.__globals__, {"fixture_websocket_probe": Mock(side_effect=original)}),
                            patch.object(subprocess, "check_output", side_effect=responses) as read,
                            patch("builtins.print") as output,
                            self.assertRaises(RuntimeError) as caught,
                        ):
                            prove(scope, pod, pod, "world/realm", "websocket", lambda value: value)
                        self.assertIs(caught.exception, original)
                        self.assertEqual(read.call_count, len(responses))
                        output.assert_any_call("Installed fixture command diagnostics unavailable.", file=sys.stderr)
                        self.assertNotIn(diagnostic, [call.args[0] for call in output.call_args_list])


class InstalledRegionCacheReadTest(unittest.TestCase):
    def test_all_types_are_read_between_exact_process_and_pod_checks(self):
        tools = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(tools), *sys.path]):
            import kind_installed_region_incarnation as region

        retained = Mock(name="retainedCache")
        retained.name = "redis-cache"
        scope = Mock()
        scope.kubectl.side_effect = lambda *args: ("kubectl-fixture", *args)
        keys = dict(region._legacy_tick_keys(27, 638))
        for changed in (False, True):
            process_ids = iter((b"1" * 40, (b"2" if changed else b"1") * 40))
            def output(command, *, input, current_process_ids=process_ids, **_):
                if command[-2:] == ("INFO", "SERVER"):
                    return Mock(returncode=0, stdout=b"run_id:" + next(current_process_ids) + b"\r\n")
                self.assertEqual(command[-2:], ("-x", "TYPE"))
                self.assertIn(input, keys.values())
                return Mock(returncode=0, stdout=b"none\n")

            with (
                self.subTest(changed=changed),
                patch.object(region.RetainedPod, "read", return_value=retained) as pod,
                patch.object(region.subprocess, "run", side_effect=output) as execute,
            ):
                if changed:
                    with self.assertRaisesRegex(RuntimeError, "cache process changed"):
                        region._read_cache_work(scope, retained, lambda cap: cap, 27, 638)
                else:
                    process, types = region._read_cache_work(scope, retained, lambda cap: cap, 27, 638)
                    self.assertEqual(process, "1" * 40)
                    self.assertEqual(types, tuple((key, "none") for key in keys))
                operations = execute.call_args_list
                self.assertEqual(operations[0].args[0][-2:], ("INFO", "SERVER"))
                self.assertEqual(operations[-1].args[0][-2:], ("INFO", "SERVER"))
                self.assertCountEqual([call.kwargs["input"] for call in operations[1:-1]], list(keys.values()))
                self.assertEqual(pod.call_count, 1 if changed else 2)


class NativeWorldListReadTest(unittest.TestCase):
    def setUp(self):
        installed_smoke = Path(__file__).with_name("installed-smoke")
        imports = patch.object(sys, "path", [str(installed_smoke), *sys.path])
        imports.start()
        self.addCleanup(imports.stop)

    @staticmethod
    def _list(version, kind, *members):
        return {"apiVersion": version, "kind": f"{kind}List", "metadata": {"resourceVersion": "12"}, "items": list(members)}

    def test_reads_fixed_scoped_paths_and_supplies_list_member_type(self):
        import kind_smoke_world_hold as world

        pod = {"metadata": {"name": "world", "namespace": "dev", "uid": "world-uid"}, "spec": {}}
        deployment = {
            "apiVersion": "apps/v1", "kind": "Deployment",
            "metadata": {"name": "game-session", "namespace": "dev", "uid": "session-uid"},
        }
        cluster_role = {"metadata": {"name": "owner", "uid": "owner-uid"}}
        api = object()
        with patch.object(world, "read_current_kind_lists", return_value=(
            self._list("v1", "Pod", pod),
            self._list("apps/v1", "Deployment", deployment),
            self._list("rbac.authorization.k8s.io/v1", "ClusterRole", cluster_role),
        )) as read:
            self.assertEqual(world._read_current_world_objects(api, "pods,deployments,clusterroles"), [
                {**pod, "kind": "Pod", "apiVersion": "v1"}, deployment,
                {**cluster_role, "kind": "ClusterRole", "apiVersion": "rbac.authorization.k8s.io/v1"},
            ])
        read.assert_called_once_with(api, (
            "/api/v1/namespaces/dev/pods",
            "/apis/apps/v1/namespaces/dev/deployments",
            "/apis/rbac.authorization.k8s.io/v1/clusterroles",
        ))
        self.assertNotIn("kind", pod)

    def test_rejects_incomplete_mistyped_aliased_and_foreign_lists(self):
        import kind_smoke_world_hold as world

        metadata = {"name": "world", "namespace": "dev", "uid": "world-uid"}
        pod = {"metadata": metadata}
        document = self._list("v1", "Pod", pod)
        cases = {
            "continue": {**document, "metadata": {"resourceVersion": "12", "continue": "another-page"}},
            "remaining items": {**document, "metadata": {"resourceVersion": "12", "remainingItemCount": 1}},
            "missing resource version": {**document, "metadata": {}},
            "wrong list type": self._list("v1", "Service", pod),
            "wrong member type": self._list("v1", "Pod", {**pod, "kind": "Service"}),
            "wrong member version": self._list("v1", "Pod", {**pod, "apiVersion": "apps/v1"}),
            "duplicate name": self._list("v1", "Pod", pod, pod),
            "wrong namespace": self._list("v1", "Pod", {"metadata": {**metadata, "namespace": "other"}}),
            "invalid UID": self._list("v1", "Pod", {"metadata": {**metadata, "uid": 123}}),
        }
        for name, document in cases.items():
            with (
                self.subTest(name=name),
                patch.object(world, "read_current_kind_lists", return_value=(document,)),
                self.assertRaises(ValueError),
            ):
                world._read_current_world_objects(object(), "pods")

    def test_group_uses_one_pinned_connection_and_refuses_a_closed_connection(self):
        import kind_live_coordination_owner as native

        paths = ("/api/v1/namespaces/dev/pods", "/api/v1/namespaces/dev/services")
        raw = object()
        tls = Mock()
        context = Mock(wrap_socket=Mock(return_value=nullcontext(tls)))
        payload = b'{"items":[]}'
        response = Mock(status=200, chunked=False, length=len(payload), read=Mock(return_value=payload))
        connection = Mock()

        def read_response():
            connection.sock = None
            return nullcontext(response)

        for close in (False, True):
            connection.reset_mock()
            connection.getresponse.side_effect = read_response if close else None
            connection.getresponse.return_value = nullcontext(response)
            with (
                self.subTest(close=close),
                patch.object(native.socket, "create_connection", return_value=nullcontext(raw)) as dial,
                patch.object(native.http.client, "HTTPSConnection", return_value=connection) as create,
            ):
                if close:
                    with self.assertRaisesRegex(RuntimeError, "connection closed"):
                        native.read_current_kind_lists((6443, context), paths)
                else:
                    self.assertEqual(native.read_current_kind_lists((6443, context), paths), ({"items": []},) * 2)
                dial.assert_called_once()
                self.assertEqual(dial.call_args.args, (("127.0.0.1", 6443),))
                create.assert_called_once_with("127.0.0.1", 6443, context=context)
                expected_paths = paths[:1] if close else paths
                self.assertEqual([call.args for call in connection.request.call_args_list], [
                    ("GET", path) for path in expected_paths
                ])
                connection.close.assert_called_once()
        context.wrap_socket.assert_called_with(raw, server_hostname="127.0.0.1", do_handshake_on_connect=False)

    def test_coordination_reads_every_exact_native_resource_in_one_group(self):
        import kind_live_coordination_owner as native

        def member(name):
            return Mock(secret_name=f"{name}-tls", claim_name=f"{name}-data",
                        claim=Mock(volume_name=f"{name}-volume"))

        api = object()
        members = (member("primary"), member("replica"))
        dev = "/api/v1/namespaces/dev"
        policies = "/apis/admissionregistration.k8s.io/v1"
        paths = (
            "/api/v1/namespaces/kube-system", dev, "/api/v1/nodes/fixture-node",
            f"{dev}/pods", "/apis/discovery.k8s.io/v1/namespaces/dev/endpointslices",
            f"{dev}/services/redis-coord", f"{policies}/validatingadmissionpolicies/fixture-fence",
            f"{policies}/validatingadmissionpolicybindings/fixture-fence",
            f"{dev}/secrets/primary-tls", f"{dev}/secrets/replica-tls",
            f"{dev}/persistentvolumeclaims/primary-data", f"{dev}/persistentvolumeclaims/replica-data",
            "/api/v1/persistentvolumes/primary-volume", "/api/v1/persistentvolumes/replica-volume",
        )
        documents = tuple({"witness": path} for path in paths)
        with patch.object(native, "read_current_kind_lists", return_value=documents) as read:
            current = native._read_coordination_resources(api, "fixture-node", members, "fixture-fence")
            read.assert_called_once_with(api, paths)
            self.assertEqual(current["anchor"], documents[0])
            self.assertEqual(current["endpoint_slices"], documents[4])
            self.assertEqual(current["fence_binding"], documents[7])
            self.assertEqual(current["secrets"], dict(zip(("primary-tls", "replica-tls"), documents[8:10], strict=True)))
            self.assertEqual(current["claims"]["replica-data"], documents[11])
            self.assertEqual(current["volumes"]["primary-volume"], documents[12])
            read.return_value = documents[:-1]
            with self.assertRaises(ValueError):
                native._read_coordination_resources(api, "fixture-node", members, "fixture-fence")

    def test_batched_scope_identity_still_checks_the_exact_node_and_namespace(self):
        import kind_native_backing as native

        scope = native.KindBacking.__new__(native.KindBacking)
        scope.cluster = "fixture-run"
        scope.node = "fixture-run-control-plane"
        scope.docker_node_id = "a" * 64
        scope.cluster_uid, scope.namespace_uid, scope.node_uid = (str(UUID(int=i)) for i in (1, 2, 3))
        docker_node = {
            "Id": scope.docker_node_id, "Name": f"/{scope.node}", "State": {"Running": True},
            "Config": {"Labels": {"io.x-k8s.kind.cluster": scope.cluster, "io.x-k8s.kind.role": "control-plane"}},
        }
        anchor = {"metadata": {"name": "kube-system", "uid": scope.cluster_uid}, "status": {"phase": "Active"}}
        namespace = {"metadata": {"name": "dev", "uid": scope.namespace_uid}, "status": {"phase": "Active"}}
        node = {"metadata": {"name": scope.node, "uid": scope.node_uid, "labels": {"kubernetes.io/hostname": scope.node}}}
        identities = Mock(return_value=(anchor, namespace, node))
        with patch.object(native, "run", return_value=json.dumps([docker_node])) as inspect:
            scope.check_scope(read_identities=identities)
            identities.assert_called_once_with()
            self.assertEqual(inspect.call_args.args[0][-3:], ["--type", "container", scope.docker_node_id])
            namespace["metadata"]["uid"] = str(UUID(int=4))
            with self.assertRaisesRegex(RuntimeError, "native Kubernetes identity changed"):
                scope.check_scope(read_identities=identities)

    def test_expired_current_deadline_refuses_before_connect(self):
        import kind_live_coordination_owner as native
        import kind_serial_hold

        def serve(_connection, *, idle_seconds):
            native.read_current_kind_lists((6443, object()), ("/api/v1/namespaces/dev/pods",))

        with (
            patch.object(kind_serial_hold.time, "monotonic", return_value=10),
            patch.object(native.socket, "create_connection") as connect,
            self.assertRaises(kind_serial_hold.TerminalHoldUnavailable),
        ):
            kind_serial_hold._serve_current(Mock(serve=serve), None, 2, 10)
        connect.assert_not_called()


class NativeCurrentReadDeadlineTest(unittest.TestCase):
    def test_parallel_owner_reads_keep_current_and_post_open_context(self):
        import kind_serial_hold

        receiver = Mock(done=Mock(return_value=False))
        post_open_context = (8, receiver)
        workers_started = Barrier(3)
        seen = {}

        def read(name):
            workers_started.wait(timeout=5)
            seen[name] = (
                kind_serial_hold._CURRENT_DEADLINE.get(),
                kind_serial_hold._POST_OPEN_RECEIVER.get(),
                kind_serial_hold.current_read_deadline(),
                kind_serial_hold.post_open_read_deadline(),
                kind_serial_hold.current_read_seconds(9),
            )
            return f"{name}-value"

        def serve(_connection, *, idle_seconds):
            self.assertEqual(idle_seconds, 4)
            token = kind_serial_hold._POST_OPEN_RECEIVER.set(post_open_context)
            try:
                result = kind_serial_hold.parallel_current_reads(
                    account=lambda: read("account"), world=lambda: read("world"), session=lambda: read("session"),
                )
                self.assertEqual(result, {
                    "account": "account-value", "world": "world-value", "session": "session-value",
                })
            finally:
                kind_serial_hold._POST_OPEN_RECEIVER.reset(token)

        with patch.object(kind_serial_hold.time, "monotonic", return_value=5):
            kind_serial_hold._serve_current(Mock(serve=serve), None, 4, 10)

        self.assertEqual(set(seen), {"account", "world", "session"})
        for current_context, carried_context, effective_deadline, post_open_deadline, remaining in seen.values():
            self.assertEqual(current_context, 10)
            self.assertIs(carried_context, post_open_context)
            self.assertEqual(effective_deadline, 8)
            self.assertEqual(post_open_deadline, 8)
            self.assertEqual(remaining, 3)

    def test_parallel_owner_read_failure_returns_no_partial_mapping(self):
        import kind_serial_hold

        failure = RuntimeError("owner read failed")
        finished = Event()
        observed = []

        def successful_read():
            finished.set()
            return "partial-value"

        def failed_read():
            observed.append(finished.wait(timeout=5))
            raise failure

        def serve(_connection, *, idle_seconds):
            self.assertEqual(idle_seconds, 4)
            with self.assertRaises(RuntimeError) as caught:
                kind_serial_hold.parallel_current_reads(
                    account=successful_read, world=failed_read,
                )
            self.assertIs(caught.exception, failure)

        kind_serial_hold._serve_current(Mock(serve=serve), None, 4, 10)
        self.assertEqual(observed, [True])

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


class NativeOwnerMigrationDeadlineTest(unittest.TestCase):
    def test_fenced_game_session_sql_inventory_matches_packaged_driver(self):
        repo = Path(__file__).resolve().parents[3]
        service = repo / "services/game-session-service/src/main"
        driver = service / (
            "java/net/firedevops/firemud/gamesession/repository/CanonicalGameplayMigrationDriverMain.java"
        )
        entries = dict(re.findall(r'Map\.entry\(\s*"([0-9.]+)",\s*"(V[^"]+\.sql)"\)', driver.read_text()))
        scripts = (
            list((service / "resources/db/migration").glob("V*.sql"))
            + list((repo / "services/common-saga/src/main/resources/db/migration/saga").glob("V*.sql"))
        )
        self.assertCountEqual(entries.values(), [script.name for script in scripts])
        installed_smoke = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
            legacy = importlib.import_module("kind_smoke_legacy_migration")
            migrations = importlib.import_module("native_owner_migrations")
        self.assertEqual(len(entries), legacy._EXPECTED_SQL_MIGRATIONS)
        self.assertEqual(
            max(entries, key=lambda value: tuple(map(int, value.split(".")))),
            migrations._FIRST_OPEN_OWNER_TARGETS["game-session-service"][1],
        )

    def test_verified_game_session_migration_reads_actual_version_before_receipt(self):
        from types import SimpleNamespace

        installed_smoke = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
            migrations = importlib.import_module("native_owner_migrations")
        targets = {"game-session-service": ("game_session_service", "1078")}
        backing = {"podUid": "fixture-pod", "gameSessionMigration": {"fixture": "verified"}}
        for live_version in ("1078", "1074"):
            with self.subTest(live_version=live_version):
                tunnel = Mock()
                tunnel.poll.return_value = None
                events = []
                verify = Mock(side_effect=lambda *_, events=events: events.append("verified"))

                def read_version(*_, events=events, live_version=live_version):
                    events.append("version")
                    return live_version + "\n"

                with (
                    patch.dict(os.environ, {}, clear=True),
                    patch.dict(sys.modules, {"kind_smoke_legacy_migration": SimpleNamespace(verify_runtime_migration=verify)}),
                    patch.object(migrations, "commands", return_value=(None, ["kubectl"], None)),
                    patch.object(migrations, "read_json", side_effect=(backing, {"owners": {}})),
                    patch.object(migrations, "postgres_pod", side_effect=lambda *_, timeout=None, events=events: events.append(
                        "pod" if timeout is None else "timed-pod"
                    )),
                    patch.object(migrations, "bound_port", return_value=12345),
                    patch.object(migrations, "save_receipt", return_value="receipt") as receipt,
                    patch.object(migrations, "run", side_effect=read_version) as read,
                    patch.object(migrations.tempfile, "TemporaryFile", return_value=nullcontext(Mock())),
                    patch.object(migrations.subprocess, "Popen", return_value=nullcontext(tunnel)),
                    patch.object(migrations.subprocess, "run") as gradle,
                ):
                    if live_version == "1078":
                        self.assertEqual("receipt", migrations.migrate_owners(
                            Path("/fixture/repo"), Path("/fixture"), targets, "receipt.json",
                        ))
                        receipt.assert_called_once_with(Path("/fixture"), "receipt.json", {
                            "ownerMigrations": {"game-session-service": "1078"},
                            "postgresPodUid": "fixture-pod", "fresh": True,
                        })
                        self.assertEqual(events, ["pod", "timed-pod", "pod", "verified", "version", "pod"])
                    else:
                        with self.assertRaisesRegex(RuntimeError, "owner migration version differs: 1074"):
                            migrations.migrate_owners(Path("/fixture/repo"), Path("/fixture"), targets, "receipt.json")
                        receipt.assert_not_called()
                        self.assertEqual(events, ["pod", "timed-pod", "pod", "verified", "version"])
                    gradle.assert_not_called()
                    verify.assert_called_once_with(["kubectl"], backing["gameSessionMigration"], backing)
                    read.assert_called_once_with([
                        "kubectl", "exec", "postgres", "--", "psql", "-XqAt", "-U", "postgres",
                        "-d", "game_session_service", "-v", "ON_ERROR_STOP=1", "-c",
                        (
                            "SELECT version FROM game_session_service.flyway_schema_history_game_session_service "
                            "WHERE success ORDER BY installed_rank DESC LIMIT 1;"
                        ),
                    ])
                    tunnel.terminate.assert_called_once()
                    tunnel.wait.assert_called_once_with(timeout=12)

    def test_first_open_owner_bindings_require_exact_applied_version_and_pod(self):
        installed_smoke = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
            migrations = importlib.import_module("native_owner_migrations")
        receipt = {
            "ownerMigrations": {"game-session-service": "1078", "world-management-service": "1078"},
            "postgresPodUid": "fixture-pod", "fresh": True,
        }
        raw = json.dumps(receipt).encode()
        digest = "sha256:" + sha256(raw).hexdigest()
        self.assertEqual(migrations.first_open_migration_bindings(raw, "fixture-pod"), [
            {"name": "world-management-service", "version": "1078", "digest": digest},
            {"name": "game-session-service", "version": "1078", "digest": digest},
        ])
        with self.assertRaisesRegex(ValueError, "differ from the installed PostgreSQL receipt"):
            migrations.first_open_migration_bindings(raw, "wrong-pod")
        receipt["ownerMigrations"]["game-session-service"] = "1074"
        with self.assertRaisesRegex(ValueError, "differ from the installed PostgreSQL receipt"):
            migrations.first_open_migration_bindings(json.dumps(receipt).encode(), "fixture-pod")

    def test_fixture_reserves_migration_time_inside_existing_total_cap(self):
        from types import SimpleNamespace

        installed_smoke = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
            migrations = importlib.import_module("native_owner_migrations")
        repo = Path(__file__).resolve().parents[3]
        supervisor_class = runpy.run_path(str(repo / "dev-tools/validation/gradle-run-supervisor.py"))["Supervisor"]
        tunnel = Mock()
        tunnel.__enter__ = Mock(return_value=tunnel)
        tunnel.__exit__ = Mock(return_value=False)
        tunnel.poll.return_value = None
        clock = [100]

        def run_fixture(_command, *, env, timeout, **_kwargs):
            self.assertEqual(300, timeout)
            args = SimpleNamespace(
                root=repo, wrapper_pid=123, wrapper_start="1",
                lock=["exclusive=world"], command=["inert-gradle"],
            )
            globals_ = supervisor_class.__init__.__globals__

            def acquire(_path, _target, _shared):
                clock[0] = 129
                self.assertLess(clock[0], supervisor.deadline)
                return True

            with (
                patch.dict(os.environ, {"CI": "true", "FIREMUD_LOCK_GRADLE_RUN_SECONDS": "44"}, clear=True),
                patch.dict(globals_, {"alive": Mock(return_value=True), "report": Mock()}),
                patch.object(migrations.time, "monotonic", side_effect=lambda: clock[0]),
                patch.object(os, "setsid"),
                patch.object(globals_["signal"], "signal"),
                patch.object(migrations.subprocess, "Popen", return_value=Mock()) as child,
            ):
                self.assertIsNone(supervisor_class(args).run_seconds)
                with patch.dict(os.environ, env, clear=True):
                    supervisor = supervisor_class(args)
                    self.assertFalse(supervisor.local)
                    self.assertEqual(130, supervisor.deadline)
                    self.assertEqual(30, supervisor.grace_seconds)
                    with (
                        patch.object(supervisor, "acquire", side_effect=acquire),
                        patch.object(supervisor, "supervise", return_value=0),
                    ):
                        self.assertEqual(0, supervisor.run())
                    child.assert_called_once()
                    self.assertIsNone(supervisor.run_deadline)
                    self.assertEqual("230", env["FIREMUD_LOCK_GRADLE_RUN_SECONDS"])
                    # In CI the subprocess owns the wall-clock cap, not the lock supervisor.
                    self.assertLess(clock[0], 100 + timeout)
            return SimpleNamespace(returncode=0)

        with (
            patch.dict(os.environ, {"CI": "true"}, clear=True),
            patch.object(migrations, "commands", return_value=(None, ["kubectl"], None)),
            patch.object(migrations, "read_json", side_effect=({"podUid": "fixture-pod"}, {"owners": {"world": "dummy"}})),
            patch.object(migrations, "postgres_pod"),
            patch.object(migrations, "bound_port", return_value=12345),
            patch.object(migrations, "save_receipt", return_value="receipt") as receipt,
            patch.object(migrations, "run", return_value="1070.5\n"),
            patch.object(migrations.tempfile, "TemporaryFile", return_value=nullcontext(Mock())),
            patch.object(migrations.subprocess, "Popen", return_value=tunnel),
            patch.object(migrations.subprocess, "run", side_effect=run_fixture),
        ):
            self.assertEqual(
                "receipt",
                migrations.migrate_owners(repo, Path("/fixture"), {"world": ("world", "1070.5")}, "receipt.json"),
            )
        receipt.assert_called_once_with(
            Path("/fixture"), "receipt.json",
            {"ownerMigrations": {"world": "1070.5"}, "postgresPodUid": "fixture-pod", "fresh": True},
        )
        tunnel.terminate.assert_called_once_with()
        tunnel.wait.assert_called_once_with(timeout=12)


    def test_tunnel_start_waits_for_live_forwarder_within_original_bound(self):
        installed_smoke = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
            migrations = importlib.import_module("native_owner_migrations")
        tunnel = Mock()
        tunnel.poll.return_value = None
        clock = [100.0]
        self.assertEqual(15, migrations.TUNNEL_START_SECONDS)
        deadline = clock[0] + migrations.TUNNEL_START_SECONDS

        def read(_fd, _count, _offset):
            return b"Forwarding from 127.0.0.1:12345 -> 5432\n" if clock[0] >= 114.5 else b""

        def sleep(seconds):
            self.assertGreater(seconds, 0)
            self.assertLessEqual(seconds, 0.1)
            clock[0] += seconds

        with (
            patch.object(migrations.time, "monotonic", side_effect=lambda: clock[0]),
            patch.object(migrations.time, "sleep", side_effect=sleep),
            patch.object(migrations.os, "pread", side_effect=read),
        ):
            self.assertEqual(12345, migrations.bound_port(tunnel, 7, deadline))
        self.assertGreaterEqual(clock[0], 114.5)
        self.assertLess(clock[0], deadline)

    def test_tunnel_start_rejects_dead_forwarder_before_or_after_read(self):
        installed_smoke = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
            migrations = importlib.import_module("native_owner_migrations")
        for polls, expected_reads in (([1], 0), ([None, 1], 1)):
            with self.subTest(polls=polls):
                tunnel = Mock()
                tunnel.poll.side_effect = polls
                with (
                    patch.object(migrations.time, "monotonic", return_value=100.0),
                    patch.object(migrations.time, "sleep") as sleep,
                    patch.object(migrations.os, "pread",
                        return_value=b"Forwarding from 127.0.0.1:12345 -> 5432\n") as read,
                    self.assertRaisesRegex(RuntimeError, "exited before binding"),
                ):
                    migrations.bound_port(tunnel, 7, 106.0)
                self.assertEqual(expected_reads, read.call_count)
                sleep.assert_not_called()

    def test_tunnel_start_rejects_readiness_observed_at_expiry(self):
        installed_smoke = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
            migrations = importlib.import_module("native_owner_migrations")
        tunnel = Mock()
        tunnel.poll.return_value = None
        clock = [100.0]

        def read(_fd, _count, _offset):
            clock[0] = 106.0
            return b"Forwarding from 127.0.0.1:12345 -> 5432\n"

        with (
            patch.object(migrations.time, "monotonic", side_effect=lambda: clock[0]),
            patch.object(migrations.time, "sleep") as sleep,
            patch.object(migrations.os, "pread", side_effect=read) as output,
            self.assertRaisesRegex(RuntimeError, "did not bind"),
        ):
            migrations.bound_port(tunnel, 7, 106.0)
        output.assert_called_once()
        sleep.assert_not_called()

    def test_tunnel_start_caps_last_sleep_and_refuses_unbound_expiry(self):
        installed_smoke = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
            migrations = importlib.import_module("native_owner_migrations")
        tunnel = Mock()
        tunnel.poll.return_value = None
        clock = [105.96]

        def sleep(seconds):
            self.assertAlmostEqual(0.04, seconds)
            clock[0] += seconds

        with (
            patch.object(migrations.time, "monotonic", side_effect=lambda: clock[0]),
            patch.object(migrations.time, "sleep", side_effect=sleep) as wait,
            patch.object(migrations.os, "pread", return_value=b"") as read,
            self.assertRaisesRegex(RuntimeError, "did not bind"),
        ):
            migrations.bound_port(tunnel, 7, 106.0)
        read.assert_called_once()
        wait.assert_called_once()

    def test_tunnel_start_refuses_final_owner_or_liveness_failure(self):
        for failure in ("owner", "tunnel", "expiry"):
            with self.subTest(failure=failure):
                self._assert_tunnel_start_rejects_final_failure(failure)

    def _assert_tunnel_start_rejects_final_failure(self, failure):
        installed_smoke = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
            migrations = importlib.import_module("native_owner_migrations")
        tunnel = Mock()
        tunnel.__enter__ = Mock(return_value=tunnel)
        tunnel.__exit__ = Mock(return_value=False)
        tunnel.poll.return_value = None
        output = Mock()
        output.fileno.return_value = 7
        clock = [100.0]
        deadline = clock[0] + migrations.TUNNEL_START_SECONDS
        backing = {"podUid": "fixture-pod"}
        owner_calls = []

        def start(*_args, **_kwargs):
            clock[0] = 100.25
            return tunnel

        def check_owner(_kube, _backing, **kwargs):
            owner_calls.append(kwargs)
            self.assertEqual(backing, _backing)
            if len(owner_calls) == 1:
                self.assertEqual({}, kwargs)
                return
            self.assertAlmostEqual(deadline - 100.25, kwargs["timeout"])
            if failure == "owner":
                raise RuntimeError("synthetic owner changed")
            if failure == "tunnel":
                tunnel.poll.return_value = 1
            if failure == "expiry":
                clock[0] = deadline

        with (
            patch.dict(os.environ, {"CI": "true"}, clear=True),
            patch.object(migrations, "commands", return_value=(None, ["kubectl"], None)),
            patch.object(migrations, "read_json",
                side_effect=(backing, {"owners": {"world": "dummy"}})),
            patch.object(migrations, "postgres_pod", side_effect=check_owner),
            patch.object(migrations, "bound_port", return_value=12345) as bound,
            patch.object(migrations, "save_receipt") as receipt,
            patch.object(migrations, "run") as read,
            patch.object(migrations.time, "monotonic", side_effect=lambda: clock[0]),
            patch.object(migrations.tempfile, "TemporaryFile", return_value=nullcontext(output)),
            patch.object(migrations.subprocess, "Popen", side_effect=start),
            patch.object(migrations.subprocess, "run") as exercise,
            self.assertRaises(RuntimeError),
        ):
            migrations.migrate_owners(Path("/fixture-repo"), Path("/fixture"),
                {"world": ("world", "1070.5")}, "receipt.json")
        bound.assert_called_once_with(tunnel, 7, deadline)
        self.assertEqual(2, len(owner_calls))
        exercise.assert_not_called()
        read.assert_not_called()
        receipt.assert_not_called()
        if failure == "tunnel":
            tunnel.terminate.assert_not_called()
        else:
            tunnel.terminate.assert_called_once_with()
            tunnel.wait.assert_called_once_with(timeout=12)

    def test_bounded_postgres_owner_read_preserves_exact_receipt_and_deletion_checks(self):
        installed_smoke = Path(__file__).with_name("installed-smoke")
        with patch.object(sys, "path", [str(installed_smoke), *sys.path]):
            support = importlib.import_module("native_catalog_support")
        kube = ["inert-kubectl"]
        backing = {"podUid": "fixture-owner"}
        expected = {"metadata": {"uid": "fixture-owner"}}
        for response, valid in (
            (expected, True),
            ({"metadata": {"uid": "different"}}, False),
            ({"metadata": {"uid": "fixture-owner", "deletionTimestamp": "fixture-time"}}, False),
        ):
            with self.subTest(response=response):
                with patch.object(support, "run", return_value=json.dumps(response)) as read:
                    if valid:
                        self.assertEqual(expected, support.postgres_pod(kube, backing, timeout=0.25))
                    else:
                        with self.assertRaisesRegex(RuntimeError, "does not match its installation receipt"):
                            support.postgres_pod(kube, backing, timeout=0.25)
                read.assert_called_once_with(kube + ["get", "pod", "postgres", "-o", "json"], timeout=0.25)

if __name__ == "__main__":
    unittest.main()
