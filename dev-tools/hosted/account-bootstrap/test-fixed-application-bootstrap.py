import hashlib
import importlib.util
import json
import socket
import sys
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
from threading import Event
from types import SimpleNamespace
from unittest.mock import Mock, patch

from kind_application_custody import FixtureCustodyUnavailable, FixtureInstallationCustody
from kind_installed_play_manifest import InstalledPlayManifest

SOURCE = Path(__file__).with_name("account-jwt-bootstrap-fixture.py")
SPEC = importlib.util.spec_from_file_location("fixture_bootstrap_for_test", SOURCE)
assert SPEC is not None and SPEC.loader is not None
BOOTSTRAP = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = BOOTSTRAP
SPEC.loader.exec_module(BOOTSTRAP)
NS = "private-application"
PIN = "sha256:" + "a" * 64


def manifest():
    return {"apiVersion": "v1", "kind": "List", "items": [
        {"apiVersion": "v1", "kind": "Namespace", "metadata": {"name": NS}},
        {"apiVersion": "v1", "kind": "ConfigMap", "metadata": {"name": "settings", "namespace": NS},
         "immutable": True, "data": {"SAMPLE": "isolated"}},
        {"apiVersion": "v1", "kind": "Pod", "metadata": {"name": "worker", "namespace": NS},
         "spec": {"restartPolicy": "Never", "automountServiceAccountToken": False,
                  "containers": [{"name": "app", "image": "example.invalid/app@" + PIN,
                                  "envFrom": [{"configMapRef": {"name": "settings"}}]}]}},
    ]}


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
                patch.object(BOOTSTRAP, "create_fixture", return_value=(
                    identity, context, {}, root / "kubeconfig", {"ENV": "isolated"},
                )),
                patch.object(BOOTSTRAP, "verify_live_ownership") as verify,
                patch.object(BOOTSTRAP, "require_tool", return_value="kubectl"),
            ):
                got = BOOTSTRAP.install_fixed_application_candidate(
                    runner, root / "authority", NS, data, digest(data),
                    FixtureInstallationCustody("run", PIN), owner,
                )
            self.assertIs(got[0], identity)
            self.assertEqual(owner.call_count, 3)
            self.assertEqual(verify.call_count, 2)
            self.assertEqual(json.loads((root / "application-input.json").read_bytes()), data)
            argv, env, _ = runner.run.call_args.args
            self.assertEqual(argv, [
                "kubectl", "--kubeconfig", str(root / "kubeconfig"), "--context", context["context"],
                "create", "-f", str(root / "application-input.json"), "-o", "name",
            ])
            self.assertEqual(env, {"ENV": "isolated"})

    def test_does_not_create_without_exact_manifest_and_writer(self):
        data = manifest()
        runner = Mock()
        owner = Mock(side_effect=BOOTSTRAP.FixtureDenied("writer_not_held"))
        with patch.object(BOOTSTRAP, "create_fixture") as create:
            for pin, reason in ((PIN, "manifest_identity"), (digest(data), "writer_not_held")):
                with self.assertRaisesRegex(BOOTSTRAP.FixtureDenied, reason):
                    BOOTSTRAP.install_fixed_application_candidate(
                        runner, Path("unused"), NS, data, pin,
                        FixtureInstallationCustody("run", PIN), owner,
                    )
            create.assert_not_called()
            runner.run.assert_not_called()


class ProtectedPlayFixtureTest(unittest.TestCase):
    def installed_inputs(self, replacement_class="S1"):
        vector = SOURCE.parents[2] / "deploy/fixtures/runtime-installation"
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
        custody = FixtureInstallationCustody("controlled-local-proof")
        installed = custody.mutate_installation(lambda: stages)
        listening = Event()
        committed = Event()
        observed = []
        with tempfile.TemporaryDirectory() as temp, ThreadPoolExecutor() as worker:
            path = Path(temp) / "world-installation.sock"
            pin = path.with_name("expected-digest")

            def verify(artifact, mounted_socket):
                self.assertEqual(mounted_socket, path)
                self.assertTrue(path.is_socket())
                self.assertEqual(
                    json.loads(artifact)["renderedManifestDigest"],
                    "sha256:" + hashlib.sha256(b"".join(stages)).hexdigest(),
                )
                observed.append((artifact, path.lstat().st_ino, pin.is_file()))

            def read_terminal():
                listening.set()
                if committed.is_set():
                    return "operation", pin.read_text().strip(), "committed"
                return None

            future = worker.submit(
                BOOTSTRAP.serve_installed_play_fixture,
                custody, manifest, installed, declarations,
                socket_path=path, operation_id="operation",
                verify_installation=verify, verify_terminal=read_terminal,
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
                self.assertEqual(pin.read_text(), "sha256:" + hashlib.sha256(artifact).hexdigest() + "\n")
                client.sendall(b"CURRENT\n")
                self.assertEqual(reader.readline(), b"OK\n")
                committed.set()
                client.sendall(b"CLOSE\n")
                self.assertEqual(reader.readline(), b"OK\n")
            self.assertEqual(future.result(timeout=5), ("operation", pin.read_text().strip(), "committed"))
            self.assertFalse(path.exists())
            self.assertTrue(pin.exists())
        self.assertFalse(observed[0][2])
        self.assertTrue(all(entry[0] == artifact and entry[1] == observed[0][1] for entry in observed))
        with self.assertRaises(FixtureCustodyUnavailable):
            custody.mutate_installation(lambda: None)

    def test_does_not_publish_a_pin_for_unresolved_owner_or_failed_custody(self):
        for replacement, expected in (("UNRESOLVED", "world_owner_unresolved"), ("S1", "owner_changed")):
            manifest, stages, declarations = self.installed_inputs(replacement)
            with self.subTest(replacement=replacement), tempfile.TemporaryDirectory() as temp:
                path = Path(temp) / "world-installation.sock"
                verify = Mock(side_effect=BOOTSTRAP.FixtureDenied("owner_changed"))
                with self.assertRaisesRegex(BOOTSTRAP.FixtureDenied, expected):
                    BOOTSTRAP.serve_installed_play_fixture(
                        FixtureInstallationCustody("controlled-local-proof"),
                        manifest, stages, declarations,
                        socket_path=path, operation_id="operation",
                        verify_installation=verify, verify_terminal=Mock(),
                    )
                self.assertFalse(path.exists())
                self.assertFalse(path.with_name("expected-digest").exists())
                self.assertEqual(verify.call_count, int(replacement != "UNRESOLVED"))


if __name__ == "__main__":
    unittest.main()
