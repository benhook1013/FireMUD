"""Keep post-OPEN edge probes on a single injected owner budget."""

import json
import subprocess
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

import installed_kind_held_edge_proof as held


class HeldEdgeOwnerDeadlineTest(unittest.TestCase):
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
