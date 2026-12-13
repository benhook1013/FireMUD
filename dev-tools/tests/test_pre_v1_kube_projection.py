"""Normal startup for the isolated ConfigMap projection used by Compose smoke."""

import importlib.util
import json
import tempfile
import unittest
from pathlib import Path

MODULE = Path(__file__).resolve().parents[1] / "smoke/pre-v1-kube-api-standin.py"
SPEC = importlib.util.spec_from_file_location("pre_v1_kube_projection", MODULE)
standin = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(standin)


class ProjectionStartupTest(unittest.TestCase):
    def test_empty_projection_seeds_then_restores_the_same_generation(self):
        with tempfile.TemporaryDirectory() as root:
            def seeded_state():
                # Only the local projection boundary is exercised; no service or token access.
                state = standin.State.__new__(standin.State)
                state.projection_dir = root
                state.cluster_uid = "fixture-cluster"
                state.namespace_uid = "fixture-namespace"
                state.namespace = "fixture"
                state.config_map_uid = "fixture-map"
                state.resource_version = 1
                state.data = {"jwks.json": '{"keys":[]}'}
                return state

            first = seeded_state()
            first.restore_or_seed()
            current = Path(root) / "..data"
            generation = current.readlink()
            self.assertEqual(json.loads((Path(root) / "jwks.json").read_text()), {"keys": []})

            restored = seeded_state()
            restored.restore_or_seed()
            self.assertEqual(restored.data, first.data)
            self.assertEqual(restored.resource_version, 1)
            self.assertEqual(current.readlink(), generation)
