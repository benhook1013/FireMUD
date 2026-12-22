#!/usr/bin/env bash
set -euo pipefail

# Mock contracts never admit work to the live user resource slot.
export CI=true

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
RUN_OWNED_COMPOSE_HELPER="$ROOT_DIR/dev-tools/smoke/run-owned-compose.sh"

# The shared Smoke Compose stack consumes only the trusted, immutable MinIO
# images. The PR-local workflow supplies its separately built images through
# docker-compose.pr-local-minio.override.yml.
grep -Fq 'image: ghcr.io/benhook1013/minio-server@sha256:94ece65e582c8410b62f04d956119da50ce423f23c8c02a76ff3a342b5cd5485' "$ROOT_DIR/docker/docker-compose.yml"
grep -Fq 'image: ghcr.io/benhook1013/minio-client@sha256:28c57b6c6564fa6b39bb99a68cd61b3494a730b08938c9d97be14c2b6c9f1dcf' "$ROOT_DIR/docker/docker-compose.yml"
grep -Fq 'image: ghcr.io/benhook1013/minio-server@sha256:94ece65e582c8410b62f04d956119da50ce423f23c8c02a76ff3a342b5cd5485' "$ROOT_DIR/k8s/helm/firemud/values-hosted-shared.example.yaml"
grep -Fq '"ghcr.io/benhook1013/minio-server@sha256:94ece65e582c8410b62f04d956119da50ce423f23c8c02a76ff3a342b5cd5485"' "$ROOT_DIR/dev-tools/hosted/preview/validate-preview-artifact.py"
grep -Fq '"ghcr.io/benhook1013/minio-client@sha256:28c57b6c6564fa6b39bb99a68cd61b3494a730b08938c9d97be14c2b6c9f1dcf"' "$ROOT_DIR/dev-tools/hosted/preview/validate-preview-artifact.py"
if grep -Fq 'quay.io/minio/' "$ROOT_DIR/dev-tools/hosted/preview/validate-preview-artifact.py"; then
    echo "preview validation must not allow Quay MinIO images" >&2
    exit 1
fi
grep -Fq '"ghcr.io/benhook1013/minio-server@sha256:94ece65e582c8410b62f04d956119da50ce423f23c8c02a76ff3a342b5cd5485",' "$ROOT_DIR/dev-tools/hosted/preview/validate-preview-artifact.py"
if grep -Eq 'image: quay\.io/minio/(minio|mc):' "$ROOT_DIR/docker/docker-compose.yml"; then
    echo "shared Smoke Compose must not pull MinIO from Quay" >&2
    exit 1
fi

command -v openssl >/dev/null 2>&1 || {
    echo "openssl is required to generate TLS certificates for this smoke contract" >&2
    exit 1
}

python3 - <<'PY' "$ROOT_DIR"
import contextlib
import io
import json
import socket
import ssl
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path
from unittest.mock import patch

root = Path(sys.argv[1])
sys.path.insert(0, str(root / "dev-tools" / "smoke"))

import smoke_common
import held_admission_qualification as held_admission
from smoke_common import (
    open_telnet_socket,
    run_telnet_smoke_session,
    run_transport_session,
    run_websocket_smoke_session,
)

# A timed-out capped command wakes its exact fake socket and joins the
# watchdog before returning, whether the command was sending or reading.
class CommandClock:
    now = 100.0

    def monotonic(self):
        return self.now

    def sleep(self, seconds):
        self.now += seconds


class CommandTimer:
    def __init__(self, remaining, callback):
        self.deadline = command_clock.now + remaining
        self.callback = callback
        self.cancelled = self.joined = False
        command_timers.append(self)

    def start(self):
        pass

    def cancel(self):
        self.cancelled = True

    def join(self):
        assert self.cancelled
        self.joined = True

    def expire(self):
        assert not self.cancelled
        command_clock.now = self.deadline
        self.callback()


class CommandSocket:
    def __init__(self, blocked_at=None):
        self.sock = self
        self.blocked_at = blocked_at
        self.sent = []
        self.interrupts = 0

    def settimeout(self, timeout):
        assert timeout > 0

    def send(self, command):
        self.sent.append(command)
        self.interrupt_if_blocked("send")

    def recv(self):
        self.interrupt_if_blocked("read")
        raise AssertionError("unexpected read")

    def interrupt_if_blocked(self, phase):
        if self.blocked_at == phase:
            command_timers[-1].expire()
            assert self.interrupts == 1
            raise OSError("fake socket interrupted")

    def shutdown(self, how):
        assert how == socket.SHUT_RDWR
        self.interrupts += 1


for phase in ("send", "read"):
    command_clock, command_timers = CommandClock(), []
    ws = CommandSocket(phase)
    results = []
    with patch.object(smoke_common.time, "monotonic", command_clock.monotonic), patch.object(
        smoke_common.threading, "Timer", CommandTimer
    ):
        try:
            smoke_common.run_websocket_command_plan(
                ws, [("LOOK", ["OK LOOK"], "LOOK"), ("LOOK", ["OK LOOK"], "LOOK")],
                10, results, cap_timeout=lambda _: 2,
            )
        except smoke_common.ProbeCommandTimeout:
            pass
        else:
            raise AssertionError("capped command did not time out")
    assert ws.sent == ["LOOK"] and not results and ws.interrupts == 1
    assert len(command_timers) == 1 and command_timers[0].joined

# Discovery's ordinary retry must share the same absolute deadline.
command_clock, command_timers = CommandClock(), []
ws = CommandSocket()
results = []
budgets = []
with patch.object(smoke_common.time, "monotonic", command_clock.monotonic), patch.object(
    smoke_common.time, "sleep", command_clock.sleep
), patch.object(smoke_common.threading, "Timer", CommandTimer), patch.object(
    smoke_common, "wait_for_incremental_response", side_effect=["other world", "expected world"]
), contextlib.redirect_stdout(io.StringIO()):
    smoke_common.run_websocket_command_plan(
        ws, [("WORLDS", ["world"], "WORLDS")], 10, results,
        discovery_selector="expected world",
        discovery_response_contains_selector=lambda response, selected: response == selected,
        cap_timeout=lambda requested: budgets.append(requested) or 2,
    )
assert budgets == [10] and ws.sent == ["WORLDS", "WORLDS"]
assert [timer.deadline for timer in command_timers] == [102.0, 102.0]
assert all(timer.joined for timer in command_timers) and ws.interrupts == 0
assert [result["response"] for result in results] == ["other world", "expected world"]

# The default transport path neither needs a raw socket nor starts a timer.
with patch.object(smoke_common.threading, "Timer", side_effect=AssertionError("uncapped watchdog")), patch.object(
    smoke_common, "wait_for_incremental_response", return_value="OK LOOK"
), contextlib.redirect_stdout(io.StringIO()):
    ws = CommandSocket()
    del ws.sock
    smoke_common.run_websocket_command_plan(ws, [("LOOK", ["OK LOOK"], "LOOK")], 10)
assert ws.sent == ["LOOK"] and ws.interrupts == 0

# Typed evidence is command-local and requires successful LOGIN, not log matching.
class ClassificationSocket:
    def settimeout(self, timeout):
        pass

    def send(self, command):
        pass


for label, command, response, prior, expected_type in [
    ("PLAY", "PLAY demo", "ERROR ENTITLEMENT_UNAVAILABLE", [{"label": "LOGIN", "response": "OK LOGIN"}], smoke_common.PlayEntitlementUnavailable),
    ("PLAY", "PLAY demo", "ERROR ENTITLEMENT_UNAVAILABLE Gameplay entitlement is temporarily unavailable. Retry PLAY shortly.", [{"label": "LOGIN", "response": "OK LOGIN"}], smoke_common.PlayEntitlementUnavailable),
    ("PLAY", "PLAY demo", "ERROR ENTITLEMENT_UNAVAILABLE extra", [{"label": "LOGIN", "response": "OK LOGIN"}], smoke_common.ExplicitProtocolFailure),
    ("PLAY", "PLAY demo", "ERROR ENTITLEMENT_UNAVAILABLE Gameplay entitlement is temporarily unavailable. Retry PLAY shortly. more", [{"label": "LOGIN", "response": "OK LOGIN"}], smoke_common.ExplicitProtocolFailure),
    ("PLAY", "PLAY demo", "ERROR ENTITLEMENT_UNAVAILABLE Another message.", [{"label": "LOGIN", "response": "OK LOGIN"}], smoke_common.ExplicitProtocolFailure),
    ("PLAY", "PLAY demo", "ERROR UNAVAILABLE", [{"label": "LOGIN", "response": "OK LOGIN"}], smoke_common.ExplicitProtocolFailure),
    ("PLAY", "LOOK demo", "ERROR ENTITLEMENT_UNAVAILABLE", [{"label": "LOGIN", "response": "OK LOGIN"}], smoke_common.ExplicitProtocolFailure),
    ("LOGIN", "LOGIN user secret", "ERROR ENTITLEMENT_UNAVAILABLE", [], smoke_common.ExplicitProtocolFailure),
    ("PLAY", "PLAY demo", "ERROR ENTITLEMENT_UNAVAILABLE", [], smoke_common.ExplicitProtocolFailure),
    ("PLAY", "PLAY demo", "ERROR ENTITLEMENT_UNAVAILABLE", [{"label": "LOGIN", "response": "ERROR LOGIN"}], smoke_common.ExplicitProtocolFailure),
]:
    with patch.object(smoke_common, "wait_for_incremental_response", side_effect=smoke_common.ExplicitProtocolFailure(response)):
        try:
            smoke_common.send_websocket_command_and_expect(
                ClassificationSocket(), [], command, ["OK " + label], label, 1, step_results=prior
            )
        except Exception as exc:
            assert type(exc) is expected_type, (label, response, type(exc), expected_type)
        else:
            raise AssertionError("Protocol failure was concealed")


# Execute the actual held branch with disposable probe commands: prerequisite
# failure must prevent classification, and no failed probe becomes success.
held_branch_source = (root / "dev-tools/verify-smoke-images.sh").read_text().split(
    '  run_held_admission_qualification "${COMPOSE_FILES[@]}"', 1
)[1]
assert "WS_SMOKE_SCRIPT" in held_branch_source
with tempfile.TemporaryDirectory() as directory:
    probe = Path(directory) / "probe.sh"
    output = Path(directory) / "output"
    for phase, qualification_status, probe_status, expected_output in [
        ("", 0, 86, "known_play_failure=direct-backend-play-entitlement-unavailable-after-login\n"),
        ("", 1, 86, ""),
        ("", 0, 1, ""),
        ("", 0, 0, "preview_artifact_qualified=true\n"),
        ("login", 0, 0, "held_play_phase=login\n"),
        ("login", 0, 86, ""),
    ]:
        probe.write_text(f"exit {probe_status}\n")
        output.write_text("")
        code = (
            f"WS_SMOKE_SCRIPT={probe}; GITHUB_OUTPUT={output}; "
            f"FIREMUD_SMOKE_HELD_PLAY_PHASE={phase}; "
            f"run_held_admission_qualification() {{ return {qualification_status}; }}; "
            'if false; then :; else\nrun_held_admission_qualification;\n' + held_branch_source
        )
        result = subprocess.run(["bash", "-e", "-c", code], capture_output=True, text=True, check=False)
        assert result.returncode == (qualification_status or probe_status), result
        assert output.read_text() == expected_output, result


assert held_admission.format_success_message() == (
    "Held-admission edge qualification passed. It proves Gateway/Telnet denial only; "
    "the direct backend positive proof is separate. Successful public Gateway/Telnet "
    "admission remains unproved."
)


held_services = {
    service: {
        "Service": service,
        "State": "running",
        "Health": (
            "unhealthy"
            if service in held_admission.HELD_ADMISSION_SERVICES
            else "healthy"
        ),
    }
    for service in held_admission.REQUIRED_SERVICES
}
assert held_admission.classify_compose_status(held_services)[0] == "ready"
pending_services = dict(held_services)
pending_services.pop("world-management-service")
assert held_admission.classify_compose_status(pending_services)[0] == "pending"

assert held_admission.parse_compose_status(
    json.dumps(list(held_services.values()))
)["gateway"]["Health"] == "unhealthy"
for invalid_status_output in ("", "not-json", '{"Service":"gateway"}'):
    try:
        held_admission.parse_compose_status(invalid_status_output)
    except held_admission.QualificationFailure:
        pass
    else:
        raise AssertionError(
            f"malformed Compose status was accepted: {invalid_status_output!r}"
        )


expected_compose_command = [
    "docker",
    "compose",
    "-f",
    "compose.yml",
    "ps",
    "--all",
    "--format",
    "json",
]


def timeout_compose_status(command, **options):
    assert command == expected_compose_command
    assert 0 < options["timeout"] <= 10
    raise subprocess.TimeoutExpired(command, options["timeout"])


with patch.object(held_admission.subprocess, "run", side_effect=timeout_compose_status):
    try:
        held_admission.wait_for_compose_state(["-f", "compose.yml"], 10, 5)
    except held_admission.QualificationFailure as exc:
        assert "Timed out inspecting run-owned Compose status" in str(exc)
    else:
        raise AssertionError("a stalled Compose status command did not hit its bounded timeout")

exited_services = dict(held_services)
exited_services[held_admission.REQUIRED_SERVICES[0]] = {
    **exited_services[held_admission.REQUIRED_SERVICES[0]],
    "State": "exited",
}


def exited_compose_status(command, **options):
    assert command == expected_compose_command
    return subprocess.CompletedProcess(
        command,
        0,
        stdout=json.dumps(list(exited_services.values())),
        stderr="",
    )


with patch.object(held_admission.subprocess, "run", side_effect=exited_compose_status):
    try:
        held_admission.wait_for_compose_state(["-f", "compose.yml"], 10, 5)
    except held_admission.QualificationFailure as exc:
        assert f"{held_admission.REQUIRED_SERVICES[0]} is not running: exited" in str(exc)
    else:
        raise AssertionError("an exited required Compose service was not rejected immediately")

for service in held_admission.HELD_ADMISSION_SERVICES:
    unexpectedly_ready_services = dict(held_services)
    unexpectedly_ready_services[service] = {
        **held_services[service],
        "Health": "healthy",
    }
    try:
        held_admission.classify_compose_status(unexpectedly_ready_services)
    except held_admission.QualificationFailure:
        pass
    else:
        raise AssertionError(f"held admission must fail when {service} reports healthy")

held_admission.validate_out_of_service_response(
    503,
    b'{"status":"OUT_OF_SERVICE"}',
    "Gateway",
    "gameplayRouteReadiness",
)
for status_code, body in (
    (200, b'{"status":"UP"}'),
    (503, b""),
    (503, b"not-json"),
    (503, b'{"status":"DOWN"}'),
):
    try:
        held_admission.validate_out_of_service_response(
            status_code, body, "Gateway", "gameplayRouteReadiness"
        )
    except held_admission.QualificationFailure:
        pass
    else:
        raise AssertionError("malformed or unexpected readiness result was accepted")

held_admission.validate_gateway_first_party_denial(
    403,
    {held_admission.GATEWAY_ERROR_CLASS_HEADER: held_admission.GATEWAY_HELD_ERROR_CLASS},
    b"",
)
for status_code, headers, body in (
    (101, {}, b""),
    (403, {}, b""),
    (403, {held_admission.GATEWAY_ERROR_CLASS_HEADER: "CONNECT_TOKEN_MISSING"}, b""),
    (
        403,
        {
            held_admission.GATEWAY_ERROR_CLASS_HEADER:
            held_admission.GATEWAY_HELD_ERROR_CLASS
        },
        b"unexpected",
    ),
):
    try:
        held_admission.validate_gateway_first_party_denial(
            status_code, headers, body
        )
    except held_admission.QualificationFailure:
        pass
    else:
        raise AssertionError("missing or unexpected Gateway handshake result was accepted")

gateway_probe_output = (
    "SMOKE_GATEWAY_TRUST allow=false tls=true cidr0=172.16.0.0/12 extra_indexes=none\n"
    "SMOKE_GATEWAY_RESULT local_ip=127.0.0.1 remote_ip=127.0.0.1 status=403 "
    "class=expected class_count=1 body_bytes=0 curl=ok headers=ok downloaded=0\n"
)
gateway_trust, gateway_probe = held_admission.parse_gateway_container_probe_output(
    gateway_probe_output
)
held_admission.validate_gateway_container_first_party_result(
    gateway_trust, gateway_probe
)
for invalid_gateway_output in (
    gateway_probe_output.replace("remote_ip=127.0.0.1", "remote_ip=172.16.0.2"),
    gateway_probe_output.replace("class=expected", "class=missing"),
    gateway_probe_output.replace("status=403", "status=101"),
    gateway_probe_output.replace("class_count=1", "class_count=2"),
    gateway_probe_output.replace("body_bytes=0", "body_bytes=1"),
    gateway_probe_output.replace("extra_indexes=none", "extra_indexes=present"),
    gateway_probe_output.replace("tls=true", "tls=unexpected"),
    gateway_probe_output.replace("allow=false", "allow=true"),
    gateway_probe_output.replace("tls=true", "tls=false"),
    gateway_probe_output.replace("downloaded=0", "downloaded=1"),
    gateway_probe_output.splitlines()[0] + "\n",
    "SMOKE_GATEWAY_TRUST allow=false allow=false tls=true cidr0=172.16.0.0/12 extra_indexes=none\n"
    + gateway_probe_output.splitlines()[1]
    + "\n",
    gateway_probe_output + "x" * held_admission.MAX_GATEWAY_PROBE_OUTPUT_BYTES,
):
    try:
        parsed_trust, parsed_probe = held_admission.parse_gateway_container_probe_output(
            invalid_gateway_output
        )
        held_admission.validate_gateway_container_first_party_result(
            parsed_trust, parsed_probe
        )
    except held_admission.QualificationFailure:
        pass
    else:
        raise AssertionError("unexpected Gateway container peer or response evidence was accepted")


def successful_gateway_container_probe(command, **options):
    assert command[:9] == [
        "docker",
        "compose",
        "-f",
        "compose.yml",
        "exec",
        "-T",
        "gateway",
        "sh",
        "-c",
    ]
    assert command[-2:] == ["held-admission-gateway-probe", "5"]
    probe_script = command[9]
    assert "http://127.0.0.1:8080/ws/game" in probe_script
    assert "--noproxy '*'" in probe_script
    assert "--max-time \"$timeout_seconds\"" in probe_script
    assert "X-Proxy-Client-IP" not in probe_script
    assert "remote_ip" in probe_script and "local_ip" in probe_script
    assert options["timeout"] == 5
    assert options["capture_output"] and options["text"]
    return subprocess.CompletedProcess(command, 0, stdout=gateway_probe_output, stderr="")


with patch.object(held_admission.subprocess, "run", side_effect=successful_gateway_container_probe):
    with contextlib.redirect_stdout(io.StringIO()) as gateway_probe_log:
        held_admission._assert_gateway_first_party_denial(["-f", "compose.yml"], 5)
    assert "does not prove host-published ingress" in gateway_probe_log.getvalue()

trust_mismatch = subprocess.CompletedProcess(
    ["docker", "compose"],
    21,
    stdout=(
        "SMOKE_GATEWAY_TRUST allow=false tls=true cidr0=unexpected extra_indexes=none\n"
    ),
    stderr="",
)
with patch.object(held_admission.subprocess, "run", return_value=trust_mismatch):
    try:
        held_admission._assert_gateway_first_party_denial(["-f", "compose.yml"], 5)
    except held_admission.QualificationFailure as exc:
        assert "trust configuration did not match" in str(exc)
        assert "cidr0=unexpected" in str(exc)
    else:
        raise AssertionError("unexpected Gateway TCP trust inputs were accepted")

with patch.object(
    held_admission.subprocess,
    "run",
    side_effect=subprocess.TimeoutExpired(["docker", "compose"], 5),
):
    try:
        held_admission._assert_gateway_first_party_denial(["-f", "compose.yml"], 5)
    except held_admission.QualificationFailure as exc:
        assert "loopback handshake timed out" in str(exc)
    else:
        raise AssertionError("a stalled Gateway container probe did not hit its bounded timeout")

held_admission.validate_telnet_denial(
    held_admission.TELNET_HELD_DENIAL.encode("ascii"), closed=True
)
for response, closed in (
    (b"", True),
    (b"", False),
    (b"DISCONNECT other reason\n", True),
):
    try:
        held_admission.validate_telnet_denial(response, closed)
    except held_admission.QualificationFailure:
        pass
    else:
        raise AssertionError("missing, silent, or unexpected Telnet result was accepted")

silent_listener = socket.socket()
silent_listener.bind(("127.0.0.1", 0))
silent_listener.listen(1)
silent_port = silent_listener.getsockname()[1]


def hold_telnet_connection_silent():
    peer, _ = silent_listener.accept()
    with peer:
        time.sleep(0.2)


silent_peer = threading.Thread(target=hold_telnet_connection_silent, daemon=True)
silent_peer.start()
try:
    held_admission._assert_telnet_denial("127.0.0.1", silent_port, 0.05)
except held_admission.QualificationFailure as exc:
    assert "timed out" in str(exc)
else:
    raise AssertionError("a silent Telnet connection did not fail on its bounded timeout")
finally:
    silent_listener.close()
    silent_peer.join(timeout=1)
assert not silent_peer.is_alive()


for local_host in (
    "localhost",
    "LOCALHOST",
    "localhost.",
    "127.0.0.1",
    "127.255.255.254",
    "::1",
    "0:0:0:0:0:0:0:1",
    "::ffff:127.0.0.1",
):
    assert smoke_common.is_localhost_equivalent(local_host), local_host

for remote_host in (
    "",
    "remotehost",
    "example.test",
    "localhost.example.test",
    "0.0.0.0",
    "192.168.1.10",
    "203.0.113.10",
    "::",
    "::ffff:192.168.1.10",
):
    assert not smoke_common.is_localhost_equivalent(remote_host), remote_host


class FakeSession:
    def __init__(self, chunks=None):
        self.chunks = list(chunks or [])
        self.sent = []
        self.wire_sent = []
        self.closed = False

    def sendall(self, payload):
        self.wire_sent.append(payload)
        self.sent.append(payload.decode("iso-8859-1"))

    def recv(self, _size=None):
        if self.chunks:
            chunk = self.chunks.pop(0)
            return chunk if _size is None else chunk.encode("iso-8859-1")
        return "" if _size is None else b""

    def settimeout(self, _timeout):
        return None

    def send(self, payload):
        self.sent.append(payload)


    def close(self):
        self.closed = True


class CommandResponseSession(FakeSession):
    def __init__(self, responses):
        super().__init__()
        self.responses = list(responses)

    def sendall(self, payload):
        super().sendall(payload)
        response = self.responses.pop(0)
        self.chunks = list(response) if isinstance(response, list) else [response]

    def send(self, payload):
        super().send(payload)
        response = self.responses.pop(0)
        self.chunks = list(response) if isinstance(response, list) else [response]


# Exercise the newline-bearing server response through the real WebSocket
# reader. The reader strips the line ending before command-local classification.
newline_entitlement_session = CommandResponseSession([
    "ERROR ENTITLEMENT_UNAVAILABLE Gameplay entitlement is temporarily unavailable. Retry PLAY shortly.\n"
])
try:
    smoke_common.send_websocket_command_and_expect(
        newline_entitlement_session,
        [],
        "PLAY demo",
        ["OK PLAY"],
        "PLAY",
        1,
        step_results=[{"label": "LOGIN", "response": "OK LOGIN account=demo"}],
    )
except smoke_common.PlayEntitlementUnavailable as exc:
    assert str(exc) == (
        "ERROR ENTITLEMENT_UNAVAILABLE Gameplay entitlement is temporarily unavailable. Retry PLAY shortly."
    )
else:
    raise AssertionError("newline entitlement failure did not retain its typed classification")
assert newline_entitlement_session.sent == ["PLAY demo"]


class FakeTlsContext:
    def __init__(self, wrapped=None, failure=None):
        self.wrapped = wrapped or FakeSession()
        self.failure = failure
        self.check_hostname = False
        self.verify_mode = ssl.CERT_NONE
        self.wrap_calls = []

    def wrap_socket(self, raw_socket, *, server_hostname):
        self.wrap_calls.append((raw_socket, server_hostname))
        if self.failure is not None:
            raise self.failure
        return self.wrapped


raw_plaintext_socket = FakeSession()
with patch(
    "smoke_common.socket.create_connection", return_value=raw_plaintext_socket
):
    assert (
        open_telnet_socket(
            "127.0.0.1",
            2323,
            1,
            tls_enabled=False,
        )
        is raw_plaintext_socket
    )


with patch("smoke_common.socket.create_connection") as connect:
    try:
        open_telnet_socket(
            "203.0.113.10",
            2323,
            1,
            tls_enabled=False,
        )
    except ValueError as exc:
        assert str(exc) == smoke_common.PLAINTEXT_TELNET_HOST_ERROR
    else:
        raise AssertionError("plaintext Telnet accepted a non-loopback host")
connect.assert_not_called()


raw_tls_socket = FakeSession()
wrapped_tls_socket = FakeSession()
tls_context = FakeTlsContext(wrapped=wrapped_tls_socket)
with patch(
    "smoke_common.socket.create_connection", return_value=raw_tls_socket
) as connect, patch(
    "smoke_common.ssl.create_default_context", return_value=tls_context
) as create_context:
    result = open_telnet_socket(
        "203.0.113.10",
        2323,
        1,
        tls_enabled=True,
        tls_server_hostname="preview.example.test",
        tls_ca_file="ca.pem",
    )
assert result is wrapped_tls_socket
assert connect.call_count == 1
create_context.assert_called_once_with(cafile="ca.pem")
assert tls_context.wrap_calls == [(raw_tls_socket, "preview.example.test")]
assert tls_context.check_hostname is True
assert tls_context.verify_mode == ssl.CERT_REQUIRED
assert raw_tls_socket.closed is False


failed_raw_tls_socket = FakeSession()
failed_tls_context = FakeTlsContext(failure=ssl.SSLError("certificate mismatch"))
with patch(
    "smoke_common.socket.create_connection", return_value=failed_raw_tls_socket
) as connect, patch(
    "smoke_common.ssl.create_default_context", return_value=failed_tls_context
) as create_context:
    try:
        open_telnet_socket(
            "203.0.113.10",
            2323,
            1,
            tls_enabled=True,
            tls_server_hostname="preview.example.test",
        )
    except ssl.SSLError:
        pass
    else:
        raise AssertionError("TLS failure unexpectedly succeeded")
assert failed_raw_tls_socket.closed is True
assert connect.call_count == 1
create_context.assert_called_once_with()


try:
    open_telnet_socket("example.test", 2323, 1)
except TypeError as exc:
    assert "tls_enabled" in str(exc)
else:
    raise AssertionError("Telnet socket helper accepted an omitted TLS mode")

for invalid_tls_enabled in (None, "true", 0, 1, [], {}):
    try:
        open_telnet_socket(
            "example.test", 2323, 1, tls_enabled=invalid_tls_enabled
        )
    except TypeError as exc:
        assert "tls_enabled" in str(exc)
    else:
        raise AssertionError(
            f"Telnet socket helper accepted non-boolean TLS mode: {invalid_tls_enabled!r}"
        )

for invalid_options in (
    {"tls_enabled": True},
    {"tls_enabled": False, "tls_server_hostname": "example.test"},
    {"tls_enabled": False, "tls_ca_file": "ca.pem"},
):
    try:
        open_telnet_socket("example.test", 2323, 1, **invalid_options)
    except ValueError:
        pass
    else:
        raise AssertionError(f"invalid Telnet TLS options were accepted: {invalid_options}")


mixed_response_chunks = iter(
    ["OK LOGIN account=demo\nERROR INVALID_CREDENTIALS Login failed.\n"]
)
try:
    smoke_common.wait_for_incremental_response(
        lambda: next(mixed_response_chunks, ""),
        [],
        0,
        ["OK LOGIN"],
        1,
        "".join,
    )
except smoke_common.ProbeOperationalFailure as exc:
    assert "ERROR INVALID_CREDENTIALS" in str(exc)
else:
    raise AssertionError("mixed success and explicit failure response passed smoke")


trailing_response_chunks = iter(["OK LOOK room=R-1021\n"])
try:
    smoke_common.wait_for_incremental_response(
        lambda: next(trailing_response_chunks, ""),
        [],
        0,
        ["OK LOOK"],
        1,
        "".join,
        lambda: "DISCONNECT backend_unavailable Gateway bridge closed.\n",
    )
except smoke_common.ProbeOperationalFailure as exc:
    assert "DISCONNECT backend_unavailable" in str(exc)
else:
    raise AssertionError("explicit failure in trailing drain passed smoke")


expected_error_response = (
    "ERROR SLOT_INCOMPATIBLE Iron Boots cannot be worn by this body layout\n"
)
expected_error_substrings = [
    "ERROR SLOT_INCOMPATIBLE",
    "Iron Boots cannot be worn by this body layout",
]
expected_error_chunks = iter([expected_error_response])
assert smoke_common.wait_for_incremental_response(
    lambda: next(expected_error_chunks, ""),
    [],
    0,
    expected_error_substrings,
    1,
    "".join,
) == expected_error_response


for additional_failure in (
    "ERROR UPSTREAM_FAILURE Gameplay unavailable.\n",
    "DISCONNECT backend_unavailable Gateway bridge closed.\n",
):
    expected_error_with_additional_failure = iter(
        [expected_error_response + additional_failure]
    )
    try:
        smoke_common.wait_for_incremental_response(
            lambda: next(expected_error_with_additional_failure, ""),
            [],
            0,
            expected_error_substrings,
            1,
            "".join,
        )
    except smoke_common.ProbeOperationalFailure as exc:
        assert additional_failure.strip() in str(exc)
    else:
        raise AssertionError(
            f"{additional_failure.strip()} following an expected explicit error "
            "passed smoke"
        )


secret = "contract-password"
login_command = f"LOGIN demo@example.test {secret}"
login_response = (
    f"login   demo@example.test   {secret}\n"
    "OK LOGIN account=demo\n"
    f"Diagnostic credential={secret}; proof remains visible.\n"
)
login_session = FakeSession([login_response])
login_step_results = []
login_output = io.StringIO()
with contextlib.redirect_stdout(login_output):
    raw_login_response = smoke_common.send_telnet_command_and_expect(
        login_session,
        [],
        login_command,
        ["OK LOGIN"],
        "LOGIN",
        1,
        drain_timeout=0,
        step_results=login_step_results,
    )
assert secret in raw_login_response, "protocol response must remain unchanged"
assert login_session.sent == [f"{login_command}\r\n"]
assert secret not in login_output.getvalue()
assert secret not in json.dumps(login_step_results)
assert login_step_results[0]["command"] == "LOGIN demo@example.test [REDACTED]"
assert "OK LOGIN account=demo" in login_output.getvalue()
assert "Diagnostic credential=[REDACTED]; proof remains visible." in login_output.getvalue()


iac_secret = "p\u00ffss"
iac_login_command = f"LOGIN demo@example.test {iac_secret}"
iac_login_response = f"{iac_login_command}\nOK LOGIN account=demo\n"
iac_session = CommandResponseSession(["OK SAY\n", iac_login_response])
iac_step_results = []
with contextlib.redirect_stdout(io.StringIO()):
    smoke_common.send_telnet_command_and_expect(
        iac_session,
        [],
        "SAY \u00ff",
        ["OK SAY"],
        "SAY",
        1,
        drain_timeout=0,
    )
    iac_response = smoke_common.send_telnet_command_and_expect(
        iac_session,
        [],
        iac_login_command,
        ["OK LOGIN"],
        "LOGIN",
        1,
        drain_timeout=0,
        step_results=iac_step_results,
    )
assert iac_session.wire_sent == [
    b"SAY \xff\xff\r\n",
    b"LOGIN demo@example.test p\xff\xffss\r\n",
]
assert iac_secret in iac_response
assert iac_secret not in json.dumps(iac_step_results)


logon_command = f"LOGON demo@example.test {secret}"
logon_session = FakeSession([login_response])
logon_step_results = []
logon_output = io.StringIO()
with contextlib.redirect_stdout(logon_output):
    raw_logon_response = smoke_common.send_telnet_command_and_expect(
        logon_session,
        [],
        logon_command,
        ["OK LOGIN"],
        "LOGON",
        1,
        drain_timeout=0,
        step_results=logon_step_results,
    )
assert secret in raw_logon_response, "protocol response must remain unchanged"
assert secret not in logon_output.getvalue()
assert secret not in json.dumps(logon_step_results)
assert logon_step_results[0]["command"] == "LOGON demo@example.test [REDACTED]"
assert "Diagnostic credential=[REDACTED]; proof remains visible." in logon_output.getvalue()


mixed_case_secret = "MiXeD  Credential"
mixed_case_command = f"LoGiN demo@example.test {mixed_case_secret}"
mixed_case_response = (
    "lOgIn demo@example.test mIxEd credential\n"
    "OK LOGIN account=demo\n"
    "Diagnostic credential=mIXeD credential; proof remains visible.\n"
)
mixed_case_telnet_steps = []
mixed_case_telnet_output = io.StringIO()
with contextlib.redirect_stdout(mixed_case_telnet_output):
    mixed_case_telnet_raw = smoke_common.send_telnet_command_and_expect(
        FakeSession([mixed_case_response]),
        [],
        mixed_case_command,
        ["OK LOGIN"],
        "LOGIN",
        1,
        drain_timeout=0,
        step_results=mixed_case_telnet_steps,
    )
assert "mIxEd credential" in mixed_case_telnet_raw
for credential_form in (mixed_case_secret, "MiXeD Credential", "mIxEd credential"):
    assert credential_form.casefold() not in mixed_case_telnet_output.getvalue().casefold()
    assert credential_form.casefold() not in json.dumps(mixed_case_telnet_steps).casefold()
assert "Diagnostic credential=[REDACTED]; proof remains visible." in (
    mixed_case_telnet_output.getvalue()
)
assert mixed_case_telnet_steps[0]["response"].startswith(
    "lOgIn demo@example.test [REDACTED]"
)


class DeadlineBoundSession(FakeSession):
    def __init__(self, chunks=None):
        super().__init__(chunks)
        self.timeouts = []

    def settimeout(self, timeout):
        self.timeouts.append(timeout)

    def recv(self, _size=None):
        if self.chunks:
            chunk = self.chunks.pop(0)
            return chunk if _size is None else chunk.encode("iso-8859-1")
        time.sleep(self.timeouts[-1])
        raise TimeoutError


deadline_session = DeadlineBoundSession(["OK LOOK room=demo\n"])
deadline_response = smoke_common.send_telnet_command_and_expect(
    deadline_session,
    [],
    "LOOK",
    ["OK LOOK"],
    "LOOK",
    0.08,
    drain_timeout=1.0,
)
assert deadline_response == "OK LOOK room=demo\n"
assert deadline_session.timeouts
assert max(deadline_session.timeouts) <= 0.09


class BlockingSendSession(FakeSession):
    def __init__(self):
        super().__init__()
        self.timeouts = []

    def settimeout(self, timeout):
        self.timeouts.append(timeout)

    def sendall(self, payload):
        self.wire_sent.append(payload)
        time.sleep(self.timeouts[-1])
        raise TimeoutError("send blocked")


blocked_send_session = BlockingSendSession()
try:
    smoke_common.send_telnet_command_and_expect(
        blocked_send_session,
        [],
        "LOOK",
        ["OK LOOK"],
        "LOOK",
        0.08,
    )
except TimeoutError as exc:
    assert str(exc) == "send blocked"
else:
    raise AssertionError("blocked Telnet send unexpectedly completed")
assert blocked_send_session.timeouts
assert max(blocked_send_session.timeouts) <= 0.09


blocked_receive_session = DeadlineBoundSession()
try:
    smoke_common.send_telnet_command_and_expect(
        blocked_receive_session,
        [],
        "LOOK",
        ["OK LOOK"],
        "LOOK",
        0.08,
    )
except smoke_common.ProbeOperationalFailure:
    pass
else:
    raise AssertionError("blocked Telnet receive unexpectedly completed")
assert blocked_receive_session.timeouts
assert max(blocked_receive_session.timeouts) <= 0.09


class TimedWebSocket(FakeSession):
    def __init__(self, chunks=None, *, block_send=False):
        super().__init__(chunks)
        self.timeouts = []
        self.block_send = block_send

    def settimeout(self, timeout):
        self.timeouts.append(timeout)

    def send(self, payload):
        self.sent.append(payload)
        if self.block_send:
            time.sleep(self.timeouts[-1])
            raise TimeoutError("send blocked")

    def recv(self, _size=None):
        if self.chunks:
            return self.chunks.pop(0)
        time.sleep(self.timeouts[-1])
        raise TimeoutError("receive blocked")


blocked_websocket_send = TimedWebSocket(block_send=True)
try:
    smoke_common.send_websocket_command_and_expect(
        blocked_websocket_send,
        [],
        "LOOK",
        ["OK LOOK"],
        "LOOK",
        0.08,
    )
except TimeoutError as exc:
    assert str(exc) == "send blocked"
else:
    raise AssertionError("blocked WebSocket send unexpectedly completed")
assert blocked_websocket_send.timeouts
assert max(blocked_websocket_send.timeouts) <= 0.09


blocked_websocket_receive = TimedWebSocket()
try:
    smoke_common.send_websocket_command_and_expect(
        blocked_websocket_receive,
        [],
        "LOOK",
        ["OK LOOK"],
        "LOOK",
        0.08,
    )
except smoke_common.ProbeOperationalFailure:
    pass
else:
    raise AssertionError("blocked WebSocket receive unexpectedly completed")
assert blocked_websocket_receive.timeouts
assert max(blocked_websocket_receive.timeouts) <= 0.09


blocked_websocket_drain = TimedWebSocket(["OK LOOK room=demo"])
drained_response = smoke_common.send_websocket_command_and_expect(
    blocked_websocket_drain,
    [],
    "LOOK",
    ["OK LOOK"],
    "LOOK",
    0.08,
)
assert drained_response == "OK LOOK room=demo"
assert blocked_websocket_drain.timeouts
assert max(blocked_websocket_drain.timeouts) <= 0.09


for invalid_command in (
    "LOOK\nNORTH",
    "LOGIN demo@example.test secret-with-newline\nINJECT",
    "LOOK \u2603",
):
    invalid_session = FakeSession(["OK SHOULD NOT ARRIVE\n"])
    try:
        smoke_common.send_telnet_command_and_expect(
            invalid_session,
            [],
            invalid_command,
            ["OK SHOULD NOT ARRIVE"],
            "INVALID",
            1,
        )
    except ValueError as exc:
        assert str(exc) == smoke_common.INVALID_COMMAND_LINE_ERROR
    else:
        raise AssertionError(f"embedded line break was accepted: {invalid_command!r}")
    assert invalid_session.sent == []


trailing_newline_session = FakeSession(["OK LOOK room=demo\n"])
smoke_common.send_telnet_command_and_expect(
    trailing_newline_session,
    [],
    "LOOK\n",
    ["OK LOOK"],
    "LOOK",
    1,
    drain_timeout=0,
)
assert trailing_newline_session.sent == ["LOOK\r\n"]


websocket_login_session = FakeSession([login_response])
websocket_login_step_results = []
websocket_login_output = io.StringIO()
with contextlib.redirect_stdout(websocket_login_output):
    raw_websocket_login_response = smoke_common.send_websocket_command_and_expect(
        websocket_login_session,
        [],
        login_command,
        ["OK LOGIN"],
        "LOGIN",
        1,
        step_results=websocket_login_step_results,
    )
assert secret in raw_websocket_login_response, "protocol response must remain unchanged"
assert websocket_login_session.sent == [login_command]
assert secret not in websocket_login_output.getvalue()
assert secret not in json.dumps(websocket_login_step_results)
assert (
    websocket_login_step_results[0]["command"]
    == "LOGIN demo@example.test [REDACTED]"
)
assert "OK LOGIN account=demo" in websocket_login_output.getvalue()


mixed_case_websocket_steps = []
mixed_case_websocket_output = io.StringIO()
with contextlib.redirect_stdout(mixed_case_websocket_output):
    mixed_case_websocket_raw = smoke_common.send_websocket_command_and_expect(
        FakeSession([mixed_case_response]),
        [],
        mixed_case_command,
        ["OK LOGIN"],
        "LOGIN",
        1,
        step_results=mixed_case_websocket_steps,
    )
assert "mIxEd credential" in mixed_case_websocket_raw
for credential_form in (mixed_case_secret, "MiXeD Credential", "mIxEd credential"):
    assert (
        credential_form.casefold()
        not in mixed_case_websocket_output.getvalue().casefold()
    )
    assert (
        credential_form.casefold()
        not in json.dumps(mixed_case_websocket_steps).casefold()
    )
assert "Diagnostic credential=[REDACTED]; proof remains visible." in (
    mixed_case_websocket_output.getvalue()
)
assert mixed_case_websocket_steps[0]["response"].startswith(
    "lOgIn demo@example.test [REDACTED]"
)


failing_login_chunks = iter(
    [f"OK LOGIN account=demo\nERROR AUTH_FAILURE credential={secret}\n"]
)
try:
    smoke_common.wait_for_incremental_response(
        lambda: next(failing_login_chunks, ""),
        [],
        0,
        ["OK LOGIN"],
        1,
        "".join,
        sanitize_response=lambda response: smoke_common.redact_login_credential(
            response, login_command
        ),
    )
except smoke_common.ProbeOperationalFailure as exc:
    assert secret not in str(exc)
    assert "ERROR AUTH_FAILURE credential=[REDACTED]" in str(exc)
else:
    raise AssertionError("credential-bearing mixed failure unexpectedly passed")


mixed_failure_secret = "FaIlUrE  Token"
mixed_failure_response = (
    "OK LOGIN account=demo\n"
    "ERROR AUTH_FAILURE credential=fAiLuRe token\n"
)
for transport in ("telnet", "websocket"):
    try:
        if transport == "telnet":
            smoke_common.send_telnet_command_and_expect(
                FakeSession([mixed_failure_response]),
                [],
                f"LOGIN demo@example.test {mixed_failure_secret}",
                ["OK LOGIN"],
                "LOGIN",
                1,
                drain_timeout=0,
            )
        else:
            smoke_common.send_websocket_command_and_expect(
                FakeSession([mixed_failure_response]),
                [],
                f"LOGIN demo@example.test {mixed_failure_secret}",
                ["OK LOGIN"],
                "LOGIN",
                1,
            )
    except smoke_common.ProbeOperationalFailure as exc:
        diagnostic = str(exc)
        assert mixed_failure_secret.casefold() not in diagnostic.casefold()
        assert "fAiLuRe token".casefold() not in diagnostic.casefold()
        assert "ERROR AUTH_FAILURE credential=[REDACTED]" in diagnostic
    else:
        raise AssertionError(
            f"{transport} mixed-case credential failure unexpectedly passed"
        )


opened = []


def open_telnet():
    session = FakeSession(["OK WORLDS\n"])
    opened.append(session)
    return session


telnet_responses = run_telnet_smoke_session(
    "example.test",
    2323,
    [("WORLDS", ["OK WORLDS"], "WORLDS")],
    1,
    open_session=open_telnet,
    tls_enabled=False,
)
assert telnet_responses == ["OK WORLDS\n"]
assert opened[0].sent == ["WORLDS\r\n"]
assert opened[0].closed is True


# Positive discovery waits on the same transport and reuses the first WORLDS
# response once the configured slug is present.
discovery_session = CommandResponseSession(
    [
        "OK WORLDS\n",
        "OK WORLDS\nBuilder Sandbox (sandbox)\nDemo World (demo)\n",
        "OK LOGIN\n",
        "OK PLAY Entered world: demo\n",
        "OK LOOK\n",
    ]
)
discovery_results = []
discovery_responses = run_telnet_smoke_session(
    "example.test",
    2323,
    [
        ("WORLDS", ["OK WORLDS"], "WORLDS"),
        ("LOGIN demo swordfish", ["OK LOGIN"], "LOGIN"),
        ("PLAY demo", ["OK PLAY"], "PLAY"),
        ("LOOK", ["OK LOOK"], "LOOK"),
    ],
    1,
    open_session=lambda: discovery_session,
    step_results=discovery_results,
    tls_enabled=False,
    discovery_selector="demo",
)
assert discovery_session.sent == [
    "WORLDS\r\n",
    "WORLDS\r\n",
    "LOGIN demo swordfish\r\n",
    "PLAY demo\r\n",
    "LOOK\r\n",
]
assert discovery_responses == [
    "OK WORLDS\n",
    "OK WORLDS\nBuilder Sandbox (sandbox)\nDemo World (demo)\n",
    "OK LOGIN\n",
    "OK PLAY Entered world: demo\n",
    "OK LOOK\n",
]
assert [result["label"] for result in discovery_results] == [
    "WORLDS",
    "WORLDS",
    "LOGIN",
    "PLAY",
    "LOOK",
]


# Discovery matches exact displayed slugs; a numeric selector is a numeric
# slug, never the position of a row in the list.
assert smoke_common.worlds_response_contains_selector(
    "OK WORLDS\nDemo World (demo)\nNumeric World (123)\n", "123"
)
assert smoke_common.worlds_response_contains_selector(
    "OK WORLDS\nDemo World (demo)\nFirst World (1)\n", "1"
)
assert not smoke_common.worlds_response_contains_selector(
    "OK WORLDS\nDemo World (demo)\nNumeric World (123)\n", "2"
)
assert not smoke_common.worlds_response_contains_selector(
    "OK WORLDS\nDemonstration World (demonstration)\n", "demo"
)
assert not smoke_common.worlds_response_contains_selector(
    "OK WORLDS\nDemo World (demo-tools)\n", "demo"
)
assert smoke_common.worlds_response_contains_selector(
    "OK WORLDS\n1) Ranked World (ranked)\n", "ranked"
)
assert not smoke_common.worlds_response_contains_selector(
    "OK WORLDS\nWelcome to the demo world\n", "demo"
)


for transient_error in (
    "ERROR UPSTREAM_FAILURE WORLDS is temporarily unavailable.\n",
    "ERROR UPSTREAM_UNAVAILABLE WORLDS is temporarily unavailable.\n",
):
    transient_discovery_sessions = []

    def open_after_transient_discovery():
        session = CommandResponseSession(
            [
                transient_error,
                "OK WORLDS\nDemo World (demo)\n",
                "OK LOGIN\n",
                "OK PLAY Entered world: demo\n",
            ]
        )
        transient_discovery_sessions.append(session)
        return session

    with patch("smoke_common.time.sleep") as discovery_sleep:
        run_telnet_smoke_session(
            "example.test",
            2323,
            [
                ("WORLDS", ["OK WORLDS"], "WORLDS"),
                ("LOGIN demo swordfish", ["OK LOGIN"], "LOGIN"),
                ("PLAY demo", ["OK PLAY"], "PLAY"),
            ],
            1,
            open_session=open_after_transient_discovery,
            retry_window_seconds=1,
            retry_interval_seconds=0,
            tls_enabled=False,
            discovery_selector="demo",
        )
    assert len(transient_discovery_sessions) == 1
    assert transient_discovery_sessions[0].sent == [
        "WORLDS\r\n",
        "WORLDS\r\n",
        "LOGIN demo swordfish\r\n",
        "PLAY demo\r\n",
    ]
    discovery_sleep.assert_called_once_with(0.5)


discovery_clock = [0.0]
discovery_poll_calls = []
discovery_poll_sleeps = []


def discovery_clock_time():
    return discovery_clock[0]


def advance_discovery_clock(duration):
    discovery_poll_sleeps.append(duration)
    discovery_clock[0] += duration


def fail_discovery_transiently(*_args):
    discovery_poll_calls.append(True)
    raise smoke_common.TransientUpstreamSmokeFailure("temporary WORLDS failure")


with patch("smoke_common.time.time", side_effect=discovery_clock_time), patch(
    "smoke_common.time.sleep", side_effect=advance_discovery_clock
):
    try:
        smoke_common.wait_for_world_discovery(
            "demo", ["OK WORLDS"], 0.2, fail_discovery_transiently
        )
    except smoke_common.ProbeOperationalFailure as exc:
        assert "discovery deadline" in str(exc)
    else:
        raise AssertionError("transient discovery failures exceeded their deadline")
assert len(discovery_poll_calls) == 1
assert discovery_poll_sleeps == [0.2]


nontransient_discovery_session = CommandResponseSession(
    ["ERROR AUTH_FAILURE WORLDS is not available to this account.\n"]
)
try:
    run_telnet_smoke_session(
        "example.test",
        2323,
        [
            ("WORLDS", ["OK WORLDS"], "WORLDS"),
            ("LOGIN demo swordfish", ["OK LOGIN"], "LOGIN"),
        ],
        1,
        open_session=lambda: nontransient_discovery_session,
        retry_window_seconds=1,
        retry_interval_seconds=0,
        tls_enabled=False,
        discovery_selector="demo",
    )
except smoke_common.ProbeOperationalFailure as exc:
    assert "ERROR AUTH_FAILURE" in str(exc)
else:
    raise AssertionError("non-transient WORLDS failure unexpectedly retried or passed")
assert nontransient_discovery_session.sent == ["WORLDS\r\n"]


login_failure_attempts = []


def open_after_discovery_login_failure():
    session = CommandResponseSession(
        [
            "OK WORLDS\nDemo World (demo)\n",
            "ERROR UPSTREAM_FAILURE Login is temporarily unavailable.\n",
        ]
    )
    login_failure_attempts.append(session)
    return session


try:
    run_telnet_smoke_session(
        "example.test",
        2323,
        [
            ("WORLDS", ["OK WORLDS"], "WORLDS"),
            ("LOGIN demo swordfish", ["OK LOGIN"], "LOGIN"),
            ("PLAY demo", ["OK PLAY"], "PLAY"),
        ],
        1,
        open_session=open_after_discovery_login_failure,
        retry_window_seconds=1,
        retry_interval_seconds=0,
        tls_enabled=False,
        discovery_selector="demo",
    )
except smoke_common.ProbeOperationalFailure as exc:
    assert "ERROR UPSTREAM_FAILURE" in str(exc)
else:
    raise AssertionError("discovery-enabled LOGIN upstream failure unexpectedly passed")
assert len(login_failure_attempts) == 1
assert login_failure_attempts[0].sent == ["WORLDS\r\n", "LOGIN demo swordfish\r\n"]


fragmented_discovery_session = CommandResponseSession(
    [
        ["OK WORLDS\n", "Demo World (demo)\n"],
        "OK LOGIN\n",
        "OK PLAY Entered world: demo\n",
        "OK LOOK\n",
    ]
)
run_websocket_smoke_session(
    open_session=lambda: fragmented_discovery_session,
    steps=[
        ("WORLDS", ["OK WORLDS"], "WORLDS"),
        ("LOGIN demo swordfish", ["OK LOGIN"], "LOGIN"),
        ("PLAY demo", ["OK PLAY"], "PLAY"),
        ("LOOK", ["OK LOOK"], "LOOK"),
    ],
    timeout_seconds=1,
    discovery_selector="demo",
)
assert fragmented_discovery_session.sent == [
    "WORLDS",
    "LOGIN demo swordfish",
    "PLAY demo",
    "LOOK",
]


# Telnet bytes may split inside a rendered row; WebSocket recv above returns
# complete logical messages and only splits the header from the complete row.
fragmented_telnet_session = CommandResponseSession(
    [
        ["OK WORLDS\nDemo", " World (de", "mo)\n"],
        "OK LOGIN\n",
        "OK PLAY Entered world: demo\n",
    ]
)
run_telnet_smoke_session(
    "example.test",
    2323,
    [
        ("WORLDS", ["OK WORLDS"], "WORLDS"),
        ("LOGIN demo swordfish", ["OK LOGIN"], "LOGIN"),
        ("PLAY demo", ["OK PLAY"], "PLAY"),
    ],
    1,
    open_session=lambda: fragmented_telnet_session,
    tls_enabled=False,
    discovery_selector="demo",
)
assert fragmented_telnet_session.sent == [
    "WORLDS\r\n", "LOGIN demo swordfish\r\n", "PLAY demo\r\n"
]


class RepeatingWorldResponseSession(FakeSession):
    def __init__(self, menu):
        super().__init__()
        self.menu = menu

    def sendall(self, payload):
        super().sendall(payload)
        self.chunks = [self.menu]


for selector, menu, expected_error in (
    ("Builder", "OK WORLDS\nBuilder Sandbox (sandbox)\n", "was not listed"),
    (
        "demo",
        "OK WORLDS\nDemo World (demo)\nOther Demo (demo)\n",
        "appears ambiguously",
    ),
):
    missing_world_session = RepeatingWorldResponseSession(menu)
    # Selector diagnostics are tested inside a deterministic budget; runner load must not
    # turn the ambiguity case into an unrelated response-deadline failure.
    selector_fixture_clock = [0.0]

    def advance_selector_fixture_clock(seconds):
        selector_fixture_clock[0] += seconds

    with patch("smoke_common.time.time", side_effect=lambda: selector_fixture_clock[0]), patch(
        "smoke_common.time.sleep", side_effect=advance_selector_fixture_clock
    ):
        try:
            run_telnet_smoke_session(
                "example.test",
                2323,
                [
                    ("WORLDS", ["OK WORLDS"], "WORLDS"),
                    ("LOGIN demo swordfish", ["OK LOGIN"], "LOGIN"),
                    ("PLAY demo", ["OK PLAY"], "PLAY"),
                    ("LOOK", ["OK LOOK"], "LOOK"),
                ],
                1,
                open_session=lambda: missing_world_session,
                tls_enabled=False,
                discovery_selector=selector,
            )
        except smoke_common.ProbeOperationalFailure as exc:
            assert expected_error in str(exc), str(exc)
        else:
            raise AssertionError(f"unavailable or ambiguous world {selector!r} was accepted")
    assert missing_world_session.sent
    assert all(command == "WORLDS\r\n" for command in missing_world_session.sent)


# Transport helper proof only: command sequencing is not live Game Session proof.
command_plan_session = CommandResponseSession(
    ["OK LOGIN\n", "OK MOVE NORTH\n", "OK SAY hello\n"]
)
command_plan_results = []
command_plan_responses = run_telnet_smoke_session(
    "example.test",
    2323,
    [
        ("LOGIN demo swordfish", ["OK LOGIN"], "LOGIN"),
        ("NORTH", ["OK MOVE NORTH"], "NORTH"),
        ("SAY hello", ["OK SAY hello"], "SAY"),
    ],
    1,
    open_session=lambda: command_plan_session,
    step_results=command_plan_results,
    tls_enabled=False,
)
assert command_plan_session.sent == [
    "LOGIN demo swordfish\r\n",
    "NORTH\r\n",
    "SAY hello\r\n",
]
assert command_plan_responses == [
    "OK LOGIN\n",
    "OK MOVE NORTH\n",
    "OK SAY hello\n",
]
assert [result["label"] for result in command_plan_results] == [
    "LOGIN",
    "NORTH",
    "SAY",
]
assert [result["response"] for result in command_plan_results] == [
    "OK LOGIN",
    "OK MOVE NORTH",
    "OK SAY hello",
]
assert command_plan_session.closed is True
class SessionFakeTlsContext:
    def __init__(self, wrapped_session):
        self.wrapped_session = wrapped_session
        self.server_hostname = None

    def wrap_socket(self, raw_socket, server_hostname):
        assert raw_socket is session_raw_tls_socket
        self.server_hostname = server_hostname
        return self.wrapped_session


session_raw_tls_socket = FakeSession()
session_wrapped_tls_socket = FakeSession(["OK WORLDS\n"])
session_tls_context = SessionFakeTlsContext(session_wrapped_tls_socket)
with patch(
    "smoke_common.socket.create_connection", return_value=session_raw_tls_socket
) as create_connection, patch(
    "smoke_common.ssl.create_default_context", return_value=session_tls_context
) as create_default_context:
    tls_responses = run_telnet_smoke_session(
        "preview.example.test",
        32042,
        [("WORLDS", ["OK WORLDS"], "WORLDS")],
        1,
        tls_enabled=True,
        tls_ca_file="/etc/ssl/certs/preview-ca.pem",
        tls_server_hostname="preview.example.test",
    )
assert tls_responses == ["OK WORLDS\n"]
create_connection.assert_called_once_with(
    ("preview.example.test", 32042), timeout=1
)
create_default_context.assert_called_once_with(
    cafile="/etc/ssl/certs/preview-ca.pem"
)
assert session_tls_context.server_hostname == "preview.example.test"
assert session_wrapped_tls_socket.sent == ["WORLDS\r\n"]
assert session_wrapped_tls_socket.closed is True
assert session_raw_tls_socket.closed is False


plaintext_socket = FakeSession(["OK WORLDS\n"])
with patch(
    "smoke_common.socket.create_connection", return_value=plaintext_socket
) as create_plaintext_connection, patch(
    "smoke_common.ssl.create_default_context"
) as create_plaintext_context:
    assert open_telnet_socket(
        "127.0.0.1", 2323, 1, tls_enabled=False
    ) is plaintext_socket
create_plaintext_connection.assert_called_once_with(("127.0.0.1", 2323), timeout=1)
create_plaintext_context.assert_not_called()


def generate_tls_certificates(certificate_dir):
    ca_key = certificate_dir / "ca-key.pem"
    ca_certificate = certificate_dir / "ca-cert.pem"
    server_key = certificate_dir / "server-key.pem"
    server_csr = certificate_dir / "server.csr.pem"
    server_certificate = certificate_dir / "server-cert.pem"
    server_extensions = certificate_dir / "server-extensions.cnf"

    subprocess.run(
        ["openssl", "genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048", "-out", str(ca_key)],
        check=True,
        capture_output=True,
        text=True,
    )
    subprocess.run(
        [
            "openssl",
            "req",
            "-x509",
            "-new",
            "-key",
            str(ca_key),
            "-sha256",
            "-days",
            "1",
            "-out",
            str(ca_certificate),
            "-subj",
            "/CN=FireMUD smoke test CA",
            "-addext",
            "basicConstraints=critical,CA:TRUE,pathlen:1",
            "-addext",
            "keyUsage=critical,keyCertSign,cRLSign",
        ],
        check=True,
        capture_output=True,
        text=True,
    )
    subprocess.run(
        ["openssl", "genpkey", "-algorithm", "RSA", "-pkeyopt", "rsa_keygen_bits:2048", "-out", str(server_key)],
        check=True,
        capture_output=True,
        text=True,
    )
    subprocess.run(
        [
            "openssl",
            "req",
            "-new",
            "-key",
            str(server_key),
            "-out",
            str(server_csr),
            "-subj",
            "/CN=localhost",
        ],
        check=True,
        capture_output=True,
        text=True,
    )
    server_extensions.write_text(
        "basicConstraints=critical,CA:FALSE\n"
        "keyUsage=critical,digitalSignature,keyEncipherment\n"
        "extendedKeyUsage=serverAuth\n"
        "subjectAltName=DNS:localhost,IP:127.0.0.1\n"
    )
    subprocess.run(
        [
            "openssl",
            "x509",
            "-req",
            "-in",
            str(server_csr),
            "-CA",
            str(ca_certificate),
            "-CAkey",
            str(ca_key),
            "-CAcreateserial",
            "-out",
            str(server_certificate),
            "-days",
            "1",
            "-sha256",
            "-extfile",
            str(server_extensions),
        ],
        check=True,
        capture_output=True,
        text=True,
    )
    return ca_certificate, server_certificate, server_key


with tempfile.TemporaryDirectory(prefix="firemud-smoke-tls-") as certificate_directory:
    ca_certificate, server_certificate, server_key = generate_tls_certificates(
        Path(certificate_directory)
    )
    server_context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    server_context.load_cert_chain(
        certfile=str(server_certificate),
        keyfile=str(server_key),
    )
    server_socket = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server_socket.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server_socket.bind(("127.0.0.1", 0))
    server_socket.listen(1)
    server_socket.settimeout(5)
    server_port = server_socket.getsockname()[1]
    server_commands = []
    server_errors = []


    def serve_tls_telnet():
        try:
            raw_connection, _address = server_socket.accept()
            with raw_connection:
                with server_context.wrap_socket(
                    raw_connection,
                    server_side=True,
                ) as tls_connection:
                    command = tls_connection.recv(4096)
                    server_commands.append(command)
                    tls_connection.sendall(b"OK WORLDS\n")
        except Exception as exc:
            server_errors.append(exc)


    server_thread = threading.Thread(target=serve_tls_telnet, daemon=True)
    server_thread.start()
    try:
        local_tls_responses = run_telnet_smoke_session(
            "127.0.0.1",
            server_port,
            [("WORLDS", ["OK WORLDS"], "WORLDS")],
            5,
            tls_enabled=True,
            tls_ca_file=str(ca_certificate),
            tls_server_hostname="localhost",
        )
    finally:
        server_socket.close()
        server_thread.join(timeout=5)
    assert not server_thread.is_alive(), "local TLS server thread did not finish"
    assert not server_errors, f"local TLS server failed: {server_errors!r}"
    assert server_commands == [b"WORLDS\r\n"]
    assert local_tls_responses == ["OK WORLDS\n"]


opened_ws = []


def open_ws():
    session = FakeSession(["OK LOGIN"])
    opened_ws.append(session)
    return session


ws_responses = run_websocket_smoke_session(
    open_ws,
    [("LOGIN demo swordfish", ["OK LOGIN"], "LOGIN")],
    1,
    session_label="contract websocket",
)
assert ws_responses == ["OK LOGIN"]
assert opened_ws[0].sent == ["LOGIN demo swordfish"]
assert opened_ws[0].closed is True


attempts = {"count": 0}


def open_after_retry():
    attempts["count"] += 1
    if attempts["count"] == 1:
        raise OSError("temporary failure")
    return FakeSession()


result = run_transport_session(
    open_after_retry,
    lambda session: session,
    "retrying session",
    retry_window_seconds=1,
    retry_interval_seconds=0,
)
assert isinstance(result, FakeSession)
assert attempts["count"] == 2


for transient_failure in (True, False):
    deadline_attempts = {"count": 0}

    def open_until_deadline():
        deadline_attempts["count"] += 1
        if transient_failure:
            return FakeSession()
        raise OSError("temporary failure")

    def fail_until_deadline(_session):
        raise smoke_common.TransientUpstreamSmokeFailure("temporary upstream failure")

    with patch("smoke_common.time.time", side_effect=[0, 0, 1]), patch(
        "smoke_common.time.sleep"
    ) as sleep:
        try:
            run_transport_session(
                open_until_deadline,
                fail_until_deadline,
                "deadline-bound session",
                retry_window_seconds=1,
                retry_interval_seconds=2,
            )
            raise AssertionError("deadline-bound retry unexpectedly opened another session")
        except (smoke_common.TransientUpstreamSmokeFailure, RuntimeError):
            pass
    sleep.assert_called_once_with(1)
    assert deadline_attempts["count"] == 1


upstream_attempts = []


def open_after_transient_upstream_failure():
    responses = (
        ["ERROR UNAVAILABLE Login is temporarily unavailable."]
        if not upstream_attempts
        else ["OK LOGIN"]
    )
    session = FakeSession(responses)
    upstream_attempts.append(session)
    return session


upstream_responses = run_telnet_smoke_session(
    "example.test",
    2323,
    [("LOGIN demo swordfish", ["OK LOGIN"], "LOGIN")],
    1,
    open_session=open_after_transient_upstream_failure,
    retry_window_seconds=1,
    retry_interval_seconds=0,
    tls_enabled=False,
)
assert upstream_responses == ["OK LOGIN"]
assert len(upstream_attempts) == 2
assert all(session.closed for session in upstream_attempts)


for transport in ("telnet", "websocket"):
    later_failure_attempts = []

    def open_later_failure():
        session = CommandResponseSession(
            ["OK LOGIN", "ERROR UPSTREAM_FAILURE Gameplay unavailable."]
        )
        later_failure_attempts.append(session)
        return session

    try:
        steps = [
            ("LOGIN demo swordfish", ["OK LOGIN"], "LOGIN"),
            ("LOOK", ["A room"], "LOOK"),
        ]
        if transport == "telnet":
            run_telnet_smoke_session(
                "example.test",
                2323,
                steps,
                1,
                open_session=open_later_failure,
                retry_window_seconds=1,
                retry_interval_seconds=0,
                tls_enabled=False,
            )
        else:
            run_websocket_smoke_session(
                open_later_failure,
                steps,
                1,
                retry_window_seconds=1,
                retry_interval_seconds=0,
            )
        raise AssertionError(f"{transport} later-step failure unexpectedly retried")
    except RuntimeError as exc:
        assert not isinstance(exc, smoke_common.TransientUpstreamSmokeFailure)
        assert "ERROR UPSTREAM_FAILURE" in str(exc)
    assert len(later_failure_attempts) == 1
    assert later_failure_attempts[0].closed is True


post_command_failure_attempts = []


def open_after_command_failure():
    session = FakeSession()
    post_command_failure_attempts.append(session)
    return session


def fail_after_login_was_sent(session):
    session.sent.append("LOGIN demo swordfish")
    raise OSError("connection lost after LOGIN")


try:
    run_transport_session(
        open_after_command_failure,
        fail_after_login_was_sent,
        "post-command failure session",
        retry_window_seconds=1,
        retry_interval_seconds=0,
    )
except smoke_common.ProbeOperationalFailure as exc:
    assert "Failed during post-command failure session" in str(exc)
else:
    raise AssertionError("post-command OSError unexpectedly retried")
assert len(post_command_failure_attempts) == 1
assert post_command_failure_attempts[0].closed is True


class CloseFailureSession(FakeSession):
    def close(self):
        self.closed = True
        raise OSError("close failed")


close_failure_attempts = []


def open_close_failure_session():
    session = CloseFailureSession()
    close_failure_attempts.append(session)
    return session


try:
    run_transport_session(
        open_close_failure_session,
        lambda _session: "completed",
        "close failure session",
        retry_window_seconds=1,
        retry_interval_seconds=0,
    )
except smoke_common.ProbeOperationalFailure as exc:
    assert "Failed to close close failure session" in str(exc)
else:
    raise AssertionError("close OSError unexpectedly retried")
assert len(close_failure_attempts) == 1
assert close_failure_attempts[0].closed is True


def test_known_play_exception_precedes_retriable_exceptions():
    for retriable in (OSError, smoke_common.ProbeOperationalFailure, RuntimeError):
        for close_fails in (False, True):
            opened = []
            failure = smoke_common.PlayEntitlementUnavailable("ERROR ENTITLEMENT_UNAVAILABLE")

            class KnownPlaySession:
                closed = False

                def close(self):
                    self.closed = True
                    if close_fails:
                        raise OSError("close failed")

            def open_session():
                session = KnownPlaySession()
                opened.append(session)
                return session

            def execute_session(_session):
                raise failure

            try:
                run_transport_session(
                    open_session,
                    execute_session,
                    "known PLAY session",
                    retry_window_seconds=1,
                    retry_interval_seconds=0,
                    retriable_exceptions=(retriable,),
                )
            except smoke_common.ProbeOperationalFailure as exc:
                if close_fails:
                    assert type(exc) is smoke_common.ProbeOperationalFailure
                    assert "Failed to close known PLAY session after known PLAY refusal" in str(exc)
                    assert isinstance(exc.__cause__, OSError)
                    assert str(exc.__cause__) == "close failed"
                else:
                    assert exc is failure
            else:
                raise AssertionError("Known PLAY refusal was concealed")
            assert len(opened) == 1
            assert opened[0].closed is True


test_known_play_exception_precedes_retriable_exceptions()


known_play_failure = smoke_common.PlayEntitlementUnavailable("ERROR ENTITLEMENT_UNAVAILABLE")


def raise_known_play_failure(_session):
    raise known_play_failure


try:
    run_transport_session(
        open_close_failure_session,
        raise_known_play_failure,
        "known PLAY close failure session",
    )
except smoke_common.ProbeOperationalFailure as exc:
    assert type(exc) is smoke_common.ProbeOperationalFailure
    assert "Failed to close known PLAY close failure session" in str(exc)
    assert isinstance(exc.__cause__, OSError)
    assert str(exc.__cause__) == "close failed"
else:
    raise AssertionError("A failed transport close must not qualify the PLAY exception")


class FakeHttpResponse:
    def __init__(self, body):
        self.body = body
        self.headers = {}

    def __enter__(self):
        return self

    def __exit__(self, *_args):
        return False

    def read(self):
        return self.body


for body in (b"\xff", b"{ malformed"):
    with patch(
        "smoke_common.urllib.request.urlopen", return_value=FakeHttpResponse(body)
    ):
        try:
            smoke_common.http_request_json_with_headers("http://example.test", 1)
        except smoke_common.ProbeOperationalFailure as exc:
            assert "returned invalid JSON" in str(exc)
        else:
            raise AssertionError("invalid upstream HTTP JSON was not classified")


def unrelated_http_failure(*_args, **_kwargs):
    raise ValueError("unexpected HTTP client programming failure")


with patch(
    "smoke_common.urllib.request.urlopen", side_effect=unrelated_http_failure
):
    try:
        smoke_common.http_request_json_with_headers("http://example.test", 1)
    except ValueError as exc:
        assert str(exc) == "unexpected HTTP client programming failure"
    else:
        raise AssertionError("unrelated HTTP exception was incorrectly classified")


telnet_steps = smoke_common.authenticated_telnet_login_steps(
    "demo@example.com", "swordfish", "demo", "OK LOGIN"
)
assert [step[2] for step in telnet_steps] == ["LOGIN", "PLAY"]
assert telnet_steps[1][:2] == ("PLAY demo", ["ERROR ADMISSION_UNAVAILABLE"])
# A complete WebSocket message need not carry the Telnet line terminator.
message = "ERROR ADMISSION_UNAVAILABLE"
assert smoke_common.wait_for_incremental_response(
    lambda: message, [], 0, telnet_steps[1][1], 1, "\n".join,
    chunks_are_messages=True,
) == message
for ending in ("\r\n", " Canonical admission held\r\n"):
    chunks = iter(("ERROR ADMISSION_UNAVAILABLE", ending))
    assert smoke_common.wait_for_incremental_response(
        lambda: next(chunks, None),
        [], 0, telnet_steps[1][1], 1, "".join,
    ) == "ERROR ADMISSION_UNAVAILABLE" + ending
for initial, drained in (
    ("OK PLAY\r\nERROR ADMISSION_UNAVAILABLE\r\n", ""),
    ("ERROR ADMISSION_UNAVAILABLE\r\nOK PLAY Already admitted\r\n", ""),
    ("ERROR ADMISSION_UNAVAILABLE\r\n", "OK PLAY Already admitted\r\n"),
):
    chunks = iter((initial,))
    try:
        smoke_common.wait_for_incremental_response(
            lambda: next(chunks, None),
            [], 0, telnet_steps[1][1], 1, "".join,
            drain_remaining=lambda: drained,
        )
    except smoke_common.ExplicitProtocolFailure as exc:
        assert "OK PLAY" in exc.response
    else:
        raise AssertionError("Mixed successful PLAY and denial incorrectly passed the proof")

smoke_common.require_unopened_worlds_response(["OK WORLDS\r\n"])
for unexpected in ([], ["OK WORLDS\nDemo World (demo)"], ["OK WORLDS", "OK LOGIN"]):
    try:
        smoke_common.require_unopened_worlds_response(unexpected)
    except smoke_common.ProbeOperationalFailure:
        pass
    else:
        raise AssertionError(f"Expected the first-OPEN guard to reject {unexpected!r}")

held_steps = smoke_common.held_login_steps("demo@example.com", "swordfish", "demo")
held_worlds = "OK WORLDS\nDemo World (demo)"
held_login = "OK LOGIN account=demo"
held_play = "ERROR ENTITLEMENT_UNAVAILABLE"
for reply in (
    held_play,
    held_play + " Gameplay entitlement is temporarily unavailable. Retry PLAY shortly.\r\n",
):
    session = CommandResponseSession([held_worlds, held_login, reply])
    with contextlib.redirect_stdout(io.StringIO()):
        smoke_common.run_websocket_smoke_session(
            lambda: session, held_steps, 1, step_results=[], discovery_selector="demo"
        )
    assert session.sent == ["WORLDS", "LOGIN demo@example.com swordfish", "PLAY demo"]
    assert session.closed

for responses, expected_commands in (
    ([held_worlds, "ERROR LOGIN_FAILED", held_play], ["WORLDS", "LOGIN"]),
    ([held_worlds, "OK LOGIN_PENDING", held_play], ["WORLDS", "LOGIN"]),
    ([held_worlds, "INFO Waiting for OK LOGIN", held_play], ["WORLDS", "LOGIN"]),
    ([held_worlds, held_login, "ERROR ADMISSION_UNAVAILABLE"], ["WORLDS", "LOGIN", "PLAY"]),
    ([held_worlds, held_login, held_play + "_OTHER"], ["WORLDS", "LOGIN", "PLAY"]),
    ([held_worlds, held_login, held_play + " unexpected detail"], ["WORLDS", "LOGIN", "PLAY"]),
    ([held_worlds, held_login, [held_play, "OK PLAY"]], ["WORLDS", "LOGIN", "PLAY"]),
    ([held_worlds, held_login, "OK PLAY"], ["WORLDS", "LOGIN", "PLAY"]),
):
    session = CommandResponseSession(responses)
    with contextlib.redirect_stdout(io.StringIO()):
        try:
            smoke_common.run_websocket_smoke_session(
                lambda: session, held_steps, 0.1, step_results=[], discovery_selector="demo"
            )
        except (smoke_common.ExplicitProtocolFailure, smoke_common.ProbeCommandTimeout):
            pass
        else:
            raise AssertionError(f"Invalid held PLAY qualification passed for {responses!r}")
    assert [command.split()[0] for command in session.sent] == expected_commands
    assert session.closed


fixture_steps = smoke_common.canonical_fixture_play_steps(
    "demo@example.com", "swordfish", "demo", "OK WORLDS", "OK LOGIN", "OK PLAY", "OK LOOK"
)
assert [step[2] for step in fixture_steps] == ["WORLDS", "LOGIN", "WORLDS", "REALMS", "JOIN", "PLAY", "LOOK"]
fixture_worlds = "OK WORLDS\nbuilder/sandbox\ndemo/demo"
assert smoke_common.fixture_worlds_response_contains_selector(fixture_worlds, "demo")
assert smoke_common.fixture_worlds_response_contains_selector(fixture_worlds, "builder/sandbox")
assert not smoke_common.fixture_worlds_response_contains_selector(fixture_worlds, "sandbox")
assert not smoke_common.worlds_response_contains_selector(fixture_worlds, "demo")
assert smoke_common.worlds_response_contains_selector("OK WORLDS\nDemo World (demo)", "demo")


# Execute the production Telnet command plan with readiness and transport
# mocked, so the script must actually select the matcher for each mode.
telnet_script = root / "services/tcp-proxy-service/telnet-login-look-smoke.sh"
telnet_plan = telnet_script.read_text().split("<<'PYTHON'\n", 1)[1].rsplit("\nPYTHON", 1)[0]
telnet_plan = compile(telnet_plan, str(telnet_script), "exec")
ordinary_worlds = "OK WORLDS\nDemo (demo)"
for admission_fixture, mutation, response, expected_matcher in (
    (None, False, ordinary_worlds, smoke_common.worlds_response_contains_selector),
    ("false", False, ordinary_worlds, smoke_common.worlds_response_contains_selector),
    ("true", False, fixture_worlds, smoke_common.fixture_worlds_response_contains_selector),
    ("false", True, ordinary_worlds, smoke_common.worlds_response_contains_selector),
):
    telnet_env = {
        "FIREMUD_REPO_ROOT": str(root),
        "SMOKE_MUTATION_EXTENSION": str(mutation).lower(),
        "DEMO_SMOKE_EMAIL": "fixture@example.invalid",
        "DEMO_SMOKE_PASSWORD": "not-a-credential",
        "DEMO_SMOKE_WORLD": "demo",
    }
    if admission_fixture is not None:
        telnet_env["FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED"] = admission_fixture
    with (
        patch.dict("os.environ", telnet_env, clear=True),
        patch.object(socket, "create_connection", side_effect=AssertionError("no network permitted")),
        patch.object(smoke_common, "http_readiness_up", return_value=True),
        patch.object(smoke_common, "wait_for_account_schema"),
        patch.object(smoke_common, "wait_for_http_readiness"),
        patch.object(smoke_common, "verify_smoke_account"),
        patch.object(smoke_common, "run_telnet_smoke_session") as telnet,
        contextlib.redirect_stdout(io.StringIO()),
    ):
        # Keep the script's mocked imports out of the harness globals.
        exec(telnet_plan, {})
    telnet.assert_called_once()
    assert telnet.call_args.kwargs["discovery_selector"] == "demo"
    matcher = telnet.call_args.kwargs["discovery_response_contains_selector"]
    assert matcher is expected_matcher
    assert matcher(response, "demo")
    if admission_fixture == "true" and not mutation:
        fixture_call = telnet.call_args
        assert [
            (step[2], step[1]) for step in fixture_call.args[2] if step[2] in ("PLAY", "LOOK")
        ] == [("PLAY", ["OK PLAY"]), ("LOOK", ["OK LOOK"])]


fixture_telnet = CommandResponseSession(
    [
        "OK WORLDS\r\nbuilder/sandbox\r\ndemo/demo\r\n",
        "OK LOGIN\r\n",
        "OK PLAY\r\n",
        "OK LOOK\r\n",
    ],
)
run_telnet_smoke_session(
    "localhost",
    2323,
    fixture_call.args[2],
    1,
    open_session=lambda: fixture_telnet,
    tls_enabled=False,
    discovery_selector=fixture_call.kwargs["discovery_selector"],
    discovery_response_contains_selector=fixture_call.kwargs["discovery_response_contains_selector"],
)
assert fixture_telnet.sent == [
    "WORLDS\r\n", "LOGIN fixture@example.invalid not-a-credential\r\n", "PLAY demo\r\n", "LOOK\r\n",
]


item_steps = smoke_common.gameplay_item_container_equipment_steps(
    "demo@example.com",
    "swordfish",
    "OK WORLDS",
    "OK LOGIN",
    "OK PLAY",
    "OK LOOK",
)
get_index = next(index for index, step in enumerate(item_steps) if step[0] == "GET Torch")
assert item_steps[get_index + 1] == (
    "INVENTORY",
    ["Inventory:", "- Torch"],
    "INVENTORY after GET",
)

print("smoke transport contract checks passed")
PY

assert_command_rejects() {
  local expected_substring="$1"
  shift
  local output status
  set +e
  output="$("$@" 2>&1)"
  status=$?
  set -e
  if [[ "$status" -eq 0 ]]; then
    echo "expected command to fail, but it succeeded: $*" >&2
    exit 1
  fi
  if [[ "$output" != *"$expected_substring"* ]]; then
    echo "expected failed command output to contain '$expected_substring': $*" >&2
    echo "$output" >&2
    exit 1
  fi
}

assert_command_rejects \
  "must be invoked by sourcing it from the run-owned smoke wrapper" \
  bash "$ROOT_DIR/dev-tools/smoke/held-admission-qualification.sh"
assert_command_rejects \
  "must be invoked by the run-owned smoke wrapper" \
  python3 "$ROOT_DIR/dev-tools/smoke/held_admission_qualification.py"

grep -Fq 'discovery_selector=world' \
  "$ROOT_DIR/dev-tools/hosted/shared/hosted-login-look-smoke.sh" ||
  { echo "Hosted positive smoke must gate LOGIN on the configured WORLDS selector" >&2; exit 1; }

for mutation in true 1; do
  assert_command_rejects "Telnet mutation smoke is not supported with the canonical admission fixture." \
    env SMOKE_MUTATION_EXTENSION="$mutation" FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED=true \
    bash "$ROOT_DIR/services/tcp-proxy-service/telnet-login-look-smoke.sh"
done

for script in \
  "$ROOT_DIR/services/game-session-service/websocket-login-look-smoke.sh" \
  "$ROOT_DIR/services/tcp-proxy-service/telnet-login-look-smoke.sh"; do
  if [[ "$script" == *"tcp-proxy-service/telnet-login-look-smoke.sh" ]]; then
    grep -Fq 'discovery_selector = world' "$script" ||
      { echo "$script must gate the mutation extension on the configured WORLDS selector" >&2; exit 1; }
    grep -Fq 'steps = login_play_look_steps(' "$script" ||
      { echo "$script baseline must require successful Telnet PLAY and LOOK" >&2; exit 1; }
  else
    grep -Fq 'discovery_selector=None if before_first_open else world' "$script" ||
      { echo "$script must gate LOGIN on the configured WORLDS selector" >&2; exit 1; }
    grep -Fq 'require_unopened_worlds_response(responses)' "$script" ||
      { echo "$script must require the empty catalog before first OPEN" >&2; exit 1; }
    assert_command_rejects \
      "refusing held-admission qualification." \
      env FIREMUD_SMOKE_ADMISSION_QUALIFICATION=held SMOKE_MUTATION_EXTENSION=true bash "$script"
  fi
  assert_command_rejects \
    "SMOKE_MUTATION_EXTENSION must be boolean" \
    env FIREMUD_SMOKE_ADMISSION_QUALIFICATION=baseline SMOKE_MUTATION_EXTENSION=invalid bash "$script"
  assert_command_rejects \
    "Mutation extension requires SMOKE_MUTATION_BOUNDARY=run-owned-compose" \
    env FIREMUD_SMOKE_ADMISSION_QUALIFICATION=baseline SMOKE_MUTATION_EXTENSION=true bash "$script"
  for project_name in docker smoke-full firemud-smoke- smoke-full--1 smoke-full-1- smoke-full-1-1-extra; do
    assert_command_rejects \
      "COMPOSE_PROJECT_NAME must exactly match firemud-smoke-contract-local" \
      env FIREMUD_SMOKE_ADMISSION_QUALIFICATION=baseline SMOKE_MUTATION_EXTENSION=true \
      SMOKE_MUTATION_BOUNDARY=run-owned-compose \
      GITHUB_ACTIONS=false \
      FIREMUD_SMOKE_RUN_ID=contract-local \
      COMPOSE_PROJECT_NAME="$project_name" bash "$script"
  done
  assert_command_rejects \
    "SMOKE_MUTATION_BOUNDARY=restricted-synthetic is unavailable" \
    env FIREMUD_SMOKE_ADMISSION_QUALIFICATION=baseline SMOKE_MUTATION_EXTENSION=true \
    SMOKE_MUTATION_BOUNDARY=restricted-synthetic \
    GITHUB_ACTIONS=false \
    COMPOSE_PROJECT_NAME=firemud-smoke-contract bash "$script"
  if [[ "$script" == *"tcp-proxy-service/telnet-login-look-smoke.sh" ]]; then
    assert_command_rejects \
      "Plaintext Telnet smoke requires a localhost-equivalent target" \
      env SMOKE_TELNET_HOST=remotehost bash "$script"
  fi
  grep -q 'SMOKE_MUTATION_EXTENSION=.*false' "$script"
  grep -q 'SMOKE_MUTATION_BOUNDARY=.*' "$script"
  grep -q 'require_smoke_mutation_boundary' "$script"
  grep -q 'run-owned-compose' "$script"
  [[ "$script" == *"tcp-proxy-service/telnet-login-look-smoke.sh" ]] || grep -q 'steps = login_play_look_steps(' "$script"
  grep -q 'gameplay_item_container_equipment_steps' "$script"
  if [[ "$script" == *"game-session-service/websocket-login-look-smoke.sh" ]]; then
    grep -Fq -- 'venv_directory = repo_root / ".venv-smoke"' "$script" ||
      { echo "$script must use the canonical repository virtual environment" >&2; exit 1; }
    grep -Fq -- 'venv_python = venv_directory / "bin" / "python"' "$script" ||
      { echo "$script must install through the virtual environment interpreter" >&2; exit 1; }
    grep -Fq -- 'requirements_file = repo_root / "config" / "python" / "smoke-requirements.txt"' "$script" ||
      { echo "$script must resolve the canonical smoke requirements file" >&2; exit 1; }
    grep -Fq -- 'python3 -m venv --clear {shlex.quote(str(venv_directory))}' "$script" ||
      { echo "$script must create the canonical virtual environment in its install hint" >&2; exit 1; }
    grep -Fq -- 'shlex.quote(str(venv_python))' "$script" ||
      { echo "$script must quote the canonical virtual environment interpreter" >&2; exit 1; }
    grep -Fq -- '--disable-pip-version-check --require-hashes' "$script" ||
      { echo "$script must use the pinned hash-locked smoke requirements profile" >&2; exit 1; }
    grep -Fq -- 'shlex.quote(str(requirements_file))' "$script" ||
      { echo "$script must quote the absolute requirements file" >&2; exit 1; }
    grep -Fq 'f"-r {shlex.quote(str(requirements_file))}\n"' "$script" ||
      { echo "$script must keep prose punctuation outside the copyable requirements command" >&2; exit 1; }
    if grep -q 'shlex.quote(sys.executable)' "$script"; then
      echo "$script must not recommend installing into the ambient interpreter" >&2
      exit 1
    fi
  fi
  if grep -q 'COMPOSE_PROJECT_NAME:-.*=~' "$script"; then
    echo "inline COMPOSE_PROJECT_NAME validator remains in $script" >&2
    exit 1
  fi
  helper_source_line="$(grep -n 'run-owned-compose.sh' "$script" | head -1 | cut -d: -f1)"
  mutation_gate_line="$(grep -n '^[[:space:]]*require_smoke_mutation_boundary$' "$script" | head -1 | cut -d: -f1)"
  endpoint_guard_line="$(grep -nF 'refusing endpoint override.' "$script" | head -1 | cut -d: -f1)"
  service_guard_line="$(grep -n '^[[:space:]]*require_run_owned_compose_service' "$script" | head -1 | cut -d: -f1)"
  # shellcheck disable=SC2016 # Match the literal shell variable in the target script.
  python_line="$(grep -n '\$PYTHON.*<<' "$script" | head -1 | cut -d: -f1)"
  if [[ -z "$helper_source_line" || -z "$mutation_gate_line" || -z "$endpoint_guard_line" \
    || -z "$service_guard_line" || -z "$python_line" \
    || "$helper_source_line" -ge "$mutation_gate_line" \
    || "$mutation_gate_line" -ge "$endpoint_guard_line" \
    || "$endpoint_guard_line" -ge "$service_guard_line" \
    || "$service_guard_line" -ge "$python_line" ]]; then
    echo "executable shared mutation gate and transport consequences are not ordered before Python in $script" >&2
    exit 1
  fi
  if [[ "$script" == *"game-session-service/websocket-login-look-smoke.sh" ]]; then
    held_guard_line="$(grep -nF 'refusing held-admission qualification.' "$script" | head -1 | cut -d: -f1)"
    if [[ -z "$held_guard_line" || "$helper_source_line" -ge "$held_guard_line" \
      || "$held_guard_line" -ge "$mutation_gate_line" ]]; then
      echo "held WebSocket smoke must refuse mutations before Compose and Python in $script" >&2
      exit 1
    fi
  fi
  if grep -q '^[[:space:]]*require_run_owned_compose_project$' "$script"; then
    echo "transport-local mutation guard still calls the shared project gate directly in $script" >&2
    exit 1
  fi
done

for script in \
  "$ROOT_DIR/dev-tools/verify-fresh-bootstrap.sh" \
  "$ROOT_DIR/dev-tools/verify-restart-state.sh" \
  "$ROOT_DIR/dev-tools/verify-smoke-images.sh"; do
  assert_command_rejects \
    "independent transport identities/state are not proven" \
    env SMOKE_MUTATION_EXTENSION=true bash "$script"
  grep -q 'independent transport identities/state are not proven' "$script"
  if [[ "$script" == */verify-smoke-images.sh ]]; then
    grep -q 'the selected admission qualification' "$script"
    grep -q 'both transports must complete LOGIN -> PLAY -> LOOK' "$script"
  else
    grep -q 'LOOK baseline proofs' "$script"
  fi
done

for script in "$ROOT_DIR/dev-tools/verify-fresh-bootstrap.sh" "$ROOT_DIR/dev-tools/verify-smoke-images.sh"; do
  grep -qE '(claim_run_owned_compose_project|require_run_owned_compose_project)' "$script"
  grep -q 'run-owned-compose.sh' "$script"
  mapfile -t down_lines < <(grep -nE '^[[:space:]]*docker compose .*down -v --remove-orphans([[:space:]]|$)' "$script" || true)
  if ((${#down_lines[@]} == 0)); then
    echo "no destructive compose teardown found in $script" >&2
    exit 1
  fi
  for down_entry in "${down_lines[@]}"; do
    down_line="${down_entry%%:*}"
    guard_line="$(grep -nE '^[[:space:]]*(claim_run_owned_compose_project|require_run_owned_compose_project)$' "$script" | awk -F: -v down="$down_line" '$1 < down {line=$1} END {print line}')"
    if [[ -z "$guard_line" || "$guard_line" -ge "$down_line" ]]; then
      echo "destructive compose teardown at line $down_line is not guarded in $script" >&2
      exit 1
    fi
  done
done

# shellcheck disable=SC2016 # Assert literal shell source rather than expanded values.
for script in "$ROOT_DIR/dev-tools/verify-fresh-bootstrap.sh" "$ROOT_DIR/dev-tools/verify-smoke-images.sh"; do
  grep -Fq 'FIREMUD_SMOKE_ADMISSION_QUALIFICATION="${FIREMUD_SMOKE_ADMISSION_QUALIFICATION:-baseline}"' "$script"
  grep -Fq 'baseline|held)' "$script"
  grep -Fq 'source "$HELD_ADMISSION_QUALIFICATION_SCRIPT"' "$script"
  grep -Fq 'run_held_admission_qualification "${COMPOSE_FILES[@]}"' "$script"
  grep -Fq 'bash "$WS_SMOKE_SCRIPT"' "$script"
  grep -Fq 'public successful admission remains unproved' "$script"
done
phase_wrapper="$ROOT_DIR/dev-tools/verify-smoke-images.sh"
assert_command_rejects \
  "FIREMUD_SMOKE_HELD_PLAY_PHASE must be before-first-open, login, or unset" \
  env FIREMUD_SMOKE_HELD_PLAY_PHASE=unknown bash "$phase_wrapper"
for mode in baseline held; do
  assert_command_rejects \
    "requires the current PR's held local-image smoke fixture" \
    env GITHUB_ACTIONS=false FIREMUD_SMOKE_ADMISSION_QUALIFICATION="$mode" \
    FIREMUD_SMOKE_HELD_PLAY_PHASE=login bash "$phase_wrapper"
done

grep -Fq 'FIREMUD_SMOKE_ADMISSION_QUALIFICATION: held' "$ROOT_DIR/.github/workflows/runtime-images.yml"
grep -Fq 'does not prove host-published ingress' "$ROOT_DIR/dev-tools/smoke/held_admission_qualification.py"
grep -Fq 'docker' "$ROOT_DIR/dev-tools/smoke/held_admission_qualification.py"
grep -Fq 'Confirmed Telnet startup_unavailable denial and closed connection.' "$ROOT_DIR/dev-tools/smoke/held_admission_qualification.py"
grep -Fq 'require_run_owned_compose_service gateway 8080 8080' "$ROOT_DIR/dev-tools/smoke/held-admission-qualification.sh"
grep -Fq 'require_run_owned_compose_service tcp-proxy-service 8080 8089' "$ROOT_DIR/dev-tools/smoke/held-admission-qualification.sh"
grep -Fq 'require_run_owned_compose_service tcp-proxy-service 2323 2323' "$ROOT_DIR/dev-tools/smoke/held-admission-qualification.sh"

restart_script="$ROOT_DIR/dev-tools/verify-restart-state.sh"
grep -q 'run-owned-compose.sh' "$restart_script"
restart_helper_source_line="$(grep -n 'run-owned-compose.sh' "$restart_script" | head -1 | cut -d: -f1)"
restart_guard_line="$(grep -n '^[[:space:]]*require_run_owned_compose_project$' "$restart_script" | head -1 | cut -d: -f1)"
restart_traps_line="$(grep -n '^install_run_owned_compose_proof_traps stop_run_owned_mtls_compose_project$' "$restart_script" | cut -d: -f1)"
restart_claimed_line="$(grep -n '^FIREMUD_SMOKE_PROOF_CLAIMED=true$' "$restart_script" | cut -d: -f1)"
restart_validation_line="$(grep -nFx "bash \"\$ENSURE_ENV_SCRIPT\"" "$restart_script" | cut -d: -f1)"
if [[ -z "$restart_traps_line" || -z "$restart_guard_line" || -z "$restart_claimed_line" || -z "$restart_validation_line" \
  || "$restart_traps_line" -ge "$restart_guard_line" || "$restart_guard_line" -ge "$restart_validation_line" \
  || "$restart_validation_line" -ge "$restart_claimed_line" ]]; then
  echo "restart-state must install teardown before the ownership guard but arm it only after preflight validation" >&2
  exit 1
fi
retained_checks=(
  "bash \"\$ENSURE_CERTS_SCRIPT\" --compose-mtls \"\$FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT\" reuse-only"
  "ensure_run_owned_initial_admission_capability \"\$FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT\" reuse-only"
  "bash \"\$BUILD_JARS_SCRIPT\""
)
for retained_check in "${retained_checks[@]}"; do
  retained_check_line="$(grep -nFx "$retained_check" "$restart_script" | cut -d: -f1)"
  if [[ ! "$retained_check_line" =~ ^[0-9]+$ ]] \
    || ((restart_guard_line >= retained_check_line || retained_check_line >= restart_claimed_line)); then
    echo "restart-state must validate retained compatibility after ownership and before arming cleanup: $retained_check" >&2
    exit 1
  fi
done
restart_compose_line="$(grep -n '^[[:space:]]*docker compose' "$restart_script" | head -1 | cut -d: -f1)"
if [[ -z "$restart_helper_source_line" || -z "$restart_guard_line" || -z "$restart_compose_line" \
  || "$restart_helper_source_line" -ge "$restart_guard_line" \
  || "$restart_guard_line" -ge "$restart_compose_line" \
  || "$restart_claimed_line" -ge "$restart_compose_line" ]]; then
  echo "restart-state must source and call the run-owned helper and arm cleanup before Compose mutation" >&2
  exit 1
fi

bash "$ROOT_DIR/dev-tools/tests/restart-state-preflight-contract.sh"

assert_command_rejects \
  "FIREMUD_SMOKE_RUN_ID must match" \
  env GITHUB_ACTIONS=false COMPOSE_PROJECT_NAME=firemud-smoke-shared bash "$RUN_OWNED_COMPOSE_HELPER"
assert_command_rejects \
  "FIREMUD_SMOKE_RUN_ID must match" \
  env GITHUB_ACTIONS=false FIREMUD_SMOKE_RUN_ID=Invalid_ID \
  COMPOSE_PROJECT_NAME=firemud-smoke-Invalid_ID bash "$RUN_OWNED_COMPOSE_HELPER"
assert_command_rejects \
  "COMPOSE_PROJECT_NAME must exactly match firemud-smoke-contract-local" \
  env GITHUB_ACTIONS=false FIREMUD_SMOKE_RUN_ID=contract-local \
  COMPOSE_PROJECT_NAME=firemud-smoke-other bash "$RUN_OWNED_COMPOSE_HELPER"
assert_command_rejects \
  "GitHub Actions mode requires nonempty GITHUB_RUN_ID, GITHUB_RUN_ATTEMPT, and GITHUB_JOB" \
  env GITHUB_ACTIONS=true GITHUB_RUN_ID=123 GITHUB_RUN_ATTEMPT= GITHUB_JOB=smoke \
  COMPOSE_PROJECT_NAME=smoke-full-123-2 bash "$RUN_OWNED_COMPOSE_HELPER"
assert_command_rejects \
  "COMPOSE_PROJECT_NAME must exactly match smoke-full-123-2" \
  env GITHUB_ACTIONS=true GITHUB_RUN_ID=123 GITHUB_RUN_ATTEMPT=2 GITHUB_JOB=smoke \
  COMPOSE_PROJECT_NAME=smoke-full-123-1 bash "$RUN_OWNED_COMPOSE_HELPER"


TEST_ROOT="$(mktemp -d)"
trap 'rm -rf "$TEST_ROOT"' EXIT
FAKE_DOCKER_BIN="$TEST_ROOT/bin"
FAKE_DOCKER_STATE="$TEST_ROOT/state"
OWNERSHIP_TEST_DIR="$TEST_ROOT/ownership"
mkdir -p "$FAKE_DOCKER_BIN" "$FAKE_DOCKER_STATE" "$OWNERSHIP_TEST_DIR"
chmod 700 "$OWNERSHIP_TEST_DIR"
cat >"$FAKE_DOCKER_BIN/docker" <<'FAKE_DOCKER'
#!/usr/bin/env bash
set -euo pipefail

state_dir=$FAKE_DOCKER_STATE
command_name=$1
shift
field_matches() {
  local expected=$1
  local actual=$2
  [[ -z "$expected" || "$expected" == "$actual" ]]
}

case "$command_name" in
  ps)
    [[ "${FAKE_DOCKER_FAIL_RESOURCE_INSPECTION:-false}" != true ]] || exit 42
    if [[ "${FAKE_DOCKER_FAIL_INSPECTION_AFTER_DOWN:-false}" == true && -e "$state_dir/compose-down" ]]; then
      exit 43
    fi
    project=""
    service=""
    status=""
    while (($# > 0)); do
      case "$1" in
        -a) shift ;;
        --filter)
          filter=$2
          case "$filter" in
            label=com.docker.compose.project=*) project=${filter##*=} ;;
            label=com.docker.compose.service=*) service=${filter##*=} ;;
            status=*) status=${filter##*=} ;;
          esac
          shift 2
          ;;
        --format) shift 2 ;;
        *) shift ;;
      esac
    done
    [[ -f "$state_dir/containers" ]] || exit 0
    while IFS='|' read -r id row_project row_service row_status row_ports; do
      field_matches "$project" "$row_project" || continue
      field_matches "$service" "$row_service" || continue
      field_matches "$status" "$row_status" || continue
      printf '%s\n' "$id"
    done <"$state_dir/containers"
    ;;
  network)
    [[ "$1" == ls ]] || exit 99
    shift
    project=""
    while (($# > 0)); do
      if [[ "$1" == --filter ]]; then
        filter=$2
        [[ "$filter" == label=com.docker.compose.project=* ]] && project=${filter##*=}
        shift 2
      else
        shift
      fi
    done
    [[ -f "$state_dir/networks" ]] || exit 0
    while IFS='|' read -r id row_project; do
      field_matches "$project" "$row_project" || continue
      printf '%s\n' "$id"
    done <"$state_dir/networks"
    ;;
  volume)
    [[ "$1" == ls ]] || exit 99
    shift
    project=""
    while (($# > 0)); do
      if [[ "$1" == --filter ]]; then
        filter=$2
        [[ "$filter" == label=com.docker.compose.project=* ]] && project=${filter##*=}
        shift 2
      else
        shift
      fi
    done
    [[ -f "$state_dir/volumes" ]] || exit 0
    while IFS='|' read -r name row_project; do
      field_matches "$project" "$row_project" || continue
      printf '%s\n' "$name"
    done <"$state_dir/volumes"
    ;;
  port)
    id=$1
    requested=$2
    [[ -f "$state_dir/containers" ]] || exit 1
    while IFS='|' read -r row_id _project _service _status row_ports; do
      [[ "$row_id" == "$id" ]] || continue
      IFS=',' read -ra bindings <<<"$row_ports"
      for binding in "${bindings[@]}"; do
        binding_port=${binding%%=*}
        binding_value=${binding#*=}
        [[ "$binding_port" == "$requested" ]] && printf '%s\n' "$binding_value"
      done
      exit 0
    done <"$state_dir/containers"
    exit 1
    ;;
  compose)
    if [[ "${1:-}" == --project-name ]]; then
      printf '%s\n' "$2" >"$state_dir/compose-down-project"
    fi
    saw_down=false
    remove_volumes=false
    for argument in "$@"; do
      if [[ "$saw_down" == true ]]; then
        case "$argument" in -v|--volumes) remove_volumes=true ;; esac
      elif [[ "$argument" == down ]]; then
        saw_down=true
      fi
    done
    [[ "$saw_down" == true ]] || exit 99
    if [[ "${FAKE_DOCKER_REQUIRE_PRE_V1_CONFIG:-false}" == true ]]; then
      [[ "${FIREMUD_PRE_V1_SIGNER_FIXTURES:-}" == /tmp/firemud-pre-v1-config-only &&
         "${FIREMUD_PRE_V1_NAMESPACE_UID:-}" == config-only &&
         "${FIREMUD_PRE_V1_CLUSTER_UID:-}" == config-only &&
         "${FIREMUD_PRE_V1_CONFIG_MAP_UID:-}" == config-only &&
         "${FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT:-}" == /tmp/firemud-compose-grpc-mtls-config-only &&
         "${FIREMUD_SMOKE_AUTHORED_WORLD_SOURCE_RECEIPT_DIR_HOST_PATH:-}" == /tmp/firemud-compose-authored-world-source-config-only ]] || exit 98
    fi
    : >"$state_dir/compose-down"
    rm -f "$state_dir/containers" "$state_dir/networks"
    if [[ "$remove_volumes" == true ]]; then
      rm -f "$state_dir/volumes"
    fi
    ;;
  *)
    echo "unsupported fake docker command: $command_name" >&2
    exit 99
    ;;
esac
FAKE_DOCKER
chmod 700 "$FAKE_DOCKER_BIN/docker"
export PATH="$FAKE_DOCKER_BIN:$PATH"
export FAKE_DOCKER_STATE

OWNERSHIP_TOKEN=0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef
export GITHUB_ACTIONS=false FIREMUD_SMOKE_RUN_ID=contract-local
export COMPOSE_PROJECT_NAME=firemud-smoke-contract-local
export FIREMUD_SMOKE_OWNERSHIP_TOKEN="$OWNERSHIP_TOKEN"
export FIREMUD_SMOKE_OWNERSHIP_DIR="$OWNERSHIP_TEST_DIR" FIREMUD_SMOKE_TEST_MODE=1

run_owned_helper() {
  local action="$1"
  shift
  bash -c 'source "$1"; shift; "$@"' _ "$RUN_OWNED_COMPOSE_HELPER" "$action" "$@"
}

normalized_mutation_false="$(
  # shellcheck disable=SC2016 # Match the literal shell variables in the child shell.
  env SMOKE_MUTATION_EXTENSION=0 SMOKE_MUTATION_BOUNDARY= \
    bash -c 'source "$1"; require_smoke_mutation_boundary; printf "%s|%s\n" "$SMOKE_MUTATION_EXTENSION" "$SMOKE_MUTATION_BOUNDARY"' \
    _ "$RUN_OWNED_COMPOSE_HELPER"
)"
[[ "$normalized_mutation_false" == "false|" ]]
normalized_mutation_true="$(
  # shellcheck disable=SC2016 # Match the literal shell variables in the child shell.
  env SMOKE_MUTATION_EXTENSION=1 SMOKE_MUTATION_BOUNDARY=restricted-synthetic \
    bash -c 'source "$1"; require_smoke_mutation_boundary || :; printf "%s|%s\n" "$SMOKE_MUTATION_EXTENSION" "$SMOKE_MUTATION_BOUNDARY"' \
    _ "$RUN_OWNED_COMPOSE_HELPER" 2>/dev/null
)"
[[ "$normalized_mutation_true" == "true|restricted-synthetic" ]]
# shellcheck disable=SC2016
RUN_OWNED_CHILD_BASH='source "$1"; shift; "$@"'
# shellcheck disable=SC2016
RUN_OWNED_NO_PIPEFAIL_CHILD_BASH='set +o pipefail; source "$1"; shift; "$@"'
# shellcheck disable=SC2016
RUN_OWNED_UNSET_TOKEN_CHILD_BASH='unset FIREMUD_SMOKE_OWNERSHIP_TOKEN; source "$1"; shift; "$@"'
# shellcheck disable=SC2016
RUN_OWNED_HOLD_LOCK_CHILD_BASH='source "$1"; claim_run_owned_compose_project; : >"$2"; sleep 10'
# shellcheck disable=SC2016
RUN_OWNED_UMASK_CHILD_BASH='source "$1"; shift; umask 027; "$@"; [[ "$(umask)" == 0027 ]]'

NO_FLOCK_BIN="$TEST_ROOT/no-flock-bin"
mkdir -p "$NO_FLOCK_BIN"
BASH_EXECUTABLE="$(command -v bash)"
for dependency in uname stat readlink id mktemp awk sha256sum; do
  ln -s "$(command -v "$dependency")" "$NO_FLOCK_BIN/$dependency"
done
assert_command_rejects \
  "flock dependency" \
  env PATH="$NO_FLOCK_BIN" \
  "$BASH_EXECUTABLE" -c "$RUN_OWNED_CHILD_BASH" _ \
  "$RUN_OWNED_COMPOSE_HELPER" claim_run_owned_compose_project

FAILING_SHA256SUM_BIN="$TEST_ROOT/failing-sha256sum-bin"
FAILING_OWNERSHIP_DIR="$TEST_ROOT/failing-ownership"
mkdir -p "$FAILING_SHA256SUM_BIN"
for dependency in uname stat readlink id mktemp awk flock; do
  ln -s "$(command -v "$dependency")" "$FAILING_SHA256SUM_BIN/$dependency"
done
cat >"$FAILING_SHA256SUM_BIN/sha256sum" <<'FAILING_SHA256SUM'
#!/usr/bin/env bash
exit 42
FAILING_SHA256SUM
chmod 700 "$FAILING_SHA256SUM_BIN/sha256sum"
assert_command_rejects \
  "sha256sum command failed" \
  env PATH="$FAILING_SHA256SUM_BIN:$PATH" \
  FIREMUD_SMOKE_OWNERSHIP_DIR="$FAILING_OWNERSHIP_DIR" \
  "$BASH_EXECUTABLE" -c "$RUN_OWNED_NO_PIPEFAIL_CHILD_BASH" _ \
  "$RUN_OWNED_COMPOSE_HELPER" claim_run_owned_compose_project
[[ -z "$(find "$FAILING_OWNERSHIP_DIR" -maxdepth 1 -type f -name '*.marker' -print -quit)" ]]

bash -c "$RUN_OWNED_UMASK_CHILD_BASH" _ \
  "$RUN_OWNED_COMPOSE_HELPER" claim_run_owned_compose_project

run_owned_helper claim_run_owned_compose_project
marker_path="$(find "$OWNERSHIP_TEST_DIR" -maxdepth 1 -type f -name '*.marker' -print -quit)"
[[ -n "$marker_path" ]]
expected_digest="$(printf '%s' "$OWNERSHIP_TOKEN" | sha256sum | awk '{print $1}')"
[[ "$(cat "$marker_path")" == "$expected_digest" ]]
[[ "$(stat -Lc '%a' "$marker_path")" == 600 ]]

lock_ready="$TEST_ROOT/lock-ready"
bash -c "$RUN_OWNED_HOLD_LOCK_CHILD_BASH" _ \
  "$RUN_OWNED_COMPOSE_HELPER" "$lock_ready" &
lock_holder_pid=$!
for _ in $(seq 1 200); do
  [[ -e "$lock_ready" ]] && break
  sleep 0.02
done
[[ -e "$lock_ready" ]]
assert_command_rejects \
  "another smoke invocation holds the project lock" \
  run_owned_helper claim_run_owned_compose_project
kill "$lock_holder_pid"
wait "$lock_holder_pid" 2>/dev/null || true

assert_command_rejects \
  "FIREMUD_SMOKE_OWNERSHIP_TOKEN" \
  bash -c "$RUN_OWNED_UNSET_TOKEN_CHILD_BASH" _ \
  "$RUN_OWNED_COMPOSE_HELPER" claim_run_owned_compose_project
for invalid_token in abc "${OWNERSHIP_TOKEN^^}"; do
  assert_command_rejects \
    "FIREMUD_SMOKE_OWNERSHIP_TOKEN" \
    env FIREMUD_SMOKE_OWNERSHIP_TOKEN="$invalid_token" \
    bash -c "$RUN_OWNED_CHILD_BASH" _ \
    "$RUN_OWNED_COMPOSE_HELPER" claim_run_owned_compose_project
done
assert_command_rejects \
  "ownership marker" \
  env FIREMUD_SMOKE_OWNERSHIP_TOKEN=ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff \
  bash -c "$RUN_OWNED_CHILD_BASH" _ \
  "$RUN_OWNED_COMPOSE_HELPER" claim_run_owned_compose_project

rm -f "$marker_path"
ln -s "$TEST_ROOT/missing-marker-target" "$marker_path"
assert_command_rejects \
  "ownership marker" \
  run_owned_helper require_run_owned_compose_project
rm -f "$marker_path"
run_owned_helper claim_run_owned_compose_project

rm -f "$marker_path"
assert_command_rejects \
  "ownership marker" \
  run_owned_helper require_run_owned_compose_project
run_owned_helper claim_run_owned_compose_project

rm -f "$FAKE_DOCKER_STATE/containers" "$FAKE_DOCKER_STATE/networks" \
  "$FAKE_DOCKER_STATE/volumes"
assert_command_rejects \
  "no standard Compose-labelled project resource" \
  run_owned_helper require_run_owned_compose_project

rm -f "$OWNERSHIP_TEST_DIR"/*.marker
export GITHUB_ACTIONS=true GITHUB_RUN_ID=123 GITHUB_RUN_ATTEMPT=2 GITHUB_JOB=smoke
export COMPOSE_PROJECT_NAME=smoke-full-123-2
run_owned_helper claim_run_owned_compose_project
assert_command_rejects \
  "ownership marker" \
  env GITHUB_JOB=other-smoke \
  bash -c "$RUN_OWNED_CHILD_BASH" _ \
  "$RUN_OWNED_COMPOSE_HELPER" claim_run_owned_compose_project
rm -f "$OWNERSHIP_TEST_DIR"/*.marker
export GITHUB_ACTIONS=false FIREMUD_SMOKE_RUN_ID=contract-local
export COMPOSE_PROJECT_NAME=firemud-smoke-contract-local
run_owned_helper claim_run_owned_compose_project

rm -f "$marker_path"
printf 'collision|%s|other|exited|\n' "$COMPOSE_PROJECT_NAME" >"$FAKE_DOCKER_STATE/containers"
assert_command_rejects \
  "standard Compose-labelled resources already exist without an ownership marker" \
  run_owned_helper claim_run_owned_compose_project
rm -f "$FAKE_DOCKER_STATE/containers"
run_owned_helper claim_run_owned_compose_project

compose_cert_project_key="$(printf '%s' "$COMPOSE_PROJECT_NAME" | sha256sum | cut -d' ' -f1)"
compose_cert_fixture="$OWNERSHIP_TEST_DIR/$compose_cert_project_key.grpc-mtls"
bash "$ROOT_DIR/dev-tools/certs/ensure-dev-certs.sh" --compose-mtls "$compose_cert_fixture" >/dev/null
[[ "$(stat -c '%a' -- "$compose_cert_fixture/authority")" == 700 ]]
bash "$ROOT_DIR/dev-tools/certs/ensure-dev-certs.sh" --compose-mtls "$compose_cert_fixture" reuse-only >/dev/null

printf 'game-session|%s|game-session-service|running|8444/tcp=127.0.0.1:18444\n' "$COMPOSE_PROJECT_NAME" >"$FAKE_DOCKER_STATE/containers"
run_owned_helper require_run_owned_compose_service game-session-service 8444 18444 127.0.0.1
printf 'game-session|%s|game-session-service|running|8444/tcp=127.0.0.1:18444,8444/tcp=0.0.0.0:18444\n' "$COMPOSE_PROJECT_NAME" >"$FAKE_DOCKER_STATE/containers"
assert_command_rejects \
  "must publish 8444/tcp only on 127.0.0.1:18444" \
  run_owned_helper require_run_owned_compose_service game-session-service 8444 18444 127.0.0.1
run_owned_helper require_run_owned_compose_service game-session-service 8444 18444

printf 'game-session|%s|game-session-service|running|8080/tcp=0.0.0.0:8086\n' "$COMPOSE_PROJECT_NAME" >"$FAKE_DOCKER_STATE/containers"
printf 'network|%s\n' "$COMPOSE_PROJECT_NAME" >"$FAKE_DOCKER_STATE/networks"
printf 'volume|%s\n' "$COMPOSE_PROJECT_NAME" >"$FAKE_DOCKER_STATE/volumes"
run_owned_helper require_run_owned_compose_project
run_owned_helper require_run_owned_compose_service game-session-service 8080 8086

rm -f "$FAKE_DOCKER_STATE/containers"
assert_command_rejects \
  "expected exactly one running Compose service game-session-service" \
  run_owned_helper require_run_owned_compose_service game-session-service 8080 8086
printf 'game-session|%s|game-session-service|exited|8080/tcp=0.0.0.0:8086\n' "$COMPOSE_PROJECT_NAME" >"$FAKE_DOCKER_STATE/containers"
assert_command_rejects \
  "expected exactly one running Compose service game-session-service" \
  run_owned_helper require_run_owned_compose_service game-session-service 8080 8086
printf 'game-session|%s|game-session-service|running|8080/tcp=0.0.0.0:8085\n' "$COMPOSE_PROJECT_NAME" >"$FAKE_DOCKER_STATE/containers"
assert_command_rejects \
  "does not publish 8080/tcp on host port 8086" \
  run_owned_helper require_run_owned_compose_service game-session-service 8080 8086
printf 'game-session|%s|game-session-service|running|8080/tcp=0.0.0.0:8086\n' "$COMPOSE_PROJECT_NAME" >"$FAKE_DOCKER_STATE/containers"
run_owned_helper require_run_owned_compose_service game-session-service 8080 8086

printf 'tcp-proxy|%s|tcp-proxy-service|running|2323/tcp=0.0.0.0:2323\n' "$COMPOSE_PROJECT_NAME" >>"$FAKE_DOCKER_STATE/containers"
run_owned_helper require_run_owned_compose_service tcp-proxy-service 2323 2323

assert_command_rejects \
  "SMOKE_GAME_SESSION_WS_URL" \
  env FIREMUD_SMOKE_ADMISSION_QUALIFICATION=baseline SMOKE_MUTATION_EXTENSION=true \
  SMOKE_MUTATION_BOUNDARY=run-owned-compose \
  SMOKE_GAME_SESSION_WS_URL=ws://localhost:8085/ws \
  bash "$ROOT_DIR/services/game-session-service/websocket-login-look-smoke.sh"
assert_command_rejects \
  "canonical Telnet endpoint" \
  env SMOKE_MUTATION_EXTENSION=true \
  SMOKE_MUTATION_BOUNDARY=run-owned-compose \
  SMOKE_TELNET_HOST=remotehost \
  bash "$ROOT_DIR/services/tcp-proxy-service/telnet-login-look-smoke.sh"
assert_command_rejects \
  "canonical Telnet endpoint" \
  env SMOKE_MUTATION_EXTENSION=true \
  SMOKE_MUTATION_BOUNDARY=run-owned-compose \
  TCP_PROXY_PORT=2324 \
  bash "$ROOT_DIR/services/tcp-proxy-service/telnet-login-look-smoke.sh"

assert_command_rejects \
  "cannot release ownership while standard Compose-labelled project resources remain" \
  run_owned_helper release_run_owned_compose_project
[[ -e "$marker_path" ]]

printf 'game-session-2|%s|game-session-service|running|8080/tcp=0.0.0.0:8086\n' "$COMPOSE_PROJECT_NAME" >>"$FAKE_DOCKER_STATE/containers"
assert_command_rejects \
  "expected exactly one running Compose service game-session-service" \
  run_owned_helper require_run_owned_compose_service game-session-service 8080 8086
printf 'game-session|%s|game-session-service|running|8080/tcp=0.0.0.0:8086\n' "$COMPOSE_PROJECT_NAME" >"$FAKE_DOCKER_STATE/containers"

rm -f "$FAKE_DOCKER_STATE/networks" "$FAKE_DOCKER_STATE/volumes"
rm -f "$FAKE_DOCKER_STATE/containers"
run_owned_helper release_run_owned_compose_project
[[ ! -e "$marker_path" ]]

# A failed image pull can leave the claimed marker without creating any
# Compose-labelled resources. Cleanup verifies this invocation's capability
# and complete resource absence, then releases only its marker without running
# Compose down against an uncreated project.
run_owned_helper claim_run_owned_compose_project
assert_command_rejects \
  "ownership marker does not match this project and invocation capability" \
  env FIREMUD_SMOKE_OWNERSHIP_TOKEN=ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff \
  bash -c "$RUN_OWNED_CHILD_BASH" _ \
  "$RUN_OWNED_COMPOSE_HELPER" stop_run_owned_compose_project -f docker-compose.yml
[[ -e "$marker_path" ]]
# Overrides must be rejected before Docker inspection or any change to the claim.
for override in --project-name --project-name=other -p -pother; do
  assert_command_rejects "uses only the authenticated project name" \
    env FAKE_DOCKER_FAIL_RESOURCE_INSPECTION=true bash -c "$RUN_OWNED_CHILD_BASH" _ \
    "$RUN_OWNED_COMPOSE_HELPER" stop_run_owned_compose_project -f docker-compose.yml "$override"
  [[ -e "$marker_path" && ! -e "$FAKE_DOCKER_STATE/compose-down" ]]
done
run_owned_helper stop_run_owned_compose_project -f docker-compose.yml
[[ ! -e "$marker_path" ]]
[[ ! -e "$FAKE_DOCKER_STATE/compose-down" ]]

# Failed Docker resource inspection is ambiguous, so cleanup must retain the
# run-owned marker and refuse to infer that the project is empty.
run_owned_helper claim_run_owned_compose_project
assert_command_rejects \
  "could not establish that the Compose project is empty" \
  env FAKE_DOCKER_FAIL_RESOURCE_INSPECTION=true \
  bash -c "$RUN_OWNED_CHILD_BASH" _ \
  "$RUN_OWNED_COMPOSE_HELPER" stop_run_owned_compose_project -f docker-compose.yml
[[ -e "$marker_path" ]]

# Existing project resources continue through the normal guarded Compose
# teardown before the marker is released.
printf 'game-session|%s|game-session-service|exited|\n' "$COMPOSE_PROJECT_NAME" >"$FAKE_DOCKER_STATE/containers"
assert_command_rejects "uses only the authenticated project name" \
  run_owned_helper stop_run_owned_compose_project -f docker-compose.yml --project-name other
[[ -e "$marker_path" && -s "$FAKE_DOCKER_STATE/containers" && ! -e "$FAKE_DOCKER_STATE/compose-down" ]]
run_owned_helper stop_run_owned_compose_project -f docker-compose.yml
[[ ! -e "$marker_path" ]]
[[ -e "$FAKE_DOCKER_STATE/compose-down" ]]
[[ "$(cat "$FAKE_DOCKER_STATE/compose-down-project")" == "$COMPOSE_PROJECT_NAME" ]]

# The transport reset retains the original claim and removes only its generated receipt.
run_owned_helper claim_run_owned_compose_project
printf 'game-session|%s|game-session-service|running|\n' "$COMPOSE_PROJECT_NAME" >"$FAKE_DOCKER_STATE/containers"
printf 'transport-cache|%s\n' "$COMPOSE_PROJECT_NAME" >"$FAKE_DOCKER_STATE/volumes"
receipt_dir="${marker_path%.marker}.authored-world-source"
mkdir -m 777 "$receipt_dir"
chmod 777 "$receipt_dir"
printf 'generated\n' >"$receipt_dir/source-receipt.json"
printf 'retained\n' >"$receipt_dir/other-file"
reset_command=(
  env FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED=true
  FIREMUD_SMOKE_AUTHORED_WORLD_SOURCE_RECEIPT_DIR_HOST_PATH="$receipt_dir"
  bash -c "$RUN_OWNED_CHILD_BASH" _ "$RUN_OWNED_COMPOSE_HELPER"
  reset_run_owned_fixture_for_next_transport -f docker-compose.yml
)
assert_command_rejects "authenticated project name" "${reset_command[@]}" --project-name=other
[[ -e "$FAKE_DOCKER_STATE/containers" && -s "$FAKE_DOCKER_STATE/volumes" && -e "$receipt_dir/source-receipt.json" ]]
rm -f "$FAKE_DOCKER_STATE/compose-down" "$FAKE_DOCKER_STATE/compose-down-project"
assert_command_rejects "could not prove the claimed project is empty" \
  env FAKE_DOCKER_FAIL_INSPECTION_AFTER_DOWN=true "${reset_command[@]}"
[[ -e "$marker_path" && -e "$receipt_dir/source-receipt.json" ]]
[[ ! -e "$FAKE_DOCKER_STATE/containers" ]]
[[ "$(cat "$FAKE_DOCKER_STATE/compose-down-project")" == "$COMPOSE_PROJECT_NAME" ]]
assert_command_rejects "ownership marker does not match" \
  env FIREMUD_SMOKE_OWNERSHIP_TOKEN=ffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffffff \
  "${reset_command[@]}"
[[ -e "$marker_path" && -e "$receipt_dir/source-receipt.json" ]]
rm -f "$FAKE_DOCKER_STATE/compose-down"
# Seed only a named volume for the successful reset; it must trigger down -v.
printf 'transport-cache|%s\n' "$COMPOSE_PROJECT_NAME" >"$FAKE_DOCKER_STATE/volumes"
"${reset_command[@]}"
[[ -e "$marker_path" && ! -e "$receipt_dir/source-receipt.json" && -e "$receipt_dir/other-file" ]]
[[ -e "$FAKE_DOCKER_STATE/compose-down" && ! -e "$FAKE_DOCKER_STATE/volumes" ]]
run_owned_helper release_run_owned_compose_project

echo "smoke script boundary contract checks passed"

# Default proof lifecycle removes its authenticated claim on all normal exits.
# Explicit keep retains the original claim; ambiguity never releases it.
cat >"$TEST_ROOT/proof-lifecycle.sh" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
ROOT_DIR="$1"
source "$ROOT_DIR/dev-tools/smoke/run-owned-compose.sh"
mode="$2"
if [[ "$mode" == keep ]]; then
  initialize_run_owned_compose_proof --keep-running
else
  initialize_run_owned_compose_proof
fi
COMPOSE_FILES=(-f docker-compose.yml)
if [[ "$mode" == missing-signer-ca ]]; then
  source "$ROOT_DIR/dev-tools/smoke/pre-v1-signer-fixtures.sh"
  install_run_owned_compose_proof_traps stop_run_owned_pre_v1_compose_project
else
  install_run_owned_compose_proof_traps
fi
claim_run_owned_compose_project
FIREMUD_SMOKE_PROOF_CLAIMED=true
printf 'game-session|%s|game-session-service|running|\n' "$COMPOSE_PROJECT_NAME" >"$FAKE_DOCKER_STATE/containers"
case "$mode" in
  success|keep) exit 0 ;;
  failure) exit 37 ;;
  signal) kill -TERM "$$" ;;
  cleanup-failure) export FAKE_DOCKER_FAIL_RESOURCE_INSPECTION=true; exit 0 ;;
  both-fail) export FAKE_DOCKER_FAIL_RESOURCE_INSPECTION=true; exit 37 ;;
  missing-signer-ca)
    unset FIREMUD_PRE_V1_SIGNER_FIXTURES FIREMUD_PRE_V1_NAMESPACE_UID \
      FIREMUD_PRE_V1_CLUSTER_UID FIREMUD_PRE_V1_CONFIG_MAP_UID \
      FIREMUD_COMPOSE_GRPC_MTLS_CERT_ROOT FIREMUD_SMOKE_AUTHORED_WORLD_SOURCE_RECEIPT_DIR_HOST_PATH
    export FAKE_DOCKER_REQUIRE_PRE_V1_CONFIG=true
    cert_root="$FIREMUD_SMOKE_OWNERSHIP_DIR_RESOLVED/$FIREMUD_SMOKE_PROJECT_KEY.grpc-mtls"
    fixtures="$cert_root.pre-v1-signer"
    mkdir -p "$fixtures"/{kube,account-jwt-api,api-token,materializer,materializer-binding,readiness-binding,keyrings/request-digest,keyrings/response-envelope}
    for file in identity.json kube/tls.crt kube/tls.key kube/token \
        account-jwt-api/binding.json account-jwt-api/validator-inventory.json api-token/token \
        materializer/tls.crt materializer/tls.key materializer/ca.crt \
        materializer-binding/binding.properties readiness-binding/binding.properties \
        keyrings/request-digest/keyring keyrings/response-envelope/keyring; do
      printf 'synthetic\n' >"$fixtures/$file"
    done
    prepare_pre_v1_signer_fixtures "$cert_root"
    ;;
esac
EOF
for lifecycle_case in success failure signal cleanup-failure both-fail keep missing-signer-ca; do
  case "$lifecycle_case" in
    success|keep) expected_status=0 ;;
    failure|both-fail) expected_status=37 ;;
    signal) expected_status=143 ;;
    cleanup-failure|missing-signer-ca) expected_status=1 ;;
  esac
  actual_status=0
  CI=true bash "$TEST_ROOT/proof-lifecycle.sh" "$ROOT_DIR" "$lifecycle_case" \
    >"$TEST_ROOT/lifecycle.out" 2>"$TEST_ROOT/lifecycle.err" || actual_status=$?
  [[ "$actual_status" == "$expected_status" ]]
  case "$lifecycle_case" in
    missing-signer-ca)
      grep -Fq "Retained pre-v1 signer fixtures are incomplete" "$TEST_ROOT/lifecycle.err"
      [[ ! -e "$marker_path" && ! -s "$FAKE_DOCKER_STATE/containers" ]]
      [[ "$(cat "$FAKE_DOCKER_STATE/compose-down-project")" == "$COMPOSE_PROJECT_NAME" ]]
      ;;
    cleanup-failure|both-fail|keep)
      [[ -e "$marker_path" && -e "$FAKE_DOCKER_STATE/containers" ]]
      run_owned_helper stop_run_owned_compose_project -f docker-compose.yml
      ;;
    *) [[ ! -e "$marker_path" && ! -s "$FAKE_DOCKER_STATE/containers" ]] ;;
  esac
done
# Execute the exact tag-image EXIT trap with an inert stopper. The real
# lifecycle gate must still decline unclaimed/explicitly retained projects.
sed -n '/^cleanup() {$/,/^}$/p' "$ROOT_DIR/dev-tools/verify-smoke-images.sh" >"$TEST_ROOT/tag-image-cleanup-function.sh"
cat >"$TEST_ROOT/tag-image-cleanup.sh" <<'EOF'
#!/usr/bin/env bash
set -euo pipefail
source "$1"
source "$2/tag-image-cleanup-function.sh"
mode="$3"
COMPOSE_CONFIG_FILE=
COMPOSE_START_ATTEMPTED=false
DOCKER_ENV_FILE="$2/mock-docker-env"
ROOT_ENV_FILE="$2/mock-root-env"
ROOT_ENV_BACKUP=
FIREMUD_SMOKE_PROOF_CLAIMED=true
FIREMUD_SMOKE_KEEP_RUNNING=false
FIREMUD_SMOKE_RUNTIME_DIGESTS=
stop_run_owned_compose_project() { printf 'ordinary\n' >"$2"; }
stop_run_owned_mtls_compose_project() {
  [[ -z "${FIREMUD_PRE_V1_SIGNER_FIXTURES:-}" ]] || return 91
  printf 'config-only\n' >"$2"
}
COMPOSE_FILES=(-f "$2/tag-image-stopper")
unset FIREMUD_PRE_V1_SIGNER_FIXTURES
case "$mode" in
  digest) FIREMUD_SMOKE_RUNTIME_DIGESTS=synthetic-digest-set ;;
  early) : ;;
  unclaimed) FIREMUD_SMOKE_PROOF_CLAIMED=false ;;
  keep) FIREMUD_SMOKE_KEEP_RUNNING=true ;;
esac
trap cleanup EXIT
exit 37
EOF
for image_cleanup_case in tag digest early unclaimed keep; do
  rm -f "$TEST_ROOT/tag-image-stopper"
  image_cleanup_status=0
  bash "$TEST_ROOT/tag-image-cleanup.sh" "$RUN_OWNED_COMPOSE_HELPER" "$TEST_ROOT" "$image_cleanup_case" ||
    image_cleanup_status=$?
  [[ "$image_cleanup_status" == 37 ]]
  case "$image_cleanup_case" in
    tag|early) [[ "$(cat "$TEST_ROOT/tag-image-stopper")" == config-only ]] ;;
    digest) [[ "$(cat "$TEST_ROOT/tag-image-stopper")" == ordinary ]] ;;
    unclaimed|keep) [[ ! -e "$TEST_ROOT/tag-image-stopper" ]] ;;
  esac
done

echo "smoke proof lifecycle contract checks passed"
