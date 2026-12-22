"""Keep post-OPEN edge probes on a single injected owner budget."""

import json
import subprocess
import unittest
from pathlib import Path
from unittest.mock import Mock, call, patch

import installed_kind_held_edge_proof as held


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
