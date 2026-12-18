#!/usr/bin/env python3
"""Offline mutation-fence rendering and readback verification."""

import sys
import unittest
from copy import deepcopy

sys.dont_write_bytecode = True

from kind_play_mutation_fence import (
    FenceIdentity,
    denial_probe,
    render_fence,
    verify_fence,
)


class KindPlayMutationFenceTest(unittest.TestCase):
    def setUp(self):
        self.expected = render_fence("world-hold-run", "run-control-plane", ["world-data", "world-cert"])
        self.actual = deepcopy(self.expected)
        policy, binding = self.actual
        policy["metadata"].update(uid="policy-uid", generation=1, resourceVersion="8")
        binding["metadata"].update(uid="binding-uid", generation=1, resourceVersion="9")
        self.policy_pin = FenceIdentity("policy-uid", 1)
        self.binding_pin = FenceIdentity("binding-uid", 1)
        self.denied = {
            "apiVersion": "v1",
            "kind": "Status",
            "status": "Failure",
            "reason": "Forbidden",
            "code": 403,
            "details": {"kind": "configmaps", "name": "world-hold-run-probe"},
            "message": (
                'configmaps "world-hold-run-probe" is forbidden: '
                "ValidatingAdmissionPolicy 'world-hold-run' with binding 'world-hold-run' "
                "denied request: run-owned World installation API writes are held"
            ),
        }

    def verify(self):
        verify_fence(self.expected, self.actual, self.policy_pin, self.binding_pin, self.denied)

    def test_exact_scope_and_no_status_rules(self):
        policy, binding = self.expected
        spec = policy["spec"]
        rules = spec["matchConstraints"]["resourceRules"]
        by_scope = {
            scope: {
                resource
                for rule in rules
                if rule["scope"] == scope
                for resource in rule["resources"]
            }
            for scope in ("Cluster", "Namespaced")
        }
        self.assertEqual(
            by_scope["Cluster"],
            {"namespaces", "namespaces/finalize", "nodes", "persistentvolumes"},
        )
        self.assertTrue(
            {
                "deployments", "deployments/scale", "replicasets", "replicasets/scale",
                "pods", "pods/eviction", "pods/binding", "pods/ephemeralcontainers",
                "configmaps", "secrets", "services", "persistentvolumeclaims", "endpointslices",
            }.issubset(by_scope["Namespaced"])
        )
        for rule in rules:
            self.assertEqual(rule["operations"], ["CREATE", "UPDATE", "DELETE"])
            self.assertTrue(all("*" not in r and not r.endswith("/status") for r in rule["resources"]))
        condition, = spec["matchConditions"]
        expression = condition["expression"]
        self.assertTrue(expression.startswith("request.resource.resource in ['namespaces', 'nodes', 'persistentvolumes'] ? "))
        self.assertIn("has(request.namespace) && request.namespace != ''", expression)
        self.assertIn("!has(request.name) || request.name == ''", expression)
        self.assertTrue(expression.endswith(": (!(has(request.namespace) && request.namespace != '') || request.namespace == 'dev')"))
        self.assertNotIn("object.metadata", expression)
        self.assertNotIn("oldObject", expression)
        for fragment in (
            "request.resource.resource == 'namespaces'",
            "request.resource.resource == 'nodes'",
            "request.resource.resource == 'persistentvolumes'",
            "== 'dev'",
            '== "run-control-plane"',
            'in ["world-cert", "world-data"]',
        ):
            self.assertIn(fragment, expression)
        self.assertNotIn("labels", expression)
        self.assertNotIn("userInfo", expression)
        self.assertEqual(spec["failurePolicy"], "Fail")
        self.assertEqual(binding["spec"], {"policyName": "world-hold-run", "validationActions": ["Deny"]})

    def test_only_matching_top_level_namespace_create_uses_api_namespace_identity(self):
        expression = self.expected[0]["spec"]["matchConditions"][0]["expression"]
        self.assertIn(
            "? (!has(request.name) || request.name == '' || "
            "((has(request.namespace) && request.namespace != '') && "
            "!(request.resource.resource == 'namespaces' && request.operation == 'CREATE' && "
            "(!has(request.subResource) || request.subResource == '') && "
            "request.namespace == request.name)) || "
            "(request.resource.resource == 'namespaces' && request.name == 'dev')",
            expression,
        )

    def test_invalid_pins_refuse(self):
        for name, node, volumes in (
            ("hold*run", "run-control-plane", []),
            ("hold-run", "", []),
            ("hold-run", "other' || true", []),
            ("hold-run", "run-control-plane", ["pv", "pv"]),
        ):
            with self.subTest(name=name, node=node, volumes=volumes), self.assertRaises(ValueError):
                render_fence(name, node, volumes)

    def test_readbacks_and_probe(self):
        self.assertEqual(
            denial_probe(self.expected[0]),
            {
                "apiVersion": "v1",
                "kind": "ConfigMap",
                "metadata": {"name": "world-hold-run-probe", "namespace": "dev"},
            },
        )
        self.verify()
        match = self.actual[0]["spec"]["matchConstraints"]
        match.update(namespaceSelector={}, objectSelector={})
        self.verify()
        match["namespaceSelector"] = {"matchLabels": {"mutable": "yes"}}
        with self.assertRaises(ValueError):
            self.verify()

    def test_replacement_changed_generation_and_deleting_objects_refuse(self):
        for index, key, value in (
            (0, "uid", "replaced-policy"),
            (1, "uid", "replaced-binding"),
            (0, "generation", 2),
            (1, "generation", 2),
            (1, "generation", None),
            (0, "generation", True),
            (1, "deletionTimestamp", "2026-12-16T00:00:00Z"),
        ):
            with self.subTest(index=index, key=key, value=value):
                metadata = self.actual[index]["metadata"]
                original = metadata.copy()
                metadata[key] = value
                with self.assertRaises(ValueError):
                    self.verify()
                metadata.clear()
                metadata.update(original)

    def test_narrower_policy_and_non_deny_binding_refuse(self):
        for index, key, value in (
            (0, "failurePolicy", "Ignore"),
            (0, "matchConditions", []),
            (1, "validationActions", ["Warn"]),
            (1, "policyName", "different-policy"),
            (1, "matchResources", {"namespaceSelector": {"matchLabels": {"env": "dev"}}}),
        ):
            with self.subTest(index=index, key=key, value=value):
                spec = self.actual[index]["spec"]
                original = spec.copy()
                spec[key] = value
                with self.assertRaises(ValueError):
                    self.verify()
                spec.clear()
                spec.update(original)

    def test_wrong_dry_run_denial_refuses(self):
        for key, value in (
            ("status", "Success"),
            ("code", 422),
            ("message", "generic authorization refusal"),
            ("message", self.denied["message"].replace("with binding 'world-hold-run'", "with binding 'other'")),
            ("details", {"kind": "configmaps", "name": "other-probe"}),
        ):
            with self.subTest(key=key, value=value):
                original = self.denied[key]
                self.denied[key] = value
                with self.assertRaises(ValueError):
                    self.verify()
                self.denied[key] = original


if __name__ == "__main__":
    unittest.main()
