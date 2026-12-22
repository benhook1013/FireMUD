import hashlib
import json
import unittest
from dataclasses import replace
from uuid import uuid4

from kind_account_api_projection import TOKEN_ROOT, AccountApiProjectionStage
from kind_account_validator_inventory import (
    kind_account_receiver_access,
    render_staged_account_trust,
    serialize_kind_account_validator_inventory,
)
from kind_receiver_lineage import ReceiverPin, VerifiedReceiverLineages


class KindAccountValidatorInventoryTest(unittest.TestCase):
    def setUp(self):
        owners = ("account-service", "game-session-service")
        self.pins = {
            name: ReceiverPin(
                str(uuid4()), 1, f"{name}-staged", str(uuid4()), {"firemud.dev/workload": name},
                "template-hash", 1, f"firemud/{name}@sha256:" + str(index) * 64, "d" * 64,
                {str(uuid4()): (f"10.2.0.{index}", f"containerd://incarnation-{index}")},
            )
            for index, name in enumerate(owners, start=1)
        }
        self.api = {
            "version": "account-jwt-jwks-api-binding/v1",
            "enabled": "true",
            "configRevision": "test-run-revision",
            "environmentId": "local-dev",
            "namespace": "dev",
            "clusterId": "firemud-disposable",
            "expectedClusterIncarnationUid": str(uuid4()),
            "expectedNamespaceUid": str(uuid4()),
        }
        self.current = VerifiedReceiverLineages(
            {name: pin.pods for name, pin in self.pins.items()}, {},
            "dev", self.api["expectedNamespaceUid"], "fixture-node", str(uuid4()), self.pins,
        )
        self.api["bindingDigest"] = self.digest(self.api)
        self.args = {
            "protected_api_digest": self.api["bindingDigest"],
            "cluster_uid": self.api["expectedClusterIncarnationUid"],
            "namespace_uid": self.api["expectedNamespaceUid"],
            "receiver_pins": self.pins,
            "leaf_spki_pins": dict(zip(owners, ("a" * 64, "b" * 64))),
            "jwks_uri": "https://account-service/.well-known/jwks.json",
            "verify_current_receivers": lambda: self.current,
        }

    @staticmethod
    def digest(value):
        raw = json.dumps(value, sort_keys=True, separators=(",", ":")).encode()
        return hashlib.sha256(raw).hexdigest()

    def render(self, **changes):
        return json.loads(serialize_kind_account_validator_inventory(self.api, **(self.args | changes)))

    def test_uses_independent_expected_deployments_and_current_pod_ips(self):
        actual = self.render()
        self.assertEqual(actual.pop("bindingDigest"), self.digest(actual))
        self.assertEqual(actual["apiBindingDigest"], self.api["bindingDigest"])
        self.assertCountEqual(
            [row["validatorId"] for row in actual["validators"]],
            ["account-service", "game-session-service"],
        )
        for row in actual["validators"]:
            name = row["validatorId"]
            pin = self.pins[name]
            pod_uid, (pod_ip, _) = next(iter(pin.pods.items()))
            self.assertEqual(row["selector"], pin.selector)
            self.assertEqual(row["image"], pin.image)
            self.assertEqual(row["deploymentUid"], pin.deployment_uid)
            self.assertEqual(row["receiverPods"], [
                {"podUid": pod_uid, "podIp": pod_ip, "leafSpkiSha256": self.args["leaf_spki_pins"][name]},
            ])

    def test_refuses_unpinned_api_identity_and_shared_certificate_key(self):
        with self.assertRaisesRegex(ValueError, "exact protected fixture"):
            self.render(namespace_uid=str(uuid4()))
        with self.assertRaisesRegex(ValueError, "distinct actual"):
            self.render(leaf_spki_pins=dict.fromkeys(self.pins, "a" * 64))

    def test_guard_detects_a_replacement_during_publication(self):
        observations = iter([self.current, replace(self.current, pods={})])
        with self.assertRaisesRegex(ValueError, "changed during inventory rendering"):
            self.render(verify_current_receivers=lambda: next(observations))

    def test_rejects_different_receiver_parent_identity_with_unchanged_pods(self):
        name = "game-session-service"
        stage = AccountApiProjectionStage(
            "dev", "account-service", "account-service", "test-api", 600, "token", "trust", "account-trust",
        )
        for change in ({"replica_set": "other-fixture-replica"}, {"deployment_uid": str(uuid4())}):
            pins = {**self.pins, name: replace(self.pins[name], **change)}
            with self.subTest(change=change):
                with self.assertRaisesRegex(ValueError, "exact observed ReplicaSets"):
                    kind_account_receiver_access(stage, pins, lambda: self.current)
                with self.assertRaisesRegex(ValueError, "current Account and Game Session"):
                    self.render(receiver_pins=pins)

    def test_trust_projection_material_pins_the_original_ca_and_exact_inventory(self):
        serving_ca = b"test API CA bytes"
        self.api.update(
            servingCaSha256=hashlib.sha256(serving_ca).hexdigest(),
            servingCaPath="/etc/firemud/account-jwt-api/serving-ca.pem",
            bearerTokenPath=f"{TOKEN_ROOT}/token",
            expectedApiUsername="system:serviceaccount:dev:account-service",
        )
        del self.api["bindingDigest"]
        self.api["bindingDigest"] = self.digest(self.api)
        inputs = self.args | {"protected_api_digest": self.api["bindingDigest"]}
        stage = AccountApiProjectionStage(
            "dev", "account-service", "account-service", "test-api", 600, "token", "trust", "account-trust",
        )
        config_map, plan = render_staged_account_trust(stage, self.api, serving_ca, **inputs)
        self.assertTrue(config_map["immutable"])
        self.assertEqual(config_map["data"]["serving-ca.pem"].encode(), serving_ca)
        self.assertEqual(plan.trust_sha256, {
            name: hashlib.sha256(value.encode()).hexdigest() for name, value in config_map["data"].items()
        })
        with self.assertRaisesRegex(ValueError, "differ from the pinned"):
            render_staged_account_trust(stage, self.api, b"other CA content", **inputs)

    def test_access_is_narrowed_to_the_current_replicasets_and_jwks_object(self):
        stage = AccountApiProjectionStage(
            "dev", "account-service", "account-service", "test-api", 600, "token", "trust", "account-trust",
        )
        cluster_role, cluster_binding, role, binding = kind_account_receiver_access(
            stage, self.pins, lambda: self.current,
        )
        self.assertEqual(cluster_role["rules"][0], {
            "apiGroups": [""], "resources": ["namespaces"], "resourceNames": ["dev", "kube-system"], "verbs": ["get"],
        })
        self.assertEqual(role["rules"][1]["resourceNames"], sorted(pin.replica_set for pin in self.pins.values()))
        self.assertEqual(role["rules"][-1], {
            "apiGroups": [""], "resources": ["configmaps"], "resourceNames": ["jwt-jwks"], "verbs": ["get", "patch"],
        })
        self.assertEqual(binding["metadata"]["namespace"], "dev")
        for document in (cluster_binding, binding):
            self.assertEqual(document["subjects"], [
                {"kind": "ServiceAccount", "name": "account-service", "namespace": "dev"},
            ])
        with self.assertRaisesRegex(ValueError, "isolated installer stage"):
            kind_account_receiver_access(replace(stage, namespace="prod"), self.pins, lambda: self.current)


if __name__ == "__main__":
    unittest.main()
