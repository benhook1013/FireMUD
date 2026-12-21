"""Static coverage for the pre-OPEN owner binding; never import its staging script."""

import ast
import unittest
from pathlib import Path

OWNER_INPUTS = (
    Path(__file__).resolve().parents[1]
    / "hosted/account-bootstrap/installed-smoke/kind_smoke_owner_inputs.py"
)


class OwnerReadbackBindingTest(unittest.TestCase):
    def test_issued_claim_is_checked_before_observing_the_current_scope(self):
        module = ast.parse(OWNER_INPUTS.read_text(encoding="utf-8"))
        current = next(
            node for node in module.body if isinstance(node, ast.FunctionDef) and node.name == "current"
        )
        binding = current.body[0]
        self.assertIsInstance(binding, ast.If)
        self.assertIsInstance(binding.test, ast.BoolOp)
        self.assertIsInstance(binding.test.op, ast.Or)
        self.assertIsInstance(binding.body[0], ast.Return)
        self.assertIs(binding.body[0].value.value, False)
        self.assertEqual(
            [ast.unparse(node) for node in binding.test.values],
            [
                "not isinstance(readback, KindClaimReadback)",
                "readback.run_id != cluster",
                "readback.project_id != cluster",
                "readback.namespace != ns",
                "readback.namespace_uid != namespace_uid",
                "readback.node != node",
                "readback.node_uid != node_uid",
                "readback.network_id != network",
                "readback.claim_bytes != claim_bytes",
                "readback.runtime_identity_receipt != owner_receipt",
            ],
        )
        self.assertEqual(ast.unparse(current.body[1]), "observed = native_node()")
