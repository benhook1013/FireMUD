#!/usr/bin/env python3
"""Offline shapes for all authored held-LOGIN workloads using inert inputs."""

import json
import unittest
from copy import deepcopy
from pathlib import Path
from unittest.mock import patch

from kind_application_inputs import decode_interpolated_compose_json, resolve_kind_inputs
from kind_application_manifest import (
    FILE_REFERENCES,
    GAME_DESIGN_TLS_FILES,
    GAME_DESIGN_TLS_REFERENCE,
    INITIAL_ADMISSION_CAPABILITY,
    RECEIVER_MARKER,
    _configure_runtime_catalog_reader,
    _reject_authored_catalog_activation,
    build_kind_manifest,
    fixture_profile_selector,
    preserve_local_fixture_default,
    receiver_address_marker,
    volume_name,
)
from kind_application_mapping import map_workloads

NAMESPACE = "isolated-kind"
HERE = Path(__file__).resolve().parent
INVENTORY = HERE.parent.parent / "deploy" / "held-login-compose-inventory.json"
IMAGE = "example.invalid/fire@sha256:" + "a" * 64


def _profile():
    inventory = json.loads(INVENTORY.read_text())
    normalized = inventory["renderedInventory"]
    mapping = map_workloads(inventory, dict.fromkeys(normalized["workloads"], IMAGE))
    rendered = {"services": {}, "networks": {"default": {}}, "volumes": {name: {} for name in normalized["volumes"]}}
    inputs = {"resources": [], "environment": {}, "podVolumes": {}}
    # Replay the authored field and mount census with inert values and payloads.
    for name, plan in mapping["workloads"].items():
        services = rendered["services"]
        fields = {
            "build": {"context": "/repo", "dockerfile": "docker/pg-dump-cron.Dockerfile"},
            "command": None,
            "cpus": "0.5",
            "depends_on": {"postgres": {"condition": "service_started", "required": True}},
            "entrypoint": None,
            "env_file": [{"path": "/repo/.env", "required": True}],
            "environment": dict.fromkeys(plan["environmentKeys"], "inert"),
            "healthcheck": {
                "test": ["CMD-SHELL", "check-health"],
                "start_period": "1m30s",
                "interval": "10s",
                "timeout": "5s",
                "retries": 5,
            },
            "image": "compose-selector:fixture",
            "mem_limit": "512m",
            "networks": {"default": None},
            "ports": [{"target": 8080, "published": "18444", "mode": "ingress", "protocol": "tcp"}],
            "pull_policy": "never",
            "restart": "unless-stopped",
            "tmpfs": ["/tmp"],
            "user": "0:0",
            "volumes": [],
        }
        services[name] = {key: fields[key] for key in plan["composeConfigFields"]}
        environment = services[name].get("environment", {})
        # Use the ordinary local-mTLS overlay values for declared inputs
        # whose exact values the catalog reader validates; keep all other
        # fixture data inert.
        for key, value in {
            "FIREMUD_GRPC_WORKLOAD_NAMESPACE": "dev",
            "GRPC_SERVER_TLS_ENABLED": "true",
            "GRPC_SERVER_CLIENT_AUTH": "REQUIRE",
            "FIREMUD_GRPC_CA_CERT_PATH": "/app/certs/ca.crt",
            "FIREMUD_GRPC_CERT_CHAIN_PATH": "/app/certs/client.crt",
            "FIREMUD_GRPC_PRIVATE_KEY_PATH": "/app/certs/client.key",
        }.items():
            if key in environment:
                environment[key] = value
        if environment:
            inputs["resources"].append(
                {
                    "apiVersion": "v1",
                    "kind": "Secret",
                    "metadata": {"name": f"env-{name}", "namespace": NAMESPACE},
                    "immutable": True,
                    "stringData": environment.copy(),
                }
            )
            inputs["environment"][name] = f"env-{name}"
        else:
            inputs["environment"][name] = None
        inputs["podVolumes"][name] = []
        for mount in plan["mounts"]:
            reference = mount["volumeRef"]
            origin, _, source = reference.partition(":")
            services[name]["volumes"].append(
                {
                    "target": mount["target"],
                    "type": "volume" if origin == "volume" else "bind",
                    "source": source if origin == "volume" else f"/fixture/{origin}/{source}",
                    "read_only": mount["readOnly"],
                }
            )
            identifier = volume_name(reference)
            if reference == GAME_DESIGN_TLS_REFERENCE:
                items = [{"key": filename, "path": filename, "mode": 0o444} for filename in GAME_DESIGN_TLS_FILES]
                volume = {"name": identifier, "secret": {"secretName": identifier, "items": items}}
                inputs["resources"].append(
                    {
                        "apiVersion": "v1",
                        "kind": "Secret",
                        "metadata": {"name": identifier, "namespace": NAMESPACE},
                        "immutable": True,
                        "stringData": dict.fromkeys(GAME_DESIGN_TLS_FILES, "inert"),
                    }
                )
            elif reference in FILE_REFERENCES:
                basename = Path(source).name
                capability = reference == INITIAL_ADMISSION_CAPABILITY
                mode = 0o444 if capability else 0o555
                projection = {"items": [{"key": basename, "path": basename, "mode": mode}]}
                if capability:
                    volume = {"name": identifier, "secret": {"secretName": identifier, **projection}}
                else:
                    volume = {"name": identifier, "configMap": {"name": identifier, **projection}}
                if not any(resource["metadata"]["name"] == identifier for resource in inputs["resources"]):
                    inputs["resources"].append(
                        {
                            "apiVersion": "v1",
                            "kind": "Secret" if capability else "ConfigMap",
                            "metadata": {"name": identifier, "namespace": NAMESPACE},
                            "immutable": True,
                            ("stringData" if capability else "data"): {basename: "inert"},
                        }
                    )
            elif mapping["volumes"][reference]["kind"] == "IsolatedRunStorage":
                volume = {"name": identifier, "persistentVolumeClaim": {"claimName": identifier}}
                if not any(resource["metadata"]["name"] == identifier for resource in inputs["resources"]):
                    inputs["resources"].append(
                        {
                            "apiVersion": "v1",
                            "kind": "PersistentVolumeClaim",
                            "metadata": {"name": identifier, "namespace": NAMESPACE},
                            "spec": {"accessModes": ["ReadWriteOnce"], "resources": {"requests": {"storage": "1Gi"}}},
                        }
                    )
            else:
                volume = {"name": identifier, "configMap": {"name": identifier}}
                if not any(resource["metadata"]["name"] == identifier for resource in inputs["resources"]):
                    inputs["resources"].append(
                        {
                            "apiVersion": "v1",
                            "kind": "ConfigMap",
                            "metadata": {"name": identifier, "namespace": NAMESPACE},
                            "immutable": True,
                            "data": (
                                dict.fromkeys(("client.crt", "client.key", "ca.crt"), "inert")
                                if mount["target"] == "/app/certs" and reference == f"run:certificates/workloads/{name}"
                                else {"fixture": "inert"}
                            ),
                        }
                    )
            inputs["podVolumes"][name].append(volume)
    rendered["services"]["account-service"]["entrypoint"] = ["/bin/bash", "/pre-v1/pre-v1-account-entrypoint.sh"]
    rendered["services"]["minio-setup"]["entrypoint"] = ["sh", "-c", "echo $ASSET_STORE_BUCKET"]
    rendered["services"]["postgres"]["entrypoint"] = ["/usr/local/bin/firemud-postgres-data-layout-entrypoint.sh"]
    rendered["services"]["postgres"]["command"] = ["postgres", "-c", "max_connections=200"]
    rendered["services"]["pre-v1-jwt-materializer"]["entrypoint"] = ["/bin/sh", "-c"]
    rendered["services"]["pre-v1-jwt-materializer"]["command"] = ["echo inert"]
    rendered["services"]["postgres"]["healthcheck"] = {"test": ["CMD", "pg_isready", "-U", "inert"]}
    rendered["services"]["game-session-service"]["networks"] = {"default": {"ipv4_address": "172.30.0.20"}}
    rendered["services"]["game-session-service"]["ports"].append({"target": 8444, "published": "18444"})
    return rendered, mapping, inputs


class KindApplicationManifestTest(unittest.TestCase):
    def test_authored_spring_json_nested_objects_and_lists(self):
        harmless = '{"other":' * 120 + '[["fixture-text"]]' + '}' * 120
        _reject_authored_catalog_activation("game-session-service", {"SPRING_APPLICATION_JSON": harmless})
        selected = '{"spring":{"profiles":{"include":[["run-owned-kind-runtime-catalog"]]}}}'
        with self.assertRaisesRegex(ValueError, "explicit fixture opt-in"):
            _reject_authored_catalog_activation("game-session-service", {"SPRING_APPLICATION_JSON": selected})

    def test_spring_json_decoder_failures_remain_validation_errors(self):
        with self.assertRaisesRegex(ValueError, "valid Spring application input"):
            _reject_authored_catalog_activation("game-session-service", {"SPRING_APPLICATION_JSON": "{"})
        with (
            patch("kind_application_manifest.json.loads", side_effect=RecursionError),
            self.assertRaisesRegex(ValueError, "valid Spring application input"),
        ):
            _reject_authored_catalog_activation("game-session-service", {"SPRING_APPLICATION_JSON": "{}"})

    def setUp(self):
        self.rendered, self.mapping, self.inputs = _profile()

    def build(self):
        return build_kind_manifest(NAMESPACE, self.rendered, self.mapping, self.inputs, repo_root="/fixture/repo", run_root="/fixture/run")

    def test_catalog_profile_only_changes_the_four_readers_in_the_disposable_run(self):
        for resource in self.inputs["resources"]:
            resource["metadata"]["namespace"] = "dev"
        baseline = build_kind_manifest(
            "dev", self.rendered, self.mapping, self.inputs, repo_root="/fixture/repo", run_root="/fixture/run"
        )
        baseline_snapshot = deepcopy(baseline)
        enabled = build_kind_manifest(
            "dev", self.rendered, self.mapping, self.inputs,
            repo_root="/fixture/repo", run_root="/fixture/run", enable_runtime_catalog_reads=True,
        )
        self.assertEqual(baseline, baseline_snapshot)
        self.assertEqual(len(baseline_snapshot), len(enabled))
        readers = {
            "automation-scripting-service", "entity-management-service",
            "social-groups-service", "world-management-service",
        }
        observed = set()
        for before, rendered in zip(baseline_snapshot, enabled, strict=True):
            after = deepcopy(rendered)
            if after["kind"] == "Pod" and after["metadata"]["name"] in readers:
                observed.add(after["metadata"]["name"])
                self.assertNotIn("env", before["spec"]["containers"][0])
                environment = after["spec"]["containers"][0].pop("env")
                self.assertEqual([entry["name"] for entry in environment], ["SPRING_APPLICATION_JSON"])
                self.assertEqual(
                    json.loads(environment[0]["value"]),
                    {
                        "spring": {
                            "profiles": {"include": ["run-owned-kind-runtime-catalog"]},
                            "grpc": {"server": {"ssl": {
                                "enabled": True, "secure": True, "bundle": "firemud-grpc", "client-auth": "REQUIRE",
                            }}},
                            "ssl": {"bundle": {"pem": {"firemud-grpc": {
                                "keystore": {
                                    "certificate": "file:/app/certs/client.crt",
                                    "private-key": "file:/app/certs/client.key",
                                },
                                "truststore": {"certificate": "file:/app/certs/ca.crt"},
                            }}}},
                        },
                        "firemud": {
                            "auth": {"grpc": {"interceptor-enabled": True}},
                            "grpc": {"workload-namespace": "dev"},
                            "smoke": {"kind-runtime-catalog": {"enabled": True}},
                        },
                    },
                )
            self.assertEqual(before, after)
        self.assertEqual(observed, readers)

    def test_enabled_catalog_reader_preserves_default_from_generated_secret(self):
        workload = "entity-management-service"
        for resource in self.inputs["resources"]:
            resource["metadata"]["namespace"] = "dev"
        service = self.rendered["services"][workload]
        service["environment"]["SPRING_PROFILES_DEFAULT"] = "local-fixture"
        generated = resolve_kind_inputs(
            "dev",
            {"services": {workload: service}},
            {"workloads": {workload: dict(self.mapping["workloads"][workload], mounts=[])}, "volumes": {}},
            {},
        )
        (secret,) = generated["resources"]
        self.assertIn("SPRING_PROFILES_DEFAULT", secret["data"])
        self.assertNotIn("stringData", secret)
        previous = self.inputs["environment"][workload]
        self.inputs["resources"] = [
            item for item in self.inputs["resources"]
            if (item["kind"], item["metadata"]["name"]) != ("Secret", previous)
        ] + [secret]
        self.inputs["environment"][workload] = generated["environment"][workload]
        enabled = build_kind_manifest(
            "dev", self.rendered, self.mapping, self.inputs,
            repo_root="/fixture/repo", run_root="/fixture/run", enable_runtime_catalog_reads=True,
        )
        (reader,) = [item for item in enabled if (item["kind"], item["metadata"]["name"]) == ("Pod", workload)]
        (entry,) = reader["spec"]["containers"][0]["env"]
        self.assertEqual(entry["name"], "SPRING_APPLICATION_JSON")
        self.assertEqual(
            json.loads(entry["value"])["spring"]["profiles"]["include"],
            ["run-owned-kind-runtime-catalog", "local-fixture"],
        )

    def test_catalog_activation_must_not_be_authored_in_any_reader_secret(self):
        readers = {
            "automation-scripting-service", "entity-management-service",
            "social-groups-service", "world-management-service", "game-session-service",
        }
        for name in sorted(readers):
            with self.subTest(name=name):
                settings = next(
                    item["stringData"] for item in self.inputs["resources"]
                    if item["metadata"]["name"] == self.inputs["environment"][name]
                )
                environment = self.rendered["services"][name]["environment"]
                key = "FIREMUD_SMOKE_KIND_RUNTIME_CATALOG_ENABLED"
                settings[key] = environment[key] = "false"
                try:
                    with self.assertRaisesRegex(ValueError, f"{name} runtime catalog activation.*explicit"):
                        build_kind_manifest(
                            NAMESPACE, self.rendered, self.mapping, self.inputs,
                            repo_root="/fixture/repo", run_root="/fixture/run",
                        )
                finally:
                    del settings[key], environment[key]

    def test_catalog_reader_rejects_explicit_plaintext_listener_input(self):
        for service in (
            "automation-scripting-service", "entity-management-service",
            "social-groups-service", "world-management-service",
        ):
            with self.subTest(service=service):
                for key in (
                    "GRPC_SERVER_TLS_ENABLED",
                    "GRPCSERVERTLSENABLED",
                    "SPRING_GRPC_SERVER_SSL_ENABLED",
                    "spring.grpc.server.ssl.enabled",
                ):
                    with self.assertRaisesRegex(ValueError, "runtime catalog settings collide"):
                        _configure_runtime_catalog_reader({}, service, {"stringData": {key: "false"}})
                for secret in (
                    None,
                    {"stringData": {
                        "GRPC_SERVER_TLS_ENABLED": "true",
                        "SPRING_GRPC_SERVER_SSL_ENABLED": "true",
                    }},
                ):
                    container = {}
                    _configure_runtime_catalog_reader(container, service, secret)
                    (override,) = container["env"]
                    self.assertEqual(override["name"], "SPRING_APPLICATION_JSON")
                    settings = json.loads(override["value"])
                    self.assertIs(settings["spring"]["grpc"]["server"]["ssl"]["enabled"], True)

    def test_mixed_case_environment_profile_selectors_keep_their_boundaries(self):
        self.assertEqual(fixture_profile_selector("Spring_Profiles_Active", "active"), "")
        self.assertEqual(fixture_profile_selector("Spring_Profiles_Default", "default"), "")
        self.assertIsNone(fixture_profile_selector("SpringProfiles_Active", "active"))
        self.assertIsNone(fixture_profile_selector("Spring.Profiles.Active", "active"))
        self.assertTrue(preserve_local_fixture_default({"Spring_Profiles_Default": "local-fixture"}))
        self.assertFalse(preserve_local_fixture_default({
            "Spring_Profiles_Active": "default", "SPRING_PROFILES_DEFAULT": "local-fixture",
        }))

    def test_catalog_reader_preserves_explicit_default_only_fixture_profile(self):
        for profiles, included in (
            ({}, ["run-owned-kind-runtime-catalog"]),
            ({"SPRING_PROFILES_DEFAULT": "default"}, ["run-owned-kind-runtime-catalog"]),
            ({"SPRING_PROFILES_DEFAULT": "local-fixture"},
             ["run-owned-kind-runtime-catalog", "local-fixture"]),
            ({"SPRING_PROFILES_DEFAULT_0": "default", "SPRING_PROFILES_DEFAULT_1_": "local-fixture"},
             ["run-owned-kind-runtime-catalog", "local-fixture"]),
            ({"SPRING_PROFILES_DEFAULT": "local-fixture", "SPRING_PROFILES_ACTIVE": "default"},
             ["run-owned-kind-runtime-catalog"]),
            ({"SPRING_PROFILES_ACTIVE_0": "local-fixture"}, ["run-owned-kind-runtime-catalog"]),
        ):
            with self.subTest(profiles=profiles):
                container = {}
                _configure_runtime_catalog_reader(container, "world-management-service", {"stringData": profiles})
                settings = json.loads(container["env"][0]["value"])
                self.assertEqual(settings["spring"]["profiles"]["include"], included)
                self.assertEqual(settings["spring"]["grpc"]["server"]["ssl"]["client-auth"], "REQUIRE")

    def test_catalog_reader_refuses_sparse_or_ambiguous_default_selectors(self):
        for profiles in (
            {"SPRING_PROFILES_DEFAULT_1": "local-fixture"},
            {"SPRING_PROFILES_DEFAULT_0": "default", "SPRING_PROFILES_DEFAULT_2_": "local-fixture"},
            {"SPRING_PROFILES_DEFAULT_0": "default", "SPRING_PROFILES_DEFAULT_0_": "local-fixture"},
            {"SPRING_PROFILES_DEFAULT_1": "local-fixture", "SPRING_PROFILES_ACTIVE": "default"},
        ):
            with self.subTest(profiles=profiles), self.assertRaisesRegex(ValueError, "contiguous and unique"):
                _configure_runtime_catalog_reader({}, "world-management-service", {"stringData": profiles})

    def test_catalog_reader_requires_the_owned_verified_mtls_settings(self):
        for service in (
            "automation-scripting-service", "entity-management-service",
            "social-groups-service", "world-management-service",
        ):
            allowed = {
                "SPRING_GRPC_SERVER_SSL_SECURE": "true",
                "SPRING_GRPC_SERVER_SSL_BUNDLE": "firemud-grpc",
                "SPRING_GRPC_SERVER_SSL_CLIENTAUTH": "require",
                "GRPC_SERVER_CLIENT_AUTH": "REQUIRE",
                "FIREMUD_GRPC_CA_CERT_PATH": "/app/certs/ca.crt",
                "FIREMUD_GRPC_CERT_CHAIN_PATH": "/app/certs/client.crt",
                "FIREMUD_GRPC_PRIVATE_KEY_PATH": "/app/certs/client.key",
            }
            for key, value in (
                ("SPRING_GRPC_SERVER_SSL_SECURE", "false"),
                ("SPRING_GRPC_SERVER_SSL_BUNDLE", "other-bundle"),
                ("SPRING_GRPC_SERVER_SSL_CLIENTAUTH", "none"),
                ("spring.grpc.server.ssl.client-auth", "optional"),
                ("FIREMUD_GRPC_CA_CERT_PATH", "/fixture/other-ca.crt"),
                ("spring.ssl.bundle.pem[firemud-grpc].truststore.certificate", "/fixture/other-ca.crt"),
            ):
                with self.subTest(service=service, key=key), self.assertRaisesRegex(ValueError, "settings collide"):
                    _configure_runtime_catalog_reader({}, service, {"stringData": {key: value}})
            container = {}
            _configure_runtime_catalog_reader(container, service, {"stringData": allowed})
            settings = json.loads(container["env"][0]["value"])["spring"]
            self.assertEqual(settings["grpc"]["server"]["ssl"], {
                "enabled": True, "secure": True, "bundle": "firemud-grpc", "client-auth": "REQUIRE",
            })
            pem = settings["ssl"]["bundle"]["pem"]["firemud-grpc"]
            self.assertEqual(pem["truststore"], {"certificate": "file:/app/certs/ca.crt"})
            self.assertEqual(pem["keystore"], {
                "certificate": "file:/app/certs/client.crt", "private-key": "file:/app/certs/client.key",
            })

    def test_catalog_profile_refuses_foreign_namespace_and_conflicting_settings(self):
        with self.assertRaisesRegex(ValueError, "exact disposable dev namespace"):
            build_kind_manifest(
                NAMESPACE, self.rendered, self.mapping, self.inputs,
                repo_root="/fixture/repo", run_root="/fixture/run", enable_runtime_catalog_reads=True,
            )
        for resource in self.inputs["resources"]:
            resource["metadata"]["namespace"] = "dev"
        settings = next(
            item for item in self.inputs["resources"]
            if item["metadata"]["name"] == self.inputs["environment"]["world-management-service"]
        )
        environment = self.rendered["services"]["world-management-service"]["environment"]
        for key, value, diagnostic in (
            ("SPRING_PROFILES_INCLUDE", "other", "settings collide"),
            ("JDK_JAVA_OPTIONS", "-Duser.timezone=UTC", "activation must come from the explicit fixture opt-in"),
            ("JAVA_TOOL_OPTIONS", "-Duser.timezone=UTC", "activation must come from the explicit fixture opt-in"),
            ("_JAVA_OPTIONS", "-Duser.timezone=UTC", "activation must come from the explicit fixture opt-in"),
            ("SPRING_PROFILES_ACTIVE_0", "prod", "settings collide"),
            ("SPRING_PROFILES_DEFAULT_0", "prod", "settings collide"),
            ("FIREMUD_AUTH_GRPC_INTERCEPTOR_ENABLED", "false", "settings collide"),
            ("FIREMUD_GRPC_WORKLOAD_NAMESPACE", "foreign", "settings collide"),
        ):
            with self.subTest(key=key):
                original = settings["stringData"].get(key)
                settings["stringData"][key] = environment[key] = value
                try:
                    with self.assertRaisesRegex(ValueError, f"world-management-service runtime catalog {diagnostic}"):
                        build_kind_manifest(
                            "dev", self.rendered, self.mapping, self.inputs,
                            repo_root="/fixture/repo", run_root="/fixture/run", enable_runtime_catalog_reads=True,
                        )
                finally:
                    if original is None:
                        del settings["stringData"][key], environment[key]
                    else:
                        settings["stringData"][key] = environment[key] = original

    def test_catalog_reader_preserves_equivalent_fixture_default_selectors(self):
        service = "world-management-service"
        for key in (
            "SPRING_PROFILES_DEFAULT", "spring.profiles.default", "spring_profiles_default",
            "SPRING_PROFILES_DEFAULT_0", "spring_profiles_default_0_",
        ):
            with self.subTest(key=key):
                container = {}
                _configure_runtime_catalog_reader(container, service, {"stringData": {key: "local-fixture"}})
                profiles = json.loads(container["env"][0]["value"])["spring"]["profiles"]
                self.assertEqual(profiles["include"], ["run-owned-kind-runtime-catalog", "local-fixture"])
        for alias in ("SPRINGPROFILES_ACTIVE", "SPRINGPROFILESACTIVE"):
            container = {}
            _configure_runtime_catalog_reader(container, service, {"stringData": {
                "spring_profiles_default": "local-fixture", alias: "default",
            }})
            profiles = json.loads(container["env"][0]["value"])["spring"]["profiles"]
            self.assertEqual(profiles["include"], ["run-owned-kind-runtime-catalog", "local-fixture"])
        container = {}
        _configure_runtime_catalog_reader(container, service, {"stringData": {
            "spring.profiles.default": "local-fixture",
            "SPRING_PROFILES_ACTIVE": "default",
        }})
        profiles = json.loads(container["env"][0]["value"])["spring"]["profiles"]
        self.assertEqual(profiles["include"], ["run-owned-kind-runtime-catalog"])
        with self.assertRaisesRegex(ValueError, "Multiple fixture default-profile selectors"):
            _configure_runtime_catalog_reader({}, service, {"stringData": {
                "spring.profiles.default": "local-fixture",
                "SPRING_PROFILES_DEFAULT": "default",
            }})

    def test_resolved_file_projection_uses_explicit_item_path(self):
        bindings = {}
        for workload, plan in self.mapping["workloads"].items():
            by_name = {volume["name"]: volume for volume in self.inputs["podVolumes"][workload]}
            for mount in plan["mounts"]:
                reference = mount["volumeRef"]
                bindings[reference] = {
                    key: value for key, value in by_name[volume_name(reference)].items() if key != "name"
                }
        resources = deepcopy(self.inputs["resources"])
        for resource in resources:
            if resource["kind"] == "PersistentVolumeClaim":
                resource["spec"]["storageClassName"] = "disposable-local"
        reference = INITIAL_ADMISSION_CAPABILITY
        bindings[reference] = {
            "projected": {
                "sources": [
                    {
                        "secret": {
                            "name": "fixture-projected",
                            "items": [
                                {"key": "token", "path": "capability.json"},
                            ],
                        }
                    }
                ],
                "defaultMode": 0o444,
            }
        }
        resources.append(
            {
                "apiVersion": "v1",
                "kind": "Secret",
                "metadata": {"name": "fixture-projected", "namespace": NAMESPACE},
                "immutable": True,
                "stringData": {"token": "inert"},
            }
        )
        self.inputs = resolve_kind_inputs(NAMESPACE, self.rendered, self.mapping, bindings, resources=resources)
        mounts = {
            pod["metadata"]["name"]: (mount["subPath"], mount["mountPath"], mount["readOnly"])
            for pod in self.build()
            if pod["kind"] == "Pod"
            for container in pod["spec"]["containers"]
            for mount in container.get("volumeMounts", [])
            if mount["name"] == volume_name(reference)
        }
        authored = json.loads(INVENTORY.read_text())["renderedInventory"]["workloads"]
        expected = {
            workload: ("capability.json", target, mode == "ro")
            for workload, row in authored.items()
            for mount_type, source, target, mode in row.get("mounts", [])
            if mount_type == "bind" and source == reference
        }
        self.assertTrue(expected, "authored workload census must contain fixture capability consumers")
        self.assertEqual(mounts, expected)

    def test_capability_projection_checks_item_mode_before_volume_default(self):
        identifier = volume_name(INITIAL_ADMISSION_CAPABILITY)
        volume = next(item for item in self.inputs["podVolumes"]["game-design-service"] if item["name"] == identifier)
        projection = volume["secret"]
        item = projection["items"][0]
        projection["defaultMode"] = 0o400
        self.assertTrue(self.build())  # Explicit 0444 item overrides the volume default.
        item.pop("mode")
        with self.assertRaisesRegex(ValueError, "capability file with mode 0444"):
            self.build()
        projection["defaultMode"] = 0o444
        self.assertTrue(self.build())
        for mode in (0o000, 0o440, 0o600):
            with self.subTest(mode=mode):
                item["mode"] = mode
                with self.assertRaisesRegex(ValueError, "capability file with mode 0444"):
                    self.build()
        item.pop("mode")
        projection.pop("defaultMode")
        with self.assertRaisesRegex(ValueError, "capability file with mode 0444"):
            self.build()
        # The installed fixture also has an immutable ConfigMap projection;
        # preserve it and perform the same mode check.
        volume["configMap"] = {"name": projection["secretName"], "items": [item]}
        del volume["secret"]
        item["mode"] = 0o444
        config = {
            "apiVersion": "v1",
            "kind": "ConfigMap",
            "metadata": {"name": projection["secretName"], "namespace": NAMESPACE},
            "immutable": True,
            "data": {item["key"]: "inert"},
        }
        self.inputs["resources"].append(config)
        manifest = self.build()
        self.assertIn(config, manifest)
        pod = next(obj for obj in manifest if obj["kind"] == "Pod" and obj["metadata"]["name"] == "game-design-service")
        self.assertIn(volume, pod["spec"]["volumes"])
        item["mode"] = 0o644
        with self.assertRaisesRegex(ValueError, "capability file with mode 0444"):
            self.build()

    def test_game_design_certificates_require_effective_read_mode(self):
        for workload in ("game-session-service", "world-management-service"):
            with self.subTest(workload=workload):
                self.setUp()
                identifier = volume_name(f"run:certificates/workloads/{workload}/client.crt")
                volume = next(vol for vol in self.inputs["podVolumes"]["game-design-service"] if vol["name"] == identifier)
                config = volume["configMap"]
                item = config["items"][0]
                config["defaultMode"] = 0o000
                item["mode"] = 0o444
                self.assertTrue(self.build())
                item.pop("mode")
                with self.assertRaisesRegex(ValueError, "readable projected client certificate"):
                    self.build()
                config["defaultMode"] = 0o444
                self.assertTrue(self.build())
                item["mode"] = 0o400
                with self.assertRaisesRegex(ValueError, "readable projected client certificate"):
                    self.build()

    def test_cmd_probe_requires_executable_but_allows_empty_arguments(self):
        health = self.rendered["services"]["postgres"]["healthcheck"]
        health["test"] = ["CMD", ""]
        with self.assertRaisesRegex(ValueError, "unsupported Compose healthcheck command"):
            self.build()
        health["test"] = ["CMD", "check-health", ""]
        pod = next(obj for obj in self.build() if obj["kind"] == "Pod" and obj["metadata"]["name"] == "postgres")
        self.assertEqual(pod["spec"]["containers"][0]["readinessProbe"]["exec"]["command"], ["check-health", ""])

    def test_required_startup_overrides_cannot_fall_back_to_image_defaults(self):
        for name, field in (
            ("postgres", "entrypoint"),
            ("postgres", "command"),
            ("account-service", "entrypoint"),
            ("minio-setup", "entrypoint"),
            ("pre-v1-jwt-materializer", "entrypoint"),
            ("pre-v1-jwt-materializer", "command"),
        ):
            for missing_value in ("missing", None, [], [""]):
                with self.subTest(name=name, field=field, missing_value=missing_value):
                    self.setUp()
                    service = self.rendered["services"][name]
                    if missing_value == "missing":
                        service.pop(field)
                    else:
                        service[field] = missing_value
                    with self.assertRaisesRegex(ValueError, f"{name} requires normalized nonempty argv for {field}"):
                        self.build()

    def test_empty_shell_probe_requires_explicit_disable(self):
        health = self.rendered["services"]["postgres"]["healthcheck"]
        for body in ("", " \t"):
            health["test"] = ["CMD-SHELL", body]
            with self.subTest(body=body), self.assertRaisesRegex(ValueError, "unsupported Compose healthcheck command"):
                self.build()
        for disabled in ({"test": ["NONE"]}, {"disable": True, "test": ["CMD-SHELL", ""]}):
            self.rendered["services"]["postgres"]["healthcheck"] = disabled
            pod = next(item for item in self.build() if item["kind"] == "Pod" and item["metadata"]["name"] == "postgres")
            self.assertNotIn("readinessProbe", pod["spec"]["containers"][0])

    def test_readiness_preserves_effective_shell_dollar_syntax(self):
        self.rendered["services"]["postgres"]["healthcheck"]["test"] = ["CMD-SHELL", 'test "$$" -gt 1']
        pod = next(item for item in self.build() if item["kind"] == "Pod" and item["metadata"]["name"] == "postgres")
        self.assertEqual(
            pod["spec"]["containers"][0]["readinessProbe"]["exec"]["command"],
            ["/bin/sh", "-c", 'test "$$$$" -gt 1'],
        )

    def test_owner_supplied_roots_match_normalized_mounts(self):
        for service in self.rendered["services"].values():
            for mount in service.get("volumes", []):
                if mount["type"] == "bind":
                    mount["source"] = mount["source"].replace("/fixture/", "/owner-fixture/", 1)
        manifest = build_kind_manifest(
            NAMESPACE, self.rendered, self.mapping, self.inputs,
            repo_root="/owner-fixture/repo", run_root="/owner-fixture/run",
        )
        self.assertTrue(manifest)

    def test_startup_marker_binds_the_observed_pod_and_signer_fixture(self):
        pod = {
            "metadata": {"name": "game-session-service", "namespace": NAMESPACE, "uid": "owned-pod"},
            "status": {"podIP": "10.244.0.20"},
        }
        marker = receiver_address_marker(NAMESPACE, pod, "owned-pod", "10.244.0.20")
        self.assertTrue(marker["immutable"])
        self.assertEqual(marker["data"], {"pod-ip": "10.244.0.20", "pod-uid": "owned-pod"})
        with self.assertRaisesRegex(ValueError, "does not match"):
            receiver_address_marker(NAMESPACE, pod, "owned-pod", "10.244.0.21")
        with self.assertRaisesRegex(ValueError, "does not match"):
            receiver_address_marker(NAMESPACE, pod, "replacement", "10.244.0.20")

    def test_compose_extensions_are_not_resource_kinds(self):
        expected = self.build()
        self.rendered["x-service-healthcheck"] = {"test": ["CMD", "inert"]}
        self.assertEqual(self.build(), expected)
        self.rendered["configs"] = {}
        with self.assertRaisesRegex(ValueError, "resource inventory"):
            self.build()

    def test_namespace_accepts_a_digit_but_service_labels_still_require_letters(self):
        namespace = "1-fixture"
        for resource in self.inputs["resources"]:
            resource["metadata"]["namespace"] = namespace
        manifest = build_kind_manifest(namespace, self.rendered, self.mapping, self.inputs, repo_root="/fixture/repo", run_root="/fixture/run")
        self.assertTrue(all(item["metadata"]["namespace"] == namespace for item in manifest))
        pod = {
            "metadata": {"name": "game-session-service", "namespace": namespace, "uid": "owned-pod"},
            "status": {"podIP": "10.244.0.20"},
        }
        marker = receiver_address_marker(namespace, pod, "owned-pod", "10.244.0.20")
        self.assertEqual(marker["metadata"]["namespace"], namespace)
        with self.assertRaises(ValueError):
            build_kind_manifest("Uppercase", self.rendered, self.mapping, self.inputs, repo_root="/fixture/repo", run_root="/fixture/run")
        for workloads in (
            self.rendered["services"],
            self.mapping["workloads"],
            self.inputs["environment"],
            self.inputs["podVolumes"],
        ):
            workloads["0-invalid"] = workloads.pop("minio-setup")
        with self.assertRaisesRegex(ValueError, "0-invalid has unsupported"):
            build_kind_manifest(namespace, self.rendered, self.mapping, self.inputs, repo_root="/fixture/repo", run_root="/fixture/run")

    def test_interpolated_compose_argv_is_decoded_before_kubernetes_escaping(self):
        self.rendered["services"]["minio-setup"]["entrypoint"][-1] = "echo $$ASSET_STORE_BUCKET"
        self.rendered = decode_interpolated_compose_json(json.dumps(self.rendered))
        minio_setup = next(
            item for item in self.build() if item["kind"] == "Pod" and item["metadata"]["name"] == "minio-setup"
        )
        self.assertEqual(minio_setup["spec"]["containers"][0]["command"], ["sh", "-c", "echo $$ASSET_STORE_BUCKET"])

    def test_staged_receiver_marker_is_reserved(self):
        self.inputs["resources"].append(
            {
                "apiVersion": "v1",
                "kind": "ConfigMap",
                "metadata": {"name": "game-session-receiver-address", "namespace": NAMESPACE},
                "immutable": True,
            }
        )
        with self.assertRaisesRegex(ValueError, "marker is reserved"):
            self.build()

    def test_staged_receiver_rejects_colliding_effective_environment(self):
        name = "game-session-service"
        env = self.rendered["services"][name]["environment"]
        secret = next(item for item in self.inputs["resources"]
                      if item["metadata"]["name"] == self.inputs["environment"][name])
        for key in ("FIREMUD_KIND_POD_IP", "FIREMUD_KIND_POD_UID"):
            with self.subTest(key=key):
                env[key] = secret["stringData"][key] = "not-disclosed-sentinel"
                with self.assertRaisesRegex(ValueError, "reserved Pod identity") as caught:
                    self.build()
                self.assertNotIn(env[key], str(caught.exception))
                del env[key], secret["stringData"][key]
        self.build()

    def test_environment_secret_matches_current_render_without_disclosure(self):
        env = self.rendered["services"]["account-service"]["environment"]
        key = next(iter(env))
        env[key] = "inert-current-value"
        with self.assertRaises(ValueError) as rejected:
            self.build()
        self.assertNotIn(env[key], str(rejected.exception))

    def test_digest_pinning_requires_a_complete_image_reference(self):
        for prefix in ("registry.example:5000/workload:release", "example.invalid/team/workload"):
            self.mapping["workloads"]["minio-setup"]["image"] = prefix + "@sha256:" + ("a" * 64)
            self.build()
        self.mapping["workloads"]["minio-setup"]["image"] = "workload:one:two@sha256:" + ("a" * 64)
        with self.assertRaisesRegex(ValueError, "digest-pinned image"):
            self.build()

    def test_resolved_env_file_can_introduce_an_environment_mapping(self):
        redis = self.rendered["services"]["redis-cache"]
        redis.pop("env_file")
        redis["environment"] = {"SOURCE_SETTING": "ordinary"}
        self.inputs["resources"].append(
            {
                "apiVersion": "v1",
                "kind": "Secret",
                "metadata": {"name": "env-redis-cache", "namespace": NAMESPACE},
                "immutable": True,
                "stringData": redis["environment"],
            }
        )
        self.inputs["environment"]["redis-cache"] = "env-redis-cache"
        pod = next(item for item in self.build() if item["kind"] == "Pod" and item["metadata"]["name"] == "redis-cache")
        self.assertEqual(pod["spec"]["containers"][0]["envFrom"], [{"secretRef": {"name": "env-redis-cache"}}])

    def test_game_session_projected_mtls_requires_readable_effective_modes(self):
        name = "game-session-service"
        identifier = volume_name(f"run:certificates/workloads/{name}")
        volume = next(vol for vol in self.inputs["podVolumes"][name] if vol["name"] == identifier)
        config = volume["configMap"]
        config["defaultMode"] = 0o400
        with self.assertRaisesRegex(ValueError, f"{name} requires readable projected mTLS files"):
            self.build()
        synthetic = next(obj for obj in self.inputs["resources"] if obj["metadata"]["name"] == identifier)
        paths = ("client.crt", "client.key", "ca.crt")
        synthetic["data"] = {path: "inert" for path in paths}
        config["items"] = []
        config["defaultMode"] = 0o444
        self.assertTrue(self.build())
        del synthetic["data"]["client.key"]
        with self.assertRaisesRegex(ValueError, f"{name} requires readable projected mTLS files"):
            self.build()
        synthetic["data"]["client.key"] = "inert"
        config["defaultMode"] = 0o400
        config["items"] = [{"key": path, "path": path, "mode": 0o444} for path in paths]
        self.assertTrue(self.build())
        config["items"][1]["mode"] = 0o400
        with self.assertRaisesRegex(ValueError, f"{name} requires readable projected mTLS files"):
            self.build()
        config["items"][1]["mode"] = 0o444
        extra = {**synthetic, "metadata": {**synthetic["metadata"], "name": "extra-inert-projection"},
                 "data": {"unrelated": "inert"}}
        self.inputs["resources"].append(extra)
        self.inputs["podVolumes"][name].remove(volume)
        self.inputs["podVolumes"][name].append({
            "name": identifier,
            "projected": {"defaultMode": 0o400, "sources": [
                {"configMap": {"name": identifier, "items": config["items"]}},
                {"configMap": {"name": "extra-inert-projection"}},
            ]},
        })
        self.assertTrue(self.build())

    def test_complete_fixed_pod_manifest(self):
        manifest = self.build()
        pods = {resource["metadata"]["name"]: resource for resource in manifest if resource["kind"] == "Pod"}
        self.assertEqual(pods.keys(), self.mapping["workloads"].keys())
        self.assertEqual(len(pods), 21)
        self.assertTrue(all(resource["metadata"]["namespace"] == NAMESPACE for resource in manifest))
        for name, pod in pods.items():
            spec = pod["spec"]
            self.assertEqual(spec["restartPolicy"], "Never")
            self.assertIs(spec["automountServiceAccountToken"], False)
            self.assertIs(spec["enableServiceLinks"], False)
            self.assertEqual(len(spec["containers"]), 1)
            container = spec["containers"][0]
            self.assertEqual(container["name"], name)
            self.assertEqual(container["image"], IMAGE)
            self.assertEqual(container["imagePullPolicy"], "Never")
            declared_mounts = {
                mount["target"]: mount["readOnly"] for mount in self.mapping["workloads"][name]["mounts"]
            }
            if name == "game-design-service":
                del declared_mounts["/app/certs"]
                declared_mounts.update({f"/app/certs/{filename}": True for filename in GAME_DESIGN_TLS_FILES})
            for path in self.rendered["services"][name].get("tmpfs", []):
                declared_mounts[path] = False
            if name == "game-session-service":
                declared_mounts["/run/firemud-kind-startup"] = True
            actual_mounts = container.get("volumeMounts", [])
            self.assertEqual(len(actual_mounts), len(declared_mounts), name)
            self.assertEqual(
                {mount["mountPath"]: mount.get("readOnly", False) for mount in actual_mounts},
                declared_mounts,
                name,
            )
            self.assertIs(container["securityContext"]["allowPrivilegeEscalation"], False)
            self.assertNotIn("livenessProbe", container)
            self.assertNotIn("startupProbe", container)
        encoded = json.dumps(manifest)
        for unsupported in ("hostPath", "serviceAccountToken", "hostPort", "NodePort", "docker.sock"):
            self.assertNotIn(unsupported, encoded)
        account = pods["account-service"]["spec"]["containers"][0]
        self.assertEqual(account["securityContext"]["runAsUser"], 0)
        self.assertEqual(account["securityContext"]["runAsGroup"], 0)
        self.assertEqual(account["command"], self.rendered["services"]["account-service"]["entrypoint"])
        self.assertEqual(account["resources"]["limits"], {"cpu": "500m", "memory": "512Mi"})
        self.assertEqual(account["envFrom"], [{"secretRef": {"name": "env-account-service"}}])
        self.assertEqual(account["readinessProbe"]["initialDelaySeconds"], 90)
        self.assertEqual(account["readinessProbe"]["exec"]["command"], ["/bin/sh", "-c", "check-health"])
        self.assertEqual(
            pods["minio-setup"]["spec"]["containers"][0]["command"], ["sh", "-c", "echo $$ASSET_STORE_BUCKET"]
        )
        postgres = pods["postgres"]["spec"]["containers"][0]
        self.assertEqual(postgres["command"], ["/usr/local/bin/firemud-postgres-data-layout-entrypoint.sh"])
        self.assertEqual(postgres["args"], ["postgres", "-c", "max_connections=200"])
        materializer = pods["pre-v1-jwt-materializer"]["spec"]["containers"][0]
        self.assertEqual(materializer["command"], ["/bin/sh", "-c"])
        self.assertEqual(materializer["args"], ["echo inert"])
        self.assertNotIn("args", account)
        self.assertNotIn("command", pods["game-design-service"]["spec"]["containers"][0])
        self.assertEqual(postgres["readinessProbe"]["exec"]["command"], ["pg_isready", "-U", "inert"])
        self.assertIn(
            {
                "name": volume_name("repo:docker/postgres-data-layout-entrypoint.sh"),
                "mountPath": "/usr/local/bin/firemud-postgres-data-layout-entrypoint.sh",
                "readOnly": True,
                "subPath": "postgres-data-layout-entrypoint.sh",
            },
            postgres["volumeMounts"],
        )
        self.assertIn(
            {"name": "compose-tmp", "emptyDir": {"medium": "Memory"}},
            pods["pre-v1-jwt-materializer"]["spec"]["volumes"],
        )
        receiver = pods["game-session-service"]["spec"]
        self.assertIn(
            {"name": RECEIVER_MARKER, "configMap": {"name": RECEIVER_MARKER, "optional": True}},
            receiver["volumes"],
        )
        self.assertEqual(receiver["containers"][0]["env"][0]["valueFrom"]["fieldRef"]["fieldPath"], "status.podIP")
        self.assertIn("exec /usr/local/bin/start-service.sh", receiver["containers"][0]["command"][-1])
        services = {
            resource["metadata"]["name"]: resource["spec"] for resource in manifest if resource["kind"] == "Service"
        }
        self.assertTrue(all(service["type"] == "ClusterIP" for service in services.values()))
        self.assertEqual([item["port"] for item in services["game-session-service"]["ports"]], [6565, 8080, 8444])
        self.assertEqual([item["port"] for item in services["pre-v1-kube-api"]["ports"]], [6443])
        self.assertNotIn("minio-setup", services)
        annotations = pods["game-session-service"]["metadata"]["annotations"]
        self.assertEqual(annotations["firemud.dev/compose-fixed-ip"], "172.30.0.20")
        self.assertEqual(
            json.loads(annotations["firemud.dev/compose-start-dependencies"]), {"postgres": "service_started"}
        )
        self.assertIn("firemud.dev/compose-build", pods["pg-dump-cron"]["metadata"]["annotations"])

    def test_game_design_pins_immutable_regular_tls_files(self):
        identifier = volume_name(GAME_DESIGN_TLS_REFERENCE)
        pod = next(
            obj for obj in self.build() if obj["kind"] == "Pod" and obj["metadata"]["name"] == "game-design-service"
        )
        mounts = pod["spec"]["containers"][0]["volumeMounts"]
        self.assertEqual(
            [mount for mount in mounts if mount["name"] == identifier],
            [
                {"name": identifier, "mountPath": f"/app/certs/{filename}", "readOnly": True, "subPath": filename}
                for filename in GAME_DESIGN_TLS_FILES
            ],
        )

        volume = next(item for item in self.inputs["podVolumes"]["game-design-service"] if item["name"] == identifier)
        source = next(
            resource for resource in self.inputs["resources"] if resource["metadata"]["name"] == identifier
        )
        ca = next(item for item in volume["secret"]["items"] if item["path"] == "ca.crt")
        source["stringData"]["root-ca"] = source["stringData"].pop("ca.crt")
        ca["key"] = "root-ca"
        renamed = next(
            obj for obj in self.build() if obj["kind"] == "Pod" and obj["metadata"]["name"] == "game-design-service"
        )
        self.assertEqual(
            [mount["subPath"] for mount in renamed["spec"]["containers"][0]["volumeMounts"] if mount["name"] == identifier],
            list(GAME_DESIGN_TLS_FILES),
        )
        ca["mode"] = 0o400
        with self.assertRaisesRegex(ValueError, "requires readable projected mTLS files"):
            self.build()
        ca["mode"] = 0o644
        with self.assertRaisesRegex(ValueError, "requires a read-only projected TLS file"):
            self.build()
        source["stringData"]["ca.crt"] = source["stringData"].pop("root-ca")
        del volume["secret"]["items"]
        with self.assertRaisesRegex(ValueError, "set the projection defaultMode or item mode to 0444"):
            self.build()
        volume["secret"]["defaultMode"] = 0o444
        implicit = next(
            obj for obj in self.build() if obj["kind"] == "Pod" and obj["metadata"]["name"] == "game-design-service"
        )
        self.assertEqual(
            [mount["subPath"] for mount in implicit["spec"]["containers"][0]["volumeMounts"] if mount["name"] == identifier],
            list(GAME_DESIGN_TLS_FILES),
        )

    def test_refuses_missing_and_unsafe_inputs(self):
        for name, break_inputs, expected in (
            ("missing environment", lambda: self.inputs["environment"].pop("account-service"), "21 workloads"),
            (
                "unknown environment",
                lambda: self.inputs["environment"].update({"account-service": "absent"}),
                "immutable",
            ),
            ("missing volume", lambda: self.inputs["podVolumes"]["postgres"].clear(), "missing a resolved volume"),
            (
                "hostPath",
                lambda: self.inputs["podVolumes"]["postgres"][0].update({"hostPath": {"path": "/"}}),
                "isolated",
            ),
            (
                "file projection",
                lambda: self.inputs["podVolumes"]["postgres"][0]["configMap"].pop("items"),
                "file item",
            ),
            ("privilege", lambda: self.rendered["services"]["postgres"].update({"privileged": True}), "unsupported"),
        ):
            with self.subTest(name=name):
                self.setUp()
                break_inputs()
                with self.assertRaisesRegex(ValueError, expected):
                    self.build()


if __name__ == "__main__":
    unittest.main()
