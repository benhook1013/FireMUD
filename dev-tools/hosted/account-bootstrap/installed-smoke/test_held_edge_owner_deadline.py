"""Keep post-OPEN edge probes on a single injected owner budget."""

import json
import subprocess
import unittest
from contextlib import contextmanager
from pathlib import Path
from unittest.mock import Mock, call, patch

import installed_kind_held_edge_proof as held
import installed_kind_ingress_spec as ingress


class HeldEdgeOwnerDeadlineTest(unittest.TestCase):
    def _mocked_exec(self):
        kind = held._Kind.__new__(held._Kind)
        pod = held.PodIdentity("gateway", "fixture-gateway", "container-gateway")
        container = held.GATEWAY_CONTAINER
        calls = Mock()
        kind.check_pod = calls.check_pod
        kind.probe_seconds = calls.probe_seconds
        kind.run = calls.run
        calls.probe_seconds.return_value = "4"
        calls.command.return_value = ["fixture-probe", "4"]
        calls.run.return_value = b"fixture output"
        expected = [
            call.check_pod(pod, container),
            call.probe_seconds(),
            call.command("4"),
            call.run("exec", "pod/gateway", "--container", container, "--", "fixture-probe", "4"),
            call.check_pod(pod, container),
        ]
        return kind, pod, container, calls, expected

    def test_exec_keeps_probe_failure_when_final_identity_check_also_fails(self):
        kind, pod, container, calls, expected = self._mocked_exec()
        primary = held.QualificationFailure("kubectl exec failed to complete")
        secondary = held.QualificationFailure("Exact running gateway Pod identity changed")
        calls.run.side_effect = primary
        calls.check_pod.side_effect = [None, secondary]

        with self.assertRaises(held.QualificationFailure) as raised:
            kind.exec(pod, container, calls.command)

        self.assertIs(raised.exception, primary)
        self.assertEqual(str(raised.exception), "kubectl exec failed to complete")
        self.assertEqual(raised.exception.__notes__, [f"Final Pod identity check failed: {secondary}"])
        self.assertEqual(calls.mock_calls, expected)

    def test_exec_keeps_probe_failure_when_final_identity_check_succeeds(self):
        kind, pod, container, calls, expected = self._mocked_exec()
        primary = held.QualificationFailure("kubectl exec failed to complete")
        calls.run.side_effect = primary

        with self.assertRaises(held.QualificationFailure) as raised:
            kind.exec(pod, container, calls.command)

        self.assertIs(raised.exception, primary)
        self.assertFalse(getattr(raised.exception, "__notes__", []))
        self.assertEqual(calls.mock_calls, expected)

    def test_exec_rejects_successful_probe_when_final_identity_or_deadline_fails(self):
        for secondary in (
            held.QualificationFailure("Exact running gateway Pod identity changed"),
            RuntimeError("receiver expired"),
        ):
            with self.subTest(error=secondary):
                kind, pod, container, calls, expected = self._mocked_exec()
                calls.check_pod.side_effect = [None, secondary]

                with self.assertRaises(type(secondary)) as raised:
                    kind.exec(pod, container, calls.command)

                self.assertIs(raised.exception, secondary)
                self.assertEqual(calls.mock_calls, expected)

    def test_exec_accepts_probe_output_only_after_final_identity_check_succeeds(self):
        kind, pod, container, calls, expected = self._mocked_exec()

        self.assertEqual(kind.exec(pod, container, calls.command), b"fixture output")
        self.assertEqual(calls.mock_calls, expected)

    def test_completed_held_edge_proof_caps_every_operation_and_reaps_forwards(self):
        seconds = 8.75
        deadlines = []
        probes = []
        forwards = []
        context = "kind-fixture"
        gateway = held.PodIdentity("gateway", "fixture-gateway", "container-gateway")
        proxy = held.PodIdentity("proxy", "fixture-proxy", "container-proxy")
        readiness = b'{"status":"OUT_OF_SERVICE"}\n503'

        def cap(limit):
            deadlines.append(seconds)
            if seconds <= 0:
                raise RuntimeError("receiver expired")
            return min(limit, seconds)

        def run(command, **kwargs):
            nonlocal seconds
            self.assertEqual(kwargs["timeout"], seconds)
            seconds -= 0.25
            if command[0] == "curl":
                probes.append("proxy readiness")
                self.assertEqual(command[1], "--disable")
                self.assertEqual(command[-1], "http://127.0.0.1:31999/actuator/health/readiness")
                output = readiness
            elif "config" in command:
                output = json.dumps({
                    "contexts": [{"name": context, "context": {"cluster": context}}],
                    "clusters": [{"name": context, "cluster": {"server": "https://127.0.0.1:6443"}}],
                }).encode()
            elif "get" in command:
                pod, container = (gateway, held.GATEWAY_CONTAINER) if "pod/gateway" in command else (
                    proxy, held.PROXY_CONTAINER,
                )
                output = json.dumps({
                    "metadata": {"namespace": "dev", "name": pod.name, "uid": pod.uid},
                    "status": {
                        "phase": "Running",
                        "containerStatuses": [
                            {"name": container, "containerID": pod.container_id, "state": {"running": {}}},
                        ],
                    },
                }).encode()
            else:
                self.assertIn("exec", command)
                if "curl" in command:
                    probes.append("gateway readiness")
                    self.assertEqual(int(command[command.index("--max-time") + 1]), int(seconds + 0.25))
                    output = readiness
                else:
                    probes.append("gateway handshake")
                    self.assertEqual(int(command[-1]), int(seconds + 0.25))
                    output = b"fixture gateway observations"
            return subprocess.CompletedProcess(command, 0, output)

        def popen(*_args, **_kwargs):
            child = Mock()
            child.poll.side_effect = [None, None]
            forwards.append(child)
            return child

        def ready(_stdout, _remote, _timeout, *, cap_timeout):
            self.assertIs(cap_timeout, cap)
            self.assertEqual(cap_timeout(10), seconds)
            return 31999

        def telnet(_port, _tls, _hostname, _timeout, *, cap_timeout):
            self.assertIs(cap_timeout, cap)
            self.assertEqual(cap_timeout(10), seconds)
            return b"fixture held denial"

        with (
            patch.object(Path, "resolve", return_value=Path("fixture-kubeconfig")),
            patch.object(Path, "is_file", return_value=True),
            patch.object(held.ssl, "create_default_context", return_value=Mock()),
            patch.object(held.subprocess, "run", side_effect=run),
            patch.object(held.subprocess, "Popen", side_effect=popen),
            patch.object(held, "_forward_port", side_effect=ready),
            patch.object(held, "_telnet_denial", side_effect=telnet),
            patch.object(held, "parse_gateway_container_probe_output", return_value=({}, {})),
            patch.object(held, "validate_gateway_container_first_party_result") as validate,
        ):
            got = held.prove_held_edges(
                kubeconfig=Path("fixture-kubeconfig"), context=context, gateway=gateway, tcp_proxy=proxy,
                telnet_ca_file=Path("fixture-ca"), telnet_hostname="fixture", cap_timeout=cap,
            )
        self.assertEqual(probes, ["gateway readiness", "proxy readiness", "gateway handshake"])
        self.assertEqual((got.gateway_readiness_status, got.tcp_proxy_readiness_status), (503, 503))
        self.assertEqual(got.telnet_denial, b"fixture held denial")
        self.assertGreater(len(deadlines), 14)
        validate.assert_called_once_with({}, {})
        self.assertEqual(len(forwards), 2)
        for child in forwards:
            child.terminate.assert_called_once_with()
            child.wait.assert_called_once()
            child.stdout.close.assert_called_once_with()


    def test_default_proxy_readiness_has_a_total_budget_even_on_trickling_reply(self):
        kind = held._Kind.__new__(held._Kind)
        kind.timeout = 20
        kind.cap_timeout = None
        remaining = 1.25
        # A trickling peer may keep the old socket inactivity timeout alive. The
        # bounded curl process must time out even if bytes have already arrived.
        partial = b'{"status":'
        with (
            patch(
                "held_admission_qualification.http.client.HTTPConnection",
                side_effect=AssertionError("unbounded socket path must not be used"),
            ) as raw_http,
            patch.object(
                held.subprocess, "run",
                side_effect=subprocess.TimeoutExpired("curl", remaining, output=partial),
            ) as run,
            self.assertRaisesRegex(held.QualificationFailure, "readiness failed to complete"),
        ):
            held._proxy_readiness(kind, 31999, remaining)

        raw_http.assert_not_called()
        run.assert_called_once()
        command = run.call_args.args[0]
        self.assertEqual(command[:2], ["curl", "--disable"])
        self.assertEqual(command[command.index("--max-time") + 1], str(remaining))
        self.assertEqual(command[command.index("--max-filesize") + 1], str(held.MAX_HTTP_RESPONSE_BYTES))
        self.assertEqual(command[command.index("--noproxy") + 1], "*")
        self.assertEqual(command[-1], "http://127.0.0.1:31999/actuator/health/readiness")
        self.assertEqual(run.call_args.kwargs["timeout"], remaining)

    def test_default_proxy_readiness_keeps_held_and_positive_statuses(self):
        kind = held._Kind.__new__(held._Kind)
        kind.timeout = 20
        kind.cap_timeout = None
        for code, body in ((503, b'{"status":"OUT_OF_SERVICE"}'), (200, b'{"status":"UP"}')):
            with self.subTest(code=code), patch.object(
                held.subprocess, "run",
                return_value=subprocess.CompletedProcess([], 0, body + b"\n" + str(code).encode()),
            ) as run:
                self.assertEqual(held._proxy_readiness(kind, 31999), (code, body))
                self.assertEqual(run.call_args.kwargs["timeout"], kind.timeout)

    def test_positive_telnet_waits_for_pinned_proxy_readiness_before_connecting(self):
        events = []
        proxy = held.PodIdentity("proxy", "fixture-proxy", "container-proxy")
        kind = Mock(timeout=20)
        kind.read_seconds.side_effect = lambda seconds: min(seconds, 80)

        @contextmanager
        def forward(pod, port):
            self.assertEqual(pod, proxy)
            events.append(("forward", port))
            yield 31999

        def readiness(_kind, port, timeout):
            self.assertEqual(port, 31999)
            self.assertGreater(timeout, 0)
            events.append(("readiness", port))
            if events.count(("readiness", port)) == 1:
                return 503, b'{"status":"OUT_OF_SERVICE"}'
            return 200, b'{"status":"UP"}'

        def play_session(_open, execute, _label):
            events.append(("client", None))
            execute(object())

        def command(_sock, _responses, _line, _checks, label, _timeout, **_options):
            return f"OK {label}\ntenant/world"

        kind.proxy_forward.side_effect = forward
        with (
            patch.object(Path, "is_file", return_value=True),
            patch.object(held, "_Kind", return_value=kind),
            patch.object(held, "_proxy_readiness", side_effect=readiness),
            patch.object(held.time, "monotonic", side_effect=[0, 1, 21, 22, 23]),
            patch.object(held.time, "sleep"),
            patch.object(held.smoke, "run_transport_session", side_effect=play_session),
            patch.object(held.smoke, "send_telnet_command_and_expect", side_effect=command) as send,
        ):
            held.prove_open_telnet(
                kubeconfig=Path("fixture-kubeconfig"), context="kind-fixture", tcp_proxy=proxy,
                telnet_ca_file=Path("fixture-ca"), telnet_hostname="fixture", selector="tenant/world",
                username="fixture", password="demo",
            )

        self.assertEqual(events, [
            ("forward", 8080), ("readiness", 31999), ("readiness", 31999),
            ("forward", held.TELNET_PORT), ("client", None),
        ])
        kind.read_seconds.assert_any_call(110)
        play = next(args for args, _ in send.call_args_list if args[4] == "PLAY")
        self.assertEqual(play[5], 80)

    def test_positive_telnet_uses_a_bounded_readiness_window(self):
        proxy = held.PodIdentity("proxy", "fixture-proxy", "container-proxy")
        kind = Mock(timeout=20, read_seconds=lambda seconds: seconds)

        @contextmanager
        def forward(pod, port):
            self.assertEqual((pod, port), (proxy, 8080))
            yield 31999

        kind.proxy_forward.side_effect = forward
        with (
            patch.object(Path, "is_file", return_value=True),
            patch.object(held, "_Kind", return_value=kind),
            patch.object(held, "_proxy_readiness", return_value=(503, b'{"status":"OUT_OF_SERVICE"}')),
            patch.object(held.time, "monotonic", side_effect=[0, 1, 40, 40]),
            patch.object(held.smoke, "run_transport_session") as client,
            self.assertRaisesRegex(held.QualificationFailure, "never reported UP"),
        ):
            held.prove_open_telnet(
                kubeconfig=Path("fixture-kubeconfig"), context="kind-fixture", tcp_proxy=proxy,
                telnet_ca_file=Path("fixture-ca"), telnet_hostname="fixture", selector="tenant/world",
                username="fixture", password="demo",
            )
        client.assert_not_called()


    def test_only_the_opt_in_private_listener_is_discoverable_during_held_pod_readiness(self):
        common = {
            "node": "fixture-node",
            "gateway_image": "gateway@sha256:" + "a" * 64,
            "tcp_proxy_image": "tcp-proxy@sha256:" + "b" * 64,
            "gateway_service_account": ingress.GATEWAY,
            "tcp_proxy_service_account": ingress.TCP_PROXY,
            "gateway_jwt": ingress.SecretKey("gateway-jwt", "value"),
            "tcp_proxy_jwt": ingress.SecretKey("proxy-jwt", "value"),
            "cache_host": "redis-cache",
            "cache_port": 6379,
        }
        for name in (
            "gateway_grpc", "tcp_proxy_grpc", "gateway_ws_server",
            "tcp_proxy_ws_client", "gateway_gameplay_client", "tcp_proxy_telnet_server",
        ):
            common[name] = ingress.TlsSecret(name.replace("_", "-"))

        for enabled in (False, True):
            with self.subTest(enabled=enabled):
                services = {
                    resource["metadata"]["name"]: resource["spec"]
                    for resource in ingress.render_ingress(**common, installed_tcp_readiness=enabled)
                    if resource["kind"] == "Service"
                }
                self.assertEqual(
                    services[ingress.GATEWAY_MTLS].get("publishNotReadyAddresses", False), enabled,
                )
                self.assertEqual(
                    services[ingress.GATEWAY_MTLS]["ports"],
                    [{"name": "gateway-ws-mtls", "port": 443, "targetPort": "gateway-ws-mtls"}],
                )
                self.assertNotIn("publishNotReadyAddresses", services[ingress.GATEWAY])
                self.assertNotIn("publishNotReadyAddresses", services[ingress.TCP_PROXY])
