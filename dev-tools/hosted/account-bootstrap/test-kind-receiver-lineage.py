import json
import unittest
from copy import deepcopy
from dataclasses import replace
from hashlib import sha256

from kind_application_custody import OwnerImageIdentity, OwnerObservedImage
from kind_application_manifest import (
    ANNOTATION_PREFIX,
    RECEIVER_COMMAND,
    RECEIVER_IDENTITY_ENV,
    RECEIVER_MARKER,
    RECEIVER_MOUNT,
    receiver_address_marker,
)
from kind_coordination_tls import receiver_coordination_prefix, receiver_coordination_reference
from kind_first_open_storage import (
    first_open_database_reference,
    first_open_storage_environment,
    stage_first_open_game_session_storage,
)
from kind_receiver_deployments import (
    FIRST_OPEN_CAPTURE_SELECTOR,
    ReceiverDeploymentInput,
    build_receiver_deployments,
    stage_protected_pod_uid,
)
from kind_receiver_lineage import ReceiverPin, account_database_reference, verify_receiver_lineages


def object_(kind, api, name, uid, namespace=None):
    return {"kind": kind, "apiVersion": api, "metadata": {"name": name, "uid": uid, "namespace": namespace}}


def owner(kind, name, uid):
    return {"apiVersion": "apps/v1", "kind": kind, "name": name, "uid": uid, "controller": True}


class FixtureReceiverTest(unittest.TestCase):
    def setUp(self):
        self.namespace = "fixture"
        self.pins, self.observed = {}, {}
        for n, name in enumerate(("account-service", "game-session-service"), 1):
            duid, ruid, puid = f"deployment-{n}", f"replica-{n}", f"pod-{n}"
            image, ip, cid = "example.invalid/receiver@sha256:" + ("a" * 64), f"10.9.0.{n}", f"cri-{n}"
            plain = {"app": name}
            hashed = {**plain, "pod-template-hash": "fixture"}
            env = [{"name": "FIREMUD_JWT_VERIFIER_CONFIG", "value": "{}"}, {"name": "OPTIONAL_SETTING", "value": ""}]
            if name == "account-service":
                env.insert(1, {"name": "FIREMUD_PRE_V1_SIGNER_READER_GID", "value": "27001"})
            env_digest = sha256(json.dumps(env, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
            spec = {
                "restartPolicy": "Always",
                "automountServiceAccountToken": False,
                "enableServiceLinks": False,
                "containers": [{"name": name, "image": image, "env": env, "restartPolicy": "Never"}],
            }
            dep = object_("Deployment", "apps/v1", name, duid, "fixture")
            dep["metadata"]["generation"] = 1
            dep["status"] = {"observedGeneration": 1, "updatedReplicas": 1}
            replica_name = f"{name}-selected"
            rs = object_("ReplicaSet", "apps/v1", replica_name, ruid, "fixture")
            rs["metadata"]["ownerReferences"] = [owner("Deployment", name, duid)]
            for resource, labels in ((dep, plain), (rs, hashed)):
                resource["spec"] = {
                    "replicas": 1,
                    "selector": {"matchLabels": labels},
                    "template": {"metadata": {"labels": labels}, "spec": deepcopy(spec)},
                }
            pod = object_("Pod", "v1", name, puid, "fixture")
            pod["metadata"].update(labels=hashed, ownerReferences=[owner("ReplicaSet", replica_name, ruid)])
            pod["spec"] = {**deepcopy(spec), "nodeName": "kind"}
            pod["status"] = {
                "phase": "Running",
                "podIP": ip,
                "containerStatuses": [
                    {"name": name, "imageID": image, "containerID": cid, "state": {"running": {}}},
                ],
            }
            self.pins[name] = ReceiverPin(
                duid, 1, replica_name, ruid, plain, "fixture", 1, image, env_digest, {puid: (ip, cid)}
            )
            self.observed[name] = dep, rs, [pod]

    def use_installed_namespace(self):
        self.namespace = "dev"
        for deployment, replica_set, pods in self.observed.values():
            for resource in (deployment, replica_set, *pods):
                resource["metadata"]["namespace"] = self.namespace

    def verify(self, witness, owner_images=None):
        return verify_receiver_lineages(
            self.namespace,
            "ns",
            object_("Namespace", "v1", self.namespace, "ns"),
            "kind",
            "node",
            object_("Node", "v1", "kind", "node"),
            self.pins,
            self.observed,
            require_mutation_exclusion=witness,
            owner_images=owner_images,
        )

    def test_two_independent_pinned_lineages(self):
        calls = []

        def witness(*held):
            calls.append(held)
            return True

        self.assertEqual(self.verify(witness).pods, {name: pin.pods for name, pin in self.pins.items()})
        self.assertEqual(calls, [("ns", "node", frozenset(("deployment-1", "deployment-2")))] * 2)

    def test_installed_account_requires_exact_database_secret_reference_at_every_level(self):
        self.use_installed_namespace()
        name = "account-service"
        deployment, replica_set, (pod,) = self.observed[name]
        specs = (deployment["spec"]["template"]["spec"], replica_set["spec"]["template"]["spec"], pod["spec"])
        reference = account_database_reference()
        for spec in specs:
            spec["containers"][0]["env"].append(deepcopy(reference))
        self.pins[name] = replace(self.pins[name], account_database_credential=True)
        self.verify(lambda *_: True)

        for spec in specs:
            entry = spec["containers"][0]["env"][-1]
            entry["valueFrom"]["secretKeyRef"]["name"] = "substituted-account-secret"
            with self.assertRaises(ValueError):
                self.verify(lambda *_: True)
            spec["containers"][0]["env"][-1] = deepcopy(reference)
            entry = spec["containers"][0]["env"][-1]
            entry["valueFrom"]["secretKeyRef"]["key"] = "substituted-key"
            with self.assertRaises(ValueError):
                self.verify(lambda *_: True)

            env = spec["containers"][0]["env"]
            env[-1] = {"name": reference["name"], "value": "fixture-literal"}
            with self.assertRaises(ValueError):
                self.verify(lambda *_: True)
            env.pop()
            with self.assertRaises(ValueError):
                self.verify(lambda *_: True)
            env.append(deepcopy(reference))
        self.verify(lambda *_: True)

    def test_receiver_cannot_use_the_other_replicaset_name_with_its_own_uid(self):
        other_rs = self.observed["account-service"][1]["metadata"]
        _, rs, (pod,) = self.observed["game-session-service"]
        for identity in (rs["metadata"], pod["metadata"]["ownerReferences"][0]):
            with self.subTest(uid=identity["uid"]):
                selected_name = identity["name"]
                self.assertNotEqual(selected_name, other_rs["name"])
                identity["name"] = other_rs["name"]
                try:
                    with self.assertRaises(ValueError):
                        self.verify(lambda *_: True)
                finally:
                    identity["name"] = selected_name
        self.verify(lambda *_: True)

    def test_explicit_service_account_token_opt_out_is_required_at_each_level(self):
        dep, rs, (pod,) = self.observed["account-service"]
        specs = (dep["spec"]["template"]["spec"], rs["spec"]["template"]["spec"], pod["spec"])
        for level, spec in enumerate(specs):
            with self.subTest(level=level):
                token_opt_out = spec.pop("automountServiceAccountToken")
                try:
                    with self.assertRaises(ValueError):
                        self.verify(lambda *_: True)
                finally:
                    spec["automountServiceAccountToken"] = token_opt_out
        self.verify(lambda *_: True)

    def test_explicit_service_link_opt_out_is_required_at_each_level(self):
        for workload, (dep, rs, (pod,)) in self.observed.items():
            specs = (dep["spec"]["template"]["spec"], rs["spec"]["template"]["spec"], pod["spec"])
            for level, spec in enumerate(specs):
                with self.subTest(workload=workload, level=level):
                    del spec["enableServiceLinks"]
                    with self.assertRaises(ValueError):
                        self.verify(lambda *_: True)
                    spec["enableServiceLinks"] = True
                    with self.assertRaises(ValueError):
                        self.verify(lambda *_: True)
                    spec["enableServiceLinks"] = False
        self.verify(lambda *_: True)

    def test_regular_receiver_restart_never_is_required_at_every_lineage_level(self):
        for workload, (dep, rs, (pod,)) in self.observed.items():
            specs = (dep["spec"]["template"]["spec"], rs["spec"]["template"]["spec"], pod["spec"])
            for level, spec in enumerate(specs):
                with self.subTest(workload=workload, level=level):
                    container = spec["containers"][0]
                    del container["restartPolicy"]
                    with self.assertRaises(ValueError):
                        self.verify(lambda *_: True)
                    container["restartPolicy"] = "Always"
                    with self.assertRaises(ValueError):
                        self.verify(lambda *_: True)
                    container["restartPolicy"] = "Never"
                    container["restartPolicyRules"] = [{"action": "Restart"}]
                    with self.assertRaises(ValueError):
                        self.verify(lambda *_: True)
                    del container["restartPolicyRules"]
        self.verify(lambda *_: True)

    def test_kubernetes_omitted_empty_literal_matches_canonical_digest(self):
        dep, rs, (pod,) = self.observed["account-service"]
        specs = (dep["spec"]["template"]["spec"], rs["spec"]["template"]["spec"], pod["spec"])
        for spec in specs:
            spec["containers"][0]["env"][-1].pop("value")
        self.verify(lambda *_: True)
        specs[-1]["containers"][0]["env"][-1]["valueFrom"] = {}
        with self.assertRaises(ValueError):
            self.verify(lambda *_: True)

    def test_witness_and_literal_config_are_required(self):
        with self.assertRaises(ValueError):
            self.verify(lambda *_: False)
        self.observed["account-service"][2][0]["spec"]["containers"][0]["env"] = [
            {"name": "MODE", "value": "different"},
        ]
        with self.assertRaises(ValueError):
            self.verify(lambda *_: True)

    def test_protected_coordination_requires_the_exact_pinned_credential_reference(self):
        self.use_installed_namespace()
        name = "account-service"
        dep, rs, (pod,) = self.observed[name]
        prefix = receiver_coordination_prefix(name)
        ref = receiver_coordination_reference(name)
        specs = (dep["spec"]["template"]["spec"], rs["spec"]["template"]["spec"], pod["spec"])
        for spec in specs:
            env = spec["containers"][0]["env"]
            env.extend((
                {"name": prefix + "INSTALLED_CA_PEM_BASE64", "value": "cHVibGlj"},
                {"name": prefix + "INSTALLED_CA_SHA256", "value": "a" * 64},
                deepcopy(ref),
            ))
        with self.assertRaises(ValueError):
            self.verify(lambda *_: True)
        literals = specs[0]["containers"][0]["env"][:-1]
        digest = sha256(json.dumps(literals, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
        self.pins[name] = replace(self.pins[name], literal_env_sha256=digest, coordination_credential=True)
        self.assertEqual(self.verify(lambda *_: True).pods[name], self.pins[name].pods)
        observed_ref = specs[-1]["containers"][0]["env"][-1]
        observed_ref["valueFrom"]["secretKeyRef"]["name"] = "play-coordination-game-session-service"
        with self.assertRaises(ValueError):
            self.verify(lambda *_: True)

    def _rendered_readiness(self):
        # Keep the checked-in renderer and the verifier bound to the same
        # real command shape without running that command.
        guarded = "game-session-service"
        authored = ["/bin/check-ready", "inert argument"]
        pods, inputs = {}, {}
        for workload, (deployment, _, _) in self.observed.items():
            spec = deepcopy(deployment["spec"]["template"]["spec"])
            spec["restartPolicy"] = "Never"
            (container,) = spec["containers"]
            del container["restartPolicy"]
            metadata = {"name": workload, "namespace": "fixture", "labels": {"firemud.dev/workload": workload}}
            pin = self.pins[workload]
            inputs[workload] = ReceiverDeploymentInput(pin.image, None, container["env"], pin.literal_env_sha256)
            if workload == guarded:
                metadata["annotations"] = {ANNOTATION_PREFIX + "receiver-address-marker": RECEIVER_MARKER}
                container["command"] = RECEIVER_COMMAND.copy()
                container["readinessProbe"] = {"exec": {"command": authored}}
                container["env"] = deepcopy(RECEIVER_IDENTITY_ENV)
                container["volumeMounts"] = [{"name": RECEIVER_MARKER, "mountPath": RECEIVER_MOUNT, "readOnly": True}]
                spec["volumes"] = [{"name": RECEIVER_MARKER, "configMap": {"name": RECEIVER_MARKER, "optional": True}}]
            else:
                container["env"] = []
            pods[workload] = {"kind": "Pod", "apiVersion": "v1", "metadata": metadata, "spec": spec}
        deployment = build_receiver_deployments("fixture", pods, inputs)[guarded]
        (container,) = deployment["spec"]["template"]["spec"]["containers"]
        return container["readinessProbe"]

    def _stage_game_session(self):
        dep, rs, (pod,) = self.observed["game-session-service"]
        readiness = self._rendered_readiness()
        for spec in (dep["spec"]["template"]["spec"], rs["spec"]["template"]["spec"], pod["spec"]):
            container = spec["containers"][0]
            container["command"] = RECEIVER_COMMAND.copy()
            container["readinessProbe"] = deepcopy(readiness)
            container["env"] = [*deepcopy(RECEIVER_IDENTITY_ENV), *container["env"]]
            container["volumeMounts"] = [
                {"name": RECEIVER_MARKER, "mountPath": RECEIVER_MOUNT, "readOnly": True},
            ]
            spec["volumes"] = [
                {"name": RECEIVER_MARKER, "configMap": {"name": RECEIVER_MARKER, "optional": True}},
            ]
            stage_protected_pod_uid(spec)
        pod["metadata"]["name"] = "game-session-service-fixture-abcde"
        return pod

    def test_authored_exec_probe_remains_bound_through_lineage_and_marker(self):
        pod = self._stage_game_session()
        lineage = self.verify(lambda *_: True)
        proof = lineage.staged_game_session["pod-2"]
        self.assertEqual(proof.readiness_command[-2:], ("/bin/check-ready", "inert argument"))
        self.assertEqual(proof.readiness_command, tuple(pod["spec"]["containers"][0]["readinessProbe"]["exec"]["command"]))
        self.assertTrue(proof.matches(pod))
        marker = receiver_address_marker(self.namespace, pod, "pod-2", "10.9.0.2", verified_receiver=proof)
        self.assertEqual(marker["data"], {"pod-uid": "pod-2", "pod-ip": "10.9.0.2"})

    def test_agreement_without_the_owned_readiness_guard_is_rejected(self):
        pod = self._stage_game_session()
        dep, rs, _ = self.observed["game-session-service"]
        specs = (dep["spec"]["template"]["spec"], rs["spec"]["template"]["spec"], pod["spec"])
        probes = [spec["containers"][0]["readinessProbe"]["exec"] for spec in specs]
        exact = probes[0]["command"]
        for label, alternate in (
            ("unwrapped", exact[4:]),
            ("missing authored argv", exact[:4]),
            ("different wrapper identity", [*exact[:3], "inert-alternate-token", *exact[4:]]),
        ):
            with self.subTest(label=label):
                for probe in probes:
                    probe["command"] = alternate.copy()
                with self.assertRaisesRegex(ValueError, "fixture receiver lineage"):
                    self.verify(lambda *_: True)
        for probe in probes:
            probe["command"] = exact.copy()
        self.assertIn("pod-2", self.verify(lambda *_: True).staged_game_session)

    def test_generated_marker_requires_verified_staged_pod(self):
        pod = self._stage_game_session()
        dep, rs, _ = self.observed["game-session-service"]
        with self.assertRaises(ValueError):
            receiver_address_marker("fixture", pod, "pod-2", "10.9.0.2")
        for spec in (dep["spec"]["template"]["spec"], rs["spec"]["template"]["spec"], pod["spec"]):
            uid_volume = spec["volumes"].pop()
            with self.assertRaises(ValueError):
                self.verify(lambda *_: True)
            spec["volumes"].append(uid_volume)
            uid_mount = spec["containers"][0]["volumeMounts"][-1]
            uid_mount["readOnly"] = False
            with self.assertRaises(ValueError):
                self.verify(lambda *_: True)
            uid_mount["readOnly"] = True
        required_items = [{"key": name, "path": name} for name in ("pod-uid", "pod-ip")]
        for spec in (dep["spec"]["template"]["spec"], rs["spec"]["template"]["spec"], pod["spec"]):
            marker = spec["volumes"][0]["configMap"]
            for items in (required_items[:1], [required_items[0], {"key": "pod-ip", "path": "other-ip"}]):
                marker["items"] = items
                with self.assertRaises(ValueError):
                    self.verify(lambda *_: True)
            marker["items"] = deepcopy(required_items)
            marker["defaultMode"] = 0
            with self.assertRaises(ValueError):
                self.verify(lambda *_: True)
            marker["defaultMode"] = 0o644
            self.verify(lambda *_: True)
        lineage = self.verify(lambda *_: True)
        verified = lineage.staged_game_session["pod-2"]
        marker = receiver_address_marker("fixture", pod, "pod-2", "10.9.0.2", verified_receiver=verified)
        self.assertEqual(marker["data"], {"pod-uid": "pod-2", "pod-ip": "10.9.0.2"})
        pod["metadata"]["ownerReferences"][0]["uid"] = "replacement"
        with self.assertRaises(ValueError):
            receiver_address_marker("fixture", pod, "pod-2", "10.9.0.2", verified_receiver=verified)
        pod["metadata"]["ownerReferences"][0]["uid"] = "replica-2"
        pod["spec"]["containers"][0]["env"][0]["valueFrom"]["fieldRef"]["fieldPath"] = "metadata.name"
        with self.assertRaises(ValueError):
            self.verify(lambda *_: True)

    def test_first_open_lineage_requires_the_pinned_storage_reference_and_profile(self):
        self.use_installed_namespace()
        name = "game-session-service"
        deployment, replica_set, (pod,) = self.observed[name]
        specs = (deployment["spec"]["template"]["spec"], replica_set["spec"]["template"]["spec"], pod["spec"])
        environment = first_open_storage_environment()
        environment["SPRING_PROFILES_INCLUDE"] = FIRST_OPEN_CAPTURE_SELECTOR
        ordinary = self._rendered_readiness()
        staged = deepcopy(deployment)
        staged["metadata"]["namespace"] = "dev"
        (staged_container,) = staged["spec"]["template"]["spec"]["containers"]
        staged_container["readinessProbe"] = deepcopy(ordinary)
        staged_container["env"] = [{"name": key, "value": value} for key, value in environment.items()]
        stage_first_open_game_session_storage(staged, b"ordinary synthetic fixture value")
        readiness = staged_container["readinessProbe"]
        command = readiness["exec"]["command"]
        self.assertEqual(command[:-3], ordinary["exec"]["command"][:-2])
        self.assertEqual(command[-2:], [
            "-ec", "curl -fsS http://localhost:8080/actuator/health/firstopen >/dev/null",
        ])
        self.assertEqual(ordinary["exec"]["command"][-2:], ["/bin/check-ready", "inert argument"])
        for spec in specs:
            container, = spec["containers"]
            container["command"] = RECEIVER_COMMAND
            container["readinessProbe"] = deepcopy(readiness)
            container["env"] = [
                *deepcopy(RECEIVER_IDENTITY_ENV), *container["env"],
                *({"name": key, "value": value} for key, value in environment.items()),
                first_open_database_reference(),
            ]
            container["volumeMounts"] = [{"name": RECEIVER_MARKER, "mountPath": RECEIVER_MOUNT, "readOnly": True}]
            spec["volumes"] = [{"name": RECEIVER_MARKER, "configMap": {"name": RECEIVER_MARKER, "optional": True}}]
            stage_protected_pod_uid(spec)
        literals = specs[0]["containers"][0]["env"][2:-1]
        digest = sha256(json.dumps(literals, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
        self.pins[name] = replace(self.pins[name], literal_env_sha256=digest, first_open_credential=True)
        proof = self.verify(lambda *_: True).staged_game_session["pod-2"]
        self.assertEqual(proof.readiness_command, tuple(command))
        marker = receiver_address_marker(self.namespace, pod, "pod-2", "10.9.0.2", verified_receiver=proof)
        self.assertEqual(marker["data"], {"pod-uid": "pod-2", "pod-ip": "10.9.0.2"})

        entries = specs[2]["containers"][0]["env"]
        entries[-1]["valueFrom"]["secretKeyRef"]["name"] = "ordinary-game-session-database"
        with self.assertRaises(ValueError):
            self.verify(lambda *_: True)
        entries[-1] = first_open_database_reference()

        from kind_installed_issuer_layout import (
            ADMISSION_DATABASE_CREDENTIALS,
            admission_database_reference,
            issuer_database_reference,
        )

        for spec in specs:
            entries = spec["containers"][0]["env"]
            entries.insert(-1, {"name": "FIREMUD_SMOKE_ISSUER_BOOTSTRAP_ENABLED", "value": "true"})
            entries.insert(-1, issuer_database_reference())
        literals = specs[0]["containers"][0]["env"][2:-2]
        digest = sha256(json.dumps(literals, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
        with self.assertRaises(ValueError):
            self.verify(lambda *_: True)
        self.pins[name] = replace(self.pins[name], literal_env_sha256=digest, issuer_credential=True)
        self.verify(lambda *_: True)
        specs[2]["containers"][0]["env"][-2]["valueFrom"]["secretKeyRef"]["name"] = "different-issuer-database"
        with self.assertRaises(ValueError):
            self.verify(lambda *_: True)
        specs[2]["containers"][0]["env"][-2] = issuer_database_reference()

        prior_credentials = ADMISSION_DATABASE_CREDENTIALS[:-1]
        for spec in specs:
            entries = spec["containers"][0]["env"]
            entries[-2:-2] = [{"name": flag, "value": "true"} for flag, _, _ in prior_credentials]
            entries[-1:-1] = [admission_database_reference(variable, role)
                              for _, variable, role in prior_credentials]
        literals = specs[0]["containers"][0]["env"][2:-4]
        digest = sha256(json.dumps(literals, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
        self.pins[name] = replace(
            self.pins[name],
            literal_env_sha256=digest,
            initial_account_credential=True,
            original_new_credential=True,
        )
        self.verify(lambda *_: True)
        specs[2]["containers"][0]["env"][-2]["valueFrom"]["secretKeyRef"]["name"] = "different-original-new-owner"
        with self.assertRaises(ValueError):
            self.verify(lambda *_: True)

        selector, variable, role = ADMISSION_DATABASE_CREDENTIALS[-1]
        for spec in specs:
            entries = spec["containers"][0]["env"]
            entries[-2] = admission_database_reference(*prior_credentials[-1][1:])
            entries[-4:-4] = [
                {"name": selector, "value": "true"},
                {"name": "FIREMUD_SMOKE_INSTALLED_CANONICAL_LOOK", "value": "true"},
            ]
            entries.insert(-1, admission_database_reference(variable, role))
        entries = specs[0]["containers"][0]["env"]
        literals = entries[2:-5]
        digest = sha256(json.dumps(literals, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
        self.pins[name] = replace(self.pins[name], literal_env_sha256=digest, final_admission_credential=True)
        self.verify(lambda *_: True)
        specs[2]["containers"][0]["env"][-2]["valueFrom"]["secretKeyRef"]["name"] = "different-final-admission-owner"
        with self.assertRaises(ValueError):
            self.verify(lambda *_: True)

    def test_first_open_lineage_rejects_unqualified_secondary_selector(self):
        name = "game-session-service"
        deployment, replica_set, (pod,) = self.observed[name]
        specs = (deployment["spec"]["template"]["spec"], replica_set["spec"]["template"]["spec"], pod["spec"])
        for spec in specs:
            spec["containers"][0]["env"].append({
                "name": "SPRING_PROFILES_ACTIVE", "value": FIRST_OPEN_CAPTURE_SELECTOR.split(",")[1],
            })
        literals = specs[0]["containers"][0]["env"]
        digest = sha256(json.dumps(literals, sort_keys=True, separators=(",", ":")).encode()).hexdigest()
        self.pins[name] = replace(self.pins[name], literal_env_sha256=digest)
        with self.assertRaises(ValueError):
            self.verify(lambda *_: True)

    def test_same_node_container_alias_requires_exact_owner_witness(self):
        alias = "firemud-local:fixture"
        account = self.observed["account-service"][2][0]["status"]["containerStatuses"][0]
        account["imageID"] = alias
        pin = self.pins["account-service"]
        config = "sha256:" + "b" * 64
        manifest = pin.image.split("@")[1]
        row = OwnerObservedImage(alias, manifest, config)
        with self.assertRaises(ValueError):
            self.verify(lambda *_: True)
        exact = OwnerImageIdentity("kind", "node", {pin.image: config}, {("node", "pod-1", "cri-1"): row})
        self.assertEqual(self.verify(lambda *_: True, exact).pods["account-service"], pin.pods)
        wrong_node = OwnerImageIdentity(
            "kind",
            "replacement",
            {pin.image: config},
            {("replacement", "pod-1", "cri-1"): row},
        )
        with self.assertRaises(ValueError):
            self.verify(lambda *_: True, wrong_node)


if __name__ == "__main__":
    unittest.main()
