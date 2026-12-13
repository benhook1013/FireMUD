"""Normal startup for the isolated ConfigMap projection used by Compose smoke."""

import importlib.util
import json
import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

MODULE = Path(__file__).resolve().parents[1] / "smoke/pre-v1-kube-api-standin.py"
SPEC = importlib.util.spec_from_file_location("pre_v1_kube_projection", MODULE)
standin = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(standin)


def seeded_state(root):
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


class ProjectionStartupTest(unittest.TestCase):
    def test_empty_projection_seeds_then_restores_the_same_generation(self):
        with tempfile.TemporaryDirectory() as root:
            first = seeded_state(root)
            first.restore_or_seed()
            current = Path(root) / "..data"
            generation = current.readlink()
            self.assertEqual(json.loads((Path(root) / "jwks.json").read_text()), {"keys": []})

            restored = seeded_state(root)
            restored.restore_or_seed()
            self.assertEqual(restored.data, first.data)
            self.assertEqual(restored.resource_version, 1)
            self.assertEqual(current.readlink(), generation)

    def test_successive_publications_use_independent_staging_links(self):
        with tempfile.TemporaryDirectory() as root:
            state = seeded_state(root)
            with patch.object(standin.os, "replace", wraps=standin.os.replace) as replace:
                state.restore_or_seed()
                current = Path(root) / "..data"
                seed = current.readlink()
                state.project(state.data, 2)

            first, second = [call.args for call in replace.call_args_list]
            self.assertNotEqual(first[0], second[0])
            self.assertEqual((Path(first[1]), Path(second[1])), (current, current))
            self.assertNotEqual(current.readlink(), seed)
            restored = seeded_state(root)
            restored.restore_or_seed()
            self.assertEqual(restored.resource_version, 2)
            self.assertEqual(restored.data, state.data)

    def test_first_seed_can_retry_after_an_ordinary_pointer_swap_failure(self):
        with tempfile.TemporaryDirectory() as root:
            first = seeded_state(root)
            with (
                patch.object(standin.os, "replace", side_effect=OSError("pointer swap unavailable")),
                self.assertRaisesRegex(OSError, "pointer swap unavailable"),
            ):
                first.restore_or_seed()

            self.assertEqual(list(Path(root).iterdir()), [])
            restarted = seeded_state(root)
            restarted.restore_or_seed()
            self.assertTrue((Path(root) / "..data").is_symlink())
            self.assertEqual(json.loads((Path(root) / "jwks.json").read_text()), {"keys": []})
