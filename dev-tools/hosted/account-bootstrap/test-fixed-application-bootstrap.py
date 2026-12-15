import hashlib
import importlib.util
import json
import sys
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import Mock, patch

from kind_application_custody import FixtureInstallationCustody

SOURCE = Path(__file__).with_name("account-jwt-bootstrap-fixture.py")
SPEC = importlib.util.spec_from_file_location("fixture_bootstrap_for_test", SOURCE)
assert SPEC is not None and SPEC.loader is not None
BOOTSTRAP = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = BOOTSTRAP
SPEC.loader.exec_module(BOOTSTRAP)
NS = "private-application"
PIN = "sha256:" + "a" * 64


def manifest():
    return {
        "apiVersion": "v1",
        "kind": "List",
        "items": [
            {"apiVersion": "v1", "kind": "Namespace", "metadata": {"name": NS}},
            {
                "apiVersion": "v1",
                "kind": "ConfigMap",
                "metadata": {"name": "settings", "namespace": NS},
                "immutable": True,
                "data": {"SAMPLE": "isolated"},
            },
            {
                "apiVersion": "v1",
                "kind": "Pod",
                "metadata": {"name": "worker", "namespace": NS},
                "spec": {
                    "restartPolicy": "Never",
                    "automountServiceAccountToken": False,
                    "containers": [
                        {
                            "name": "app",
                            "image": "example.invalid/app@" + PIN,
                            "envFrom": [{"configMapRef": {"name": "settings"}}],
                        }
                    ],
                },
            },
        ],
    }


def digest(value):
    body = json.dumps(value, sort_keys=True, separators=(",", ":")).encode() + b"\n"
    return "sha256:" + hashlib.sha256(body).hexdigest()


class FixedApplicationBootstrapTest(unittest.TestCase):
    def test_installs_only_under_retained_writer_and_exact_context(self):
        data = manifest()
        runner = Mock()
        owner = Mock()
        with tempfile.TemporaryDirectory() as temp:
            root = Path(temp)
            identity = SimpleNamespace(run_directory=root)
            context = {"context": "kind-exact-run"}
            with (
                patch.object(
                    BOOTSTRAP,
                    "create_fixture",
                    return_value=(
                        identity,
                        context,
                        {},
                        root / "kubeconfig",
                        {"ENV": "isolated"},
                    ),
                ),
                patch.object(BOOTSTRAP, "verify_live_ownership") as verify,
                patch.object(BOOTSTRAP, "require_tool", return_value="kubectl"),
            ):
                got = BOOTSTRAP.install_fixed_application_candidate(
                    runner,
                    root / "authority",
                    NS,
                    data,
                    digest(data),
                    FixtureInstallationCustody("run", PIN),
                    owner,
                )
            self.assertIs(got[0], identity)
            self.assertEqual(owner.call_count, 3)
            self.assertEqual(verify.call_count, 2)
            self.assertEqual(json.loads((root / "application-input.json").read_bytes()), data)
            argv, env, _ = runner.run.call_args.args
            self.assertEqual(
                argv,
                [
                    "kubectl",
                    "--kubeconfig",
                    str(root / "kubeconfig"),
                    "--context",
                    context["context"],
                    "create",
                    "-f",
                    str(root / "application-input.json"),
                    "-o",
                    "name",
                ],
            )
            self.assertEqual(env, {"ENV": "isolated"})

    def test_does_not_create_without_exact_manifest_and_writer(self):
        data = manifest()
        runner = Mock()
        owner = Mock(side_effect=BOOTSTRAP.FixtureDenied("writer_not_held"))
        with patch.object(BOOTSTRAP, "create_fixture") as create:
            for pin, reason in ((PIN, "manifest_identity"), (digest(data), "writer_not_held")):
                with self.assertRaisesRegex(BOOTSTRAP.FixtureDenied, reason):
                    BOOTSTRAP.install_fixed_application_candidate(
                        runner,
                        Path("unused"),
                        NS,
                        data,
                        pin,
                        FixtureInstallationCustody("run", PIN),
                        owner,
                    )
            create.assert_not_called()
            runner.run.assert_not_called()


if __name__ == "__main__":
    unittest.main()
