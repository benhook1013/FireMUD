"""Normal startup for the isolated ConfigMap projection used by Compose smoke."""

import importlib.util
import io
import json
import tempfile
import unittest
from concurrent.futures import ThreadPoolExecutor
from email.message import Message
from pathlib import Path
from threading import Event, Lock
from unittest.mock import Mock, patch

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

    def test_fixture_post_and_patch_accept_finite_complete_bodies(self):
        with tempfile.TemporaryDirectory() as root:
            state = seeded_state(root)
            state.lock = Lock()
            state.token = "inert-kube-test"
            state.username = "system:serviceaccount:fixture:fixture-account"
            state.restore_or_seed()
            handler_type = standin.make_handler(state)

            def call(method, path, payload, content_type):
                body = json.dumps(payload).encode()
                handler = handler_type.__new__(handler_type)
                handler.path = path
                handler.headers = Message()
                handler.headers["Authorization"] = "Bearer inert-kube-test"
                handler.headers["Content-Length"] = str(len(body))
                handler.headers["Content-Type"] = content_type
                handler.rfile = io.BufferedReader(io.BytesIO(body))
                handler.connection = Mock()
                handler.connection.gettimeout.return_value = standin.HTTP_IO_TIMEOUT_SECONDS
                handler.reply = Mock()
                getattr(handler, "do_" + method)()
                self.assertEqual(handler.rfile.read(), b"")
                self.assertGreater(handler.connection.settimeout.call_args_list[0].args[0], 0)
                self.assertEqual(
                    handler.connection.settimeout.call_args.args[0], standin.HTTP_IO_TIMEOUT_SECONDS
                )
                handler.reply.assert_called_once()
                return handler.reply.call_args.args

            status, review = call(
                "POST",
                "/apis/authentication.k8s.io/v1/selfsubjectreviews",
                {"kind": "SelfSubjectReview", "apiVersion": "authentication.k8s.io/v1"},
                "application/json",
            )
            self.assertEqual((201, state.username), (status, review["status"]["userInfo"]["username"]))
            status, config = call(
                "PATCH",
                "/api/v1/namespaces/fixture/configmaps/jwt-jwks",
                {"metadata": {"resourceVersion": "1"}, "data": {"jwt-generation.json": '{"generation":2}'}},
                "application/merge-patch+json",
            )
            self.assertEqual((200, "2"), (status, config["metadata"]["resourceVersion"]))
            self.assertEqual({"generation": 2}, json.loads((Path(root) / "jwt-generation.json").read_text()))

    def test_restore_preserves_literal_crlf_and_rejects_newline_drift(self):
        with tempfile.TemporaryDirectory() as root:
            first = seeded_state(root)
            value = '{\r\n  "keys": []\r\n}'
            first.data["jwks.json"] = value
            first.restore_or_seed()
            projected = Path(root) / "jwks.json"
            self.assertEqual(projected.read_bytes(), value.encode("utf-8"))

            restored = seeded_state(root)
            restored.restore_or_seed()
            self.assertEqual(restored.data, first.data)
            self.assertEqual(restored.resource_version, first.resource_version)

            projected.chmod(0o644)
            drift = value.replace("\r\n", "\n").encode("utf-8")
            projected.write_bytes(drift)
            with self.assertRaisesRegex(ValueError, "data disagrees with retained state"):
                seeded_state(root).restore_or_seed()
            self.assertEqual(projected.read_bytes(), drift)

    def test_first_seed_recovers_with_an_empty_private_staging_directory(self):
        with tempfile.TemporaryDirectory() as root:
            staging = Path(tempfile.mkdtemp(prefix="..1_", dir=root))
            restarted = seeded_state(root)
            restarted.restore_or_seed()

            current = Path(root) / "..data"
            self.assertNotEqual(current.readlink(), Path(staging.name))
            self.assertEqual(list(staging.iterdir()), [])
            self.assertEqual(json.loads((Path(root) / "jwks.json").read_text()), {"keys": []})

    def test_first_seed_recovers_after_interruption_before_first_write(self):
        class Interrupted(BaseException):
            pass

        with tempfile.TemporaryDirectory() as root:
            with (
                patch.object(standin, "open", create=True, side_effect=Interrupted),
                self.assertRaises(Interrupted),
            ):
                seeded_state(root).restore_or_seed()
            (staging,) = Path(root).iterdir()
            self.assertEqual(list(staging.iterdir()), [])

            seeded_state(root).restore_or_seed()

            current = Path(root) / "..data"
            self.assertNotEqual(current.readlink(), Path(staging.name))
            self.assertEqual(list(staging.iterdir()), [])
            self.assertEqual(json.loads((Path(root) / "jwks.json").read_text()), {"keys": []})

    def test_first_seed_refuses_ambiguous_artifacts_without_changing_them(self):
        for artifact in ("populated", "published-mode", "symlink", "unknown"):
            with self.subTest(artifact=artifact), tempfile.TemporaryDirectory() as tmp:
                root = Path(tmp) / "projection"
                root.mkdir()
                staging = root / "..1_ab1234cd"
                if artifact == "symlink":
                    target = Path(tmp) / "outside"
                    target.mkdir(mode=0o700)
                    staging.symlink_to(target)
                elif artifact == "unknown":
                    staging = root / "unrelated"
                    staging.mkdir(mode=0o700)
                else:
                    staging.mkdir(mode=0o700)
                    if artifact == "populated":
                        (staging / "jwks.json").write_text("retained", encoding="utf-8")
                    else:
                        staging.chmod(0o755)

                with self.assertRaisesRegex(ValueError, "contains retained data"):
                    seeded_state(root).restore_or_seed()

                self.assertEqual(list(root.iterdir()), [staging])
                if artifact == "populated":
                    self.assertEqual((staging / "jwks.json").read_text(), "retained")
                elif artifact == "symlink":
                    self.assertEqual(staging.readlink(), target)
                    self.assertEqual(list(target.iterdir()), [])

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

    def test_resolved_reader_survives_swap_and_restart_prunes_only_older_generation(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            state = seeded_state(root)
            state.restore_or_seed()
            pointer = root / "..data"
            first = pointer.resolve()
            resolved, swapped = Event(), Event()

            def read_generation():
                concrete = pointer.resolve(strict=True)
                resolved.set()
                if not swapped.wait(5):
                    raise TimeoutError("publisher did not swap the generation")
                return json.loads((concrete / "jwks.json").read_text())

            second_data = {"jwks.json": '{"keys":[{"kid":"fixture"}]}'}
            with ThreadPoolExecutor(max_workers=1) as executor:
                read = executor.submit(read_generation)
                try:
                    self.assertTrue(resolved.wait(5))
                    state.project(second_data, 2)
                finally:
                    swapped.set()
                self.assertEqual(read.result(timeout=5), {"keys": []})
            second = pointer.resolve()
            self.assertEqual((second / "jwks.json").read_text(), second_data["jwks.json"])

            restarted = seeded_state(root)
            restarted.restore_or_seed()
            restarted.project(second_data, 3)
            self.assertFalse(first.exists())
            self.assertTrue(second.is_dir())
            self.assertTrue(pointer.resolve().is_dir())

    def test_cleanup_preserves_replaced_generation_even_with_copied_state(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            state = seeded_state(root)
            state.restore_or_seed()
            first = (root / "..data").resolve()
            state.project(state.data, 2)
            displaced = root / "preserved"
            first.rename(displaced)
            first.mkdir(mode=0o755)
            for entry in displaced.iterdir():
                (first / entry.name).write_bytes(entry.read_bytes())

            state.project(state.data, 3)

            self.assertTrue(first.is_dir())
            self.assertTrue(displaced.is_dir())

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


class FixtureTlsWorkerTest(unittest.TestCase):
    def test_listener_dispatches_before_handshake_and_worker_bounds_request_io(self):
        self.assertIs(standin.TlsThreadingHTTPServer.get_request, standin.ThreadingHTTPServer.get_request)
        server = standin.TlsThreadingHTTPServer.__new__(standin.TlsThreadingHTTPServer)
        connection, secured, context = Mock(), Mock(), Mock()
        address = ("127.0.0.1", 1)
        server.tls_context = context

        def wrap(connection_to_wrap, *, server_side):
            self.assertIs(connection_to_wrap, connection)
            self.assertTrue(server_side)
            connection.settimeout.assert_called_once_with(standin.HANDSHAKE_TIMEOUT_SECONDS)
            return secured

        context.wrap_socket.side_effect = wrap
        def delegate(wrapped_connection, client_address):
            self.assertIs(wrapped_connection, secured)
            self.assertEqual(client_address, address)
            self.assertGreater(standin.HTTP_IO_TIMEOUT_SECONDS, 0)
            secured.settimeout.assert_called_once_with(standin.HTTP_IO_TIMEOUT_SECONDS)

        with patch.object(standin.ThreadingHTTPServer, "process_request_thread", side_effect=delegate) as serve:
            server.process_request_thread(connection, address)
            serve.assert_called_once_with(secured, address)

        with patch.object(standin.ThreadingHTTPServer, "process_request_thread") as serve:
            context.wrap_socket.side_effect = TimeoutError()
            server.process_request_thread(connection, address)
            serve.assert_not_called()

        connection.close.assert_called_once_with()
