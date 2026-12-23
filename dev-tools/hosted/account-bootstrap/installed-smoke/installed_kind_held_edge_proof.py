"""Qualify installed Gateway and TCP Proxy edges in a caller-owned, disposable Kind run.

The invoking smoke gate supplies independently recorded Pod and container IDs,
the disposable Kind kubeconfig/context, and the Telnet server CA and hostname.
This helper owns the short-lived local kubectl forward within that invocation.
"""

from __future__ import annotations

import json
import math
import os
import re
import selectors
import socket
import ssl
import subprocess
import time
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path
from urllib.parse import urlsplit

import smoke_common as smoke
from held_admission_qualification import (
    GATEWAY_CONTAINER_PROBE_SCRIPT,
    MAX_HTTP_RESPONSE_BYTES,
    QualificationFailure,
    _http_request,
    parse_gateway_container_probe_output,
    validate_gateway_container_first_party_result,
    validate_out_of_service_response,
    validate_telnet_denial,
)
from kind_smoke_scope import _stop_owned_forward

GATEWAY_CONTAINER = "spring-cloud-gateway"
PROXY_CONTAINER = "tcp-proxy-service"
LOOPBACK = "127.0.0.1"
TELNET_PORT = 2323
READINESS_URL = f"http://{LOOPBACK}:8080/actuator/health/readiness"
PROTECTED_PROXY_READINESS_WAIT_SECONDS = 40
POSITIVE_PLAYER_COMMAND_BUDGETS = {"LOGIN": 100, "JOIN": 65, "PLAY": 110}


@dataclass(frozen=True)
class PodIdentity:
    name: str
    uid: str
    container_id: str

    def __post_init__(self) -> None:
        if (
            not re.fullmatch(r"[a-z0-9](?:[-a-z0-9]{0,251}[a-z0-9])?", self.name)
            or not self.uid
            or not self.container_id
        ):
            raise QualificationFailure("Expected an exact Pod name, UID and container ID")


@dataclass(frozen=True)
class HeldEdgeObservation:
    gateway: PodIdentity
    tcp_proxy: PodIdentity
    gateway_readiness_status: int
    tcp_proxy_readiness_status: int
    gateway_trust: dict[str, str]
    gateway_handshake: dict[str, str]
    telnet_denial: bytes


class _Kind:
    def __init__(self, kubeconfig: Path, context: str, timeout: int, *, cap_timeout=None):
        if not re.fullmatch(r"kind-[a-z0-9](?:[-a-z0-9]*[a-z0-9])?", context):
            raise QualificationFailure("Expected an explicit Kind context")
        self.timeout = timeout
        self.cap_timeout = cap_timeout
        self.read_seconds(self.timeout)
        path = kubeconfig.resolve(strict=True)
        if not path.is_file():
            raise QualificationFailure("Expected an explicit disposable Kind kubeconfig file")
        self.command = [
            "kubectl",
            f"--kubeconfig={path}",
            f"--context={context}",
            "--namespace=dev",
        ]
        config = self.json("config", "view", "-o", "json")
        contexts = config.get("contexts") or []
        clusters = config.get("clusters") or []
        if (
            len(contexts) != 1
            or len(clusters) != 1
            or contexts[0].get("name") != context
            or contexts[0].get("context", {}).get("cluster") != context
            or clusters[0].get("name") != context
        ):
            raise QualificationFailure("Expected a dedicated kubeconfig for the supplied Kind context")
        cluster = clusters[0].get("cluster", {})
        server = urlsplit(cluster.get("server", ""))
        if (
            server.scheme != "https"
            or server.hostname not in {LOOPBACK, "::1"}
            or not server.port
            or server.username
            or server.password
            or server.path
            or server.query
            or server.fragment
            or cluster.get("proxy-url")
            or cluster.get("insecure-skip-tls-verify")
        ):
            raise QualificationFailure("Expected a verified loopback Kind API endpoint")
        if any({"exec", "auth-provider"} & user.get("user", {}).keys() for user in config.get("users") or []):
            raise QualificationFailure("Kind kubeconfig must use direct credentials")

    def read_seconds(self, timeout: float) -> float:
        return timeout if self.cap_timeout is None else self.cap_timeout(timeout)

    def probe_seconds(self) -> str:
        timeout = math.floor(self.read_seconds(self.timeout))
        if timeout < 1:
            raise QualificationFailure("Held-edge probe lacks a full second in the owner deadline")
        return str(timeout)

    def run(self, *args: str) -> bytes:
        timeout = self.read_seconds(self.timeout + 5)
        try:
            result = subprocess.run(
                [*self.command, *args],
                capture_output=True,
                check=False,
                timeout=timeout,
            )
        except (OSError, subprocess.TimeoutExpired) as exc:
            raise QualificationFailure(f"kubectl {args[0]} failed to complete") from exc
        if result.returncode:
            raise QualificationFailure(f"kubectl {args[0]} exited with status {result.returncode}")
        return result.stdout

    def json(self, *args: str) -> dict:
        try:
            document = json.loads(self.run(*args))
        except (ValueError, UnicodeError) as exc:
            raise QualificationFailure(f"kubectl {args[0]} returned malformed JSON") from exc
        if not isinstance(document, dict):
            raise QualificationFailure(f"kubectl {args[0]} returned a non-object JSON result")
        return document

    def check_pod(self, pod: PodIdentity, container: str) -> None:
        document = self.json("get", f"pod/{pod.name}", "-o", "json")
        metadata = document.get("metadata", {})
        status = document.get("status", {})
        containers = [item for item in status.get("containerStatuses", []) if item.get("name") == container]
        if (
            metadata.get("namespace") != "dev"
            or metadata.get("name") != pod.name
            or metadata.get("uid") != pod.uid
            or metadata.get("deletionTimestamp")
            or status.get("phase") != "Running"
            or len(containers) != 1
            or containers[0].get("containerID") != pod.container_id
            or "running" not in containers[0].get("state", {})
        ):
            raise QualificationFailure(f"Exact running {container} Pod identity changed")

    def exec(self, pod: PodIdentity, container: str, command) -> bytes:
        self.check_pod(pod, container)
        args = command(self.probe_seconds())
        try:
            output = self.run("exec", f"pod/{pod.name}", "--container", container, "--", *args)
        except BaseException as probe_error:
            try:
                self.check_pod(pod, container)
            except BaseException as identity_error:  # noqa: BLE001 - retain the primary probe failure and cause
                probe_error.add_note(f"Final Pod identity check failed: {identity_error}")
            raise
        self.check_pod(pod, container)
        return output

    @contextmanager
    def proxy_forward(self, pod: PodIdentity, remote_port: int):
        self.check_pod(pod, PROXY_CONTAINER)
        self.read_seconds(self.timeout)
        try:
            process = subprocess.Popen(
                [*self.command, "port-forward", "--address", LOOPBACK, f"pod/{pod.name}", f":{remote_port}"],
                stdout=subprocess.PIPE,
                stderr=subprocess.STDOUT,
                bufsize=0,
            )
        except OSError as exc:
            raise QualificationFailure("Could not start the owned TCP Proxy Pod forward") from exc
        try:
            port = _forward_port(process.stdout, remote_port, self.timeout, cap_timeout=self.cap_timeout)
            self.check_pod(pod, PROXY_CONTAINER)
            yield port
            if process.poll() is not None:
                raise QualificationFailure("Owned TCP Proxy Pod forward exited during the probe")
        except BaseException:
            try:
                if self.cap_timeout is not None:
                    _stop_owned_forward(process, self.cap_timeout, immediate=True)
                else:
                    self.stop_forward(process, pod)
            finally:
                process.stdout.close()
            raise
        else:
            try:
                self.stop_forward(process, pod)
            finally:
                process.stdout.close()

    def stop_forward(self, process, pod):
        if self.cap_timeout is not None:
            _stop_owned_forward(process, self.cap_timeout)
        else:
            if process.poll() is None:
                process.terminate()
            try:
                process.wait(timeout=5)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait(timeout=5)
        self.check_pod(pod, PROXY_CONTAINER)


def _forward_port(output, remote_port: int, timeout: int, *, cap_timeout=None) -> int:
    deadline = time.monotonic() + timeout
    received = b""
    announcement = re.compile(rf"(?m)^Forwarding from 127\.0\.0\.1:([0-9]{{1,5}}) -> {remote_port}\r?\n".encode())
    with selectors.DefaultSelector() as selector:
        selector.register(output, selectors.EVENT_READ)
        while len(received) < 4096:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                break
            if cap_timeout is not None:
                remaining = cap_timeout(remaining)
            if not selector.select(remaining):
                break
            chunk = os.read(output.fileno(), 4096)
            if not chunk:
                break
            received += chunk
            match = announcement.search(received)
            if match:
                port = int(match[1])
                if 1 <= port <= 65535:
                    return port
    raise QualificationFailure("Owned TCP Proxy Pod forward failed to announce a loopback port")


def _readiness(kind: _Kind, pod: PodIdentity, container: str, component: str) -> int:
    output = kind.exec(
        pod,
        container,
        lambda timeout: (
            "curl", "--silent", "--show-error", "--noproxy", "*",
            "--max-time", timeout, "--max-filesize", str(MAX_HTTP_RESPONSE_BYTES),
            "--write-out", r"\n%{http_code}", READINESS_URL,
        ),
    )
    body, separator, status = output.rpartition(b"\n")
    if not separator or not re.fullmatch(rb"[0-9]{3}", status) or len(body) > MAX_HTTP_RESPONSE_BYTES:
        raise QualificationFailure(f"{container} readiness returned a malformed response")
    code = int(status)
    validate_out_of_service_response(code, body, container, component)
    return code


def _proxy_readiness(kind: _Kind, port: int, timeout: float | None = None) -> tuple[int, bytes]:
    timeout = kind.timeout if timeout is None else timeout
    if kind.cap_timeout is None:
        status, _, body = _http_request(LOOPBACK, port, "GET", "/actuator/health/readiness", timeout)
        return status, body
    # A socket inactivity timeout is not a total HTTP budget. Bound both the
    # loopback-only request and the parent wait, with no curl config or proxy.
    timeout = kind.read_seconds(timeout)
    try:
        result = subprocess.run(
            [
                "curl", "--disable", "--silent", "--show-error", "--noproxy", "*", "--http1.1",
                "--max-time", str(timeout), "--max-filesize", str(MAX_HTTP_RESPONSE_BYTES),
                "--write-out", r"\n%{http_code}", f"http://{LOOPBACK}:{port}/actuator/health/readiness",
            ],
            capture_output=True,
            check=False,
            timeout=timeout,
        )
    except (OSError, subprocess.TimeoutExpired) as exc:
        raise QualificationFailure("TCP Proxy readiness failed to complete") from exc
    body, separator, code = result.stdout.rpartition(b"\n")
    if result.returncode or not separator or not re.fullmatch(rb"[0-9]{3}", code) or len(body) > MAX_HTTP_RESPONSE_BYTES:
        raise QualificationFailure("TCP Proxy readiness returned a malformed or unsuccessful response")
    return int(code), body


def _await_proxy_readiness(kind: _Kind, pod: PodIdentity) -> None:
    """Let the pinned proxy observe the protected readiness publisher before LOGIN."""
    deadline = time.monotonic() + kind.read_seconds(PROTECTED_PROXY_READINESS_WAIT_SECONDS)
    with kind.proxy_forward(pod, 8080) as port:
        while (remaining := deadline - time.monotonic()) > 0:
            status, body = _proxy_readiness(kind, port, remaining)
            if status == 200:
                try:
                    readiness = json.loads(body)
                except (ValueError, UnicodeError) as exc:
                    raise QualificationFailure("TCP Proxy positive readiness was malformed") from exc
                if not isinstance(readiness, dict) or readiness.get("status") != "UP":
                    raise QualificationFailure("TCP Proxy positive readiness was not UP")
                if time.monotonic() >= deadline:
                    break
                kind.read_seconds(1)
                return
            validate_out_of_service_response(status, body, PROXY_CONTAINER, "trafficAdmissionReadiness")
            if (remaining := deadline - time.monotonic()) > 0:
                time.sleep(kind.read_seconds(min(0.25, remaining)))
    raise QualificationFailure("Pinned TCP Proxy never reported UP before fresh Telnet LOGIN")


def _telnet_denial(
    port: int, tls: ssl.SSLContext, hostname: str, timeout: int, *, cap_timeout=None,
) -> bytes:
    deadline = time.monotonic() + timeout
    response = bytearray()

    def remaining() -> float:
        value = deadline - time.monotonic()
        if value <= 0:
            raise TimeoutError("held Telnet deadline expired")
        return value if cap_timeout is None else min(value, cap_timeout(value))

    try:
        with socket.create_connection((LOOPBACK, port), timeout=remaining()) as raw:
            raw.settimeout(remaining())
            with tls.wrap_socket(raw, server_hostname=hostname, suppress_ragged_eofs=False) as conn:
                while True:
                    conn.settimeout(remaining())
                    chunk = conn.recv(1024)
                    if not chunk:
                        break
                    response.extend(chunk)
                    if len(response) > 1024:
                        raise QualificationFailure("Telnet held-admission response was oversized")
    except OSError as exc:
        raise QualificationFailure(f"Verified Telnet TLS probe failed: {exc}") from exc
    if cap_timeout is not None:
        remaining()
    validate_telnet_denial(bytes(response), closed=True)
    return bytes(response)


def prove_held_edges(
    *,
    kubeconfig: Path,
    context: str,
    gateway: PodIdentity,
    tcp_proxy: PodIdentity,
    telnet_ca_file: Path,
    telnet_hostname: str,
    timeout_seconds: int = 10,
    cap_timeout=None,
) -> HeldEdgeObservation:
    """Observe held admission before the installed run's first-OPEN transition."""
    if type(timeout_seconds) is not int or not 1 <= timeout_seconds <= 120:
        raise QualificationFailure("Expected a held-edge timeout between one and 120 seconds")
    if not telnet_hostname or gateway.name == tcp_proxy.name or gateway.uid == tcp_proxy.uid:
        raise QualificationFailure("Expected distinct edge Pods and a Telnet TLS hostname")
    try:
        tls = ssl.create_default_context(cafile=os.fspath(telnet_ca_file))
    except (OSError, ValueError) as exc:
        raise QualificationFailure("Could not load the pinned Telnet TLS CA") from exc
    kind = _Kind(kubeconfig, context, timeout_seconds, cap_timeout=cap_timeout)
    gateway_status = _readiness(kind, gateway, GATEWAY_CONTAINER, "gameplayRouteReadiness")
    with kind.proxy_forward(tcp_proxy, 8080) as port:
        proxy_status, proxy_body = _proxy_readiness(kind, port)
        validate_out_of_service_response(
            proxy_status,
            proxy_body,
            PROXY_CONTAINER,
            "trafficAdmissionReadiness",
        )
    output = kind.exec(
        gateway,
        GATEWAY_CONTAINER,
        lambda timeout: (
            "sh", "-c", GATEWAY_CONTAINER_PROBE_SCRIPT, "held-admission-gateway-probe", timeout,
        ),
    )
    trust, handshake = parse_gateway_container_probe_output(output.decode("ascii", errors="replace"))
    validate_gateway_container_first_party_result(trust, handshake)
    with kind.proxy_forward(tcp_proxy, TELNET_PORT) as port:
        denial = _telnet_denial(port, tls, telnet_hostname, timeout_seconds, cap_timeout=cap_timeout)
    kind.check_pod(gateway, GATEWAY_CONTAINER)
    kind.read_seconds(timeout_seconds)
    return HeldEdgeObservation(gateway, tcp_proxy, gateway_status, proxy_status, trust, handshake, denial)


def prove_open_telnet(
    *,
    kubeconfig: Path,
    context: str,
    tcp_proxy: PodIdentity,
    telnet_ca_file: Path,
    telnet_hostname: str,
    selector: str,
    username: str,
    password: str,
    timeout_seconds: int = 20,
    cap_timeout=None,
    step_results=None,
    step_observer=None,
) -> list[dict]:
    """Prove the installed fixture's positive flow after its runtime and edge owners open."""
    if type(timeout_seconds) is not int or not 1 <= timeout_seconds <= 120:
        raise QualificationFailure("Expected a Telnet probe timeout between one and 120 seconds")
    if not telnet_hostname.strip() or not re.fullmatch(r"[a-z0-9_-]+/[a-z0-9_-]+", selector):
        raise QualificationFailure("Expected the Telnet TLS hostname and exact tenant/world selector")
    if not telnet_ca_file.is_file():
        raise QualificationFailure("Expected the pinned Telnet TLS CA file")

    kind = _Kind(kubeconfig, context, timeout_seconds, cap_timeout=cap_timeout)
    plan = smoke.canonical_fixture_play_steps(
        username, password, selector, "OK WORLDS", "OK LOGIN", "OK PLAY", "OK LOOK",
    )
    plan = plan[1:]  # The positive receipt starts with LOGIN.
    if step_results is None:
        step_results = []

    def execute(sock):
        responses = []

        def step(line, expected, label, timeout):
            checks = [*expected, selector] if label == "WORLDS" else expected
            budget = POSITIVE_PLAYER_COMMAND_BUDGETS.get(label, timeout or timeout_seconds)
            response = smoke.send_telnet_command_and_expect(
                sock, responses, line, checks, label, kind.read_seconds(budget),
                drain_timeout=1.0 if label == "PLAY" else 0.25,
                step_results=step_results, retry_upstream_failure=False,
            )
            kind.read_seconds(timeout_seconds)
            status = ["OK", label]
            if not any(row.split(maxsplit=2)[:2] == status for row in response.splitlines()):
                raise QualificationFailure(f"Telnet did not return the {label} success status")
            if label == "WORLDS" and not smoke.fixture_worlds_response_contains_selector(response, selector):
                raise QualificationFailure("Telnet WORLDS did not list the exact installed fixture")

        smoke.run_command_plan(plan, step, step_observer=step_observer)

    _await_proxy_readiness(kind, tcp_proxy)
    with kind.proxy_forward(tcp_proxy, TELNET_PORT) as port:
        smoke.run_transport_session(
            lambda: smoke.open_telnet_socket(
                LOOPBACK, port, kind.read_seconds(timeout_seconds),
                tls_enabled=True, tls_server_hostname=telnet_hostname, tls_ca_file=telnet_ca_file,
            ),
            execute,
            "Installed TLS Telnet",
        )
    kind.read_seconds(timeout_seconds)
    return step_results
