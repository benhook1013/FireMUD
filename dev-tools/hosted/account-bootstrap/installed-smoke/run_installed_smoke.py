"""Run the normal held-LOGIN Smoke checks using a fresh credential-free Kind scope."""

import argparse
import fcntl
import json
import os
import re
import secrets
import shutil
import signal
import stat
import subprocess
import sys
import tarfile
import time
from contextlib import ExitStack, contextmanager, redirect_stdout
from functools import partial
from io import StringIO
from pathlib import Path
from tempfile import NamedTemporaryFile
from uuid import UUID

HERE = Path(__file__).resolve().parent
WORKLOADS = (
    "account-service",
    "automation-scripting-service",
    "entity-management-service",
    "game-design-service",
    "game-session-service",
    "social-groups-service",
    "spring-cloud-gateway",
    "tcp-proxy-service",
    "world-management-service",
)
_POD_BUDGET = 170
_SUCCESS_REPORT_SECONDS = 60
_DOCKER = ("docker", "--host", "unix:///var/run/docker.sock")
_FIXTURE_WS_PATH = "/ws/game/run-owned-fixture"
# Every owner the real LOGIN, PLAY and LOOK proof needs. Local runs and CI select it with --transport.
_PLAY_SETTINGS = {
    "FIREMUD_SMOKE_INSTALLED_ISSUER_BOOTSTRAP": "true",
    "FIREMUD_SMOKE_INSTALLED_ACTOR_ASSIGNMENT": "true",
    "FIREMUD_SMOKE_INSTALLED_CANONICAL_ENTITLEMENT_PROOF": "true",
    "FIREMUD_SMOKE_INSTALLED_INITIAL_ACCOUNT_BARRIER": "true",
    "FIREMUD_SMOKE_INSTALLED_ORIGINAL_NEW_PROVISIONAL": "true",
    "FIREMUD_SMOKE_INSTALLED_ACCOUNT_CAPACITY_BIRTH_ENABLED": "true",
    "FIREMUD_SMOKE_INSTALLED_CANONICAL_LOOK": "true",
    "FIREMUD_SMOKE_INSTALLED_ORIGINAL_NEW_FINAL": "true",
    "FIREMUD_SMOKE_INSTALLED_ACCOUNT_CAPACITY_MAX_REFUSALS": "8",
    "FIREMUD_SMOKE_INSTALLED_ACCOUNT_CAPACITY_REQUIRED_HEADROOM": "1",
}


def read_json(path):
    return json.loads(path.read_bytes())


def write_json(path, value):
    path.write_text(json.dumps(value, sort_keys=True) + "\n", encoding="utf-8")


def wait_for(check, seconds, description):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        value = check()
        if value:
            return value
        time.sleep(2)
    raise RuntimeError(f"Installed Smoke timed out while waiting for {description}")


def local_backing_image(source, tag):
    cached = subprocess.run(
        (*_DOCKER, "image", "inspect", source, "--format", "{{.Id}}"),
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
        check=False,
        timeout=12,
    )
    if cached.returncode:
        subprocess.run((*_DOCKER, "pull", source), check=True, timeout=110, stdout=subprocess.DEVNULL)
    subprocess.run((*_DOCKER, "tag", source, tag), check=True, timeout=15)
    return subprocess.check_output(
        (*_DOCKER, "image", "inspect", tag, "--format", "{{.Id}}"),
        text=True,
        timeout=12,
    ).strip()


def runtime_image_tag(tag, service):
    return f"ghcr.io/benhook1013/{service}:{tag}"


def pods_ready(scope, *objects):
    for resource in objects:
        if resource.startswith("deployment/"):
            readiness = ("rollout", "status", resource)
        else:
            readiness = ("wait", "--for=condition=Ready", resource)
        subprocess.run(
            scope.kubectl(*readiness, f"--timeout={_POD_BUDGET}s"),
            check=True,
            timeout=_POD_BUDGET + 12,
            stdout=subprocess.DEVNULL,
        )


def require_installed_game_design_ready(scope):
    name = "game-design-service"
    try:
        pods_ready(scope, f"deployment/{name}")
    except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
        def read_items(*args):
            raw = subprocess.check_output(
                scope.kubectl("get", *args, "-o", "json"), timeout=8, stderr=subprocess.DEVNULL
            )
            return json.loads(raw)["items"]

        try:
            pods = read_items("pods", "-l", f"firemud.dev/workload={name}")
            pods = [
                pod for pod in pods
                if pod["spec"].get("nodeName") == scope.node and pod["spec"].get("serviceAccountName") == name
            ]
            if not pods:
                print("Game Design startup: no staged Pod observed", file=sys.stderr)
            for pod in pods[:3]:
                status = pod.get("status", {})
                phase = status.get("phase")
                if phase not in ("Pending", "Running", "Succeeded", "Failed", "Unknown"):
                    phase = "Unknown"
                print(f"Game Design startup: Pod phase={phase}", file=sys.stderr)
                for container in status.get("containerStatuses", []):
                    if container["name"] != name:
                        continue
                    fields = []
                    for history in ("state", "lastState"):
                        for state in ("waiting", "running", "terminated"):
                            if state not in container.get(history, {}):
                                continue
                            detail = container[history][state]
                            fields.append(f"{history}={state}")
                            reason = detail.get("reason")
                            if reason in (
                                "ContainerCreating", "PodInitializing", "CrashLoopBackOff",
                                "ErrImagePull", "ImagePullBackOff", "ErrImageNeverPull",
                                "CreateContainerConfigError", "CreateContainerError",
                                "RunContainerError", "OOMKilled", "Error", "Completed", "ContainerCannotRun",
                            ):
                                fields.append(f"reason={reason}")
                            exit_code = detail.get("exitCode")
                            if type(exit_code) is int and 0 <= exit_code <= 255:
                                fields.append(f"exit={exit_code}")
                    restarts = container.get("restartCount")
                    if type(restarts) is int and 0 <= restarts <= 2**31 - 1:
                        fields.append(f"restarts={restarts}")
                    print("Game Design startup: " + " ".join(fields), file=sys.stderr)

            backing = ("postgres", "redis-cache", "redis-coord")
            slices = read_items("endpointslices", "-l", f"kubernetes.io/service-name in ({','.join(backing)})")
            ready = {
                item["metadata"]["labels"].get("kubernetes.io/service-name")
                for item in slices
                if any(endpoint.get("conditions", {}).get("ready") is True for endpoint in item.get("endpoints", []))
            }
            for service in backing:
                if service not in ready:
                    print(f"Game Design startup: {service} has no ready endpoint", file=sys.stderr)
        except (OSError, subprocess.SubprocessError, ValueError, KeyError, TypeError, AttributeError):
            print("Game Design startup diagnostics unavailable", file=sys.stderr)
        raise


def require_installed_world_ready(scope, staged):
    name = staged["metadata"]["name"]
    uid = staged["metadata"]["uid"]

    def read_world():
        current = json.loads(subprocess.check_output(scope.kubectl("get", "pod", name, "-o", "json"), timeout=12))
        if (
            current["metadata"]["uid"] != uid
            or current["metadata"].get("deletionTimestamp")
            or current["spec"]["nodeName"] != scope.node
            or current["spec"]["containers"] != staged["spec"]["containers"]
        ):
            raise RuntimeError("The staged World Pod changed before readiness")
        return current

    try:
        pods_ready(scope, f"pod/{name}")
    except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
        world = read_world()
        status = world["status"]
        states = [container["state"] for container in status.get("containerStatuses", [])]
        reasons = [
            state[condition]["reason"]
            for state in states
            for condition in ("waiting", "terminated")
            if re.fullmatch(r"[A-Za-z]{1,48}", state.get(condition, {}).get("reason", ""))
        ]
        print(
            f"Pinned World Pod phase: {status['phase']}; container states: {[sorted(s) for s in states]}; reasons: {reasons}",
            file=sys.stderr,
        )
        events = json.loads(
            subprocess.check_output(
                scope.kubectl("get", "events", "--field-selector", f"involvedObject.uid={uid}", "-o", "json"),
                timeout=12,
            )
        )
        # Retain standard kubelet reasons and known mount hints without raw event messages.
        details = (
            "world-installation-hold",
            "authored-world-source",
            "read-only file system",
            "permission denied",
            "no such file or directory",
            "not a directory",
            "not present",
            "no space left on device",
            "context deadline exceeded",
        )
        for event in events["items"]:
            if event["type"] == "Warning" and re.fullmatch(r"[A-Za-z]{1,48}", event["reason"]):
                matched = [detail for detail in details if detail in event["message"].lower()]
                print(f"Pinned World Pod warning {event['reason']}: {', '.join(matched)}", file=sys.stderr)
        raise RuntimeError("The installed World Pod did not become ready") from None
    read_world()
    print("The exact installed World Pod is ready.", file=sys.stderr)


def stage_script(repo, root, name, *args, receipt=None, seconds=125):
    command = (sys.executable, str(HERE / name), str(repo), str(root), *args)
    if receipt:
        with (root / receipt).open("wb") as log:
            subprocess.run(command, check=True, timeout=seconds, stdout=log)
    else:
        subprocess.run(command, check=True, timeout=seconds, stdout=subprocess.DEVNULL)


def install_materializer(repo, scope, head, install_smoke_image):
    root = scope.root
    image = f"{scope.name}-signer-materializer:{head[:12]}"
    context = root / "materializer-image"
    context.mkdir(mode=0o700, exist_ok=True)
    shutil.copytree(repo / "protos", context / "protos", dirs_exist_ok=True)
    (context / "materializer.py").write_bytes(
        (repo / "dev-tools/smoke/pre-v1-jwt-materializer-standin.py").read_bytes()
    )
    (context / "Dockerfile").write_text(
        "FROM python:3.12-slim@sha256:31a416db24bd8ade7dac5fd5999ba6c234d7fa79d4add8781e95f41b187f4c9a\n"
        "RUN pip install --disable-pip-version-check --no-cache-dir grpcio==1.68.1 "
        "grpcio-tools==1.68.1 cryptography==44.0.0\n"
        "COPY protos /protos\n"
        "COPY materializer.py /materializer.py\n"
        "COPY deliver-readiness.py /deliver-readiness.py\n"
        'ENTRYPOINT ["python3", "/materializer.py"]\n',
        encoding="utf-8",
    )
    (context / "deliver-readiness.py").write_bytes((HERE / "kind_smoke_signer_delivery.py").read_bytes())
    subprocess.run(
        (
            *_DOCKER,
            "buildx",
            "build",
            "--load",
            "--provenance=false",
            "-t",
            image,
            str(context),
        ),
        check=True,
        timeout=190,
        stdout=subprocess.DEVNULL,
    )
    pin = install_smoke_image(scope, image, head)
    write_json(root / "signer-materializer-image.json", {"localRef": image, **pin})


def capture_signer_plan(scope):
    sql = (
        "BEGIN READ ONLY; SELECT row_to_json(p) FROM (SELECT rotation_operation_id AS operation_id,"
        " not_before_epoch_seconds, expires_at_epoch_seconds, validator_inventory_complete"
        " FROM account_service.account_jwt_readiness_probe_plans"
        " ORDER BY created_at DESC LIMIT 1) p; COMMIT;"
    )
    output = subprocess.check_output(
        scope.kubectl(
            "exec",
            "postgres",
            "--",
            "psql",
            "-XqAt",
            "-v",
            "ON_ERROR_STOP=1",
            "-U",
            "postgres",
            "-d",
            "account_service",
            "-c",
            sql,
        ),
        text=True,
        timeout=12,
    ).strip()
    return json.loads(output) if output else None


def fixture_websocket_probe(scope, gs, plan, *, timeout, cap_timeout=None, **checks):
    import ssl

    import smoke_common as smoke
    import websocket
    from kind_smoke_scope import port_forward

    keys = scope.root / "keys"
    identity = keys / "firemud-play-websocket-smoke"
    with port_forward(scope, gs, 8444, cap_timeout=cap_timeout) as active, redirect_stdout(StringIO()):
        try:
            return smoke.run_websocket_smoke_session(
                lambda: websocket.create_connection(
                    f"wss://127.0.0.1:{active.port}{_FIXTURE_WS_PATH}",
                    timeout=timeout if cap_timeout is None else cap_timeout(timeout),
                    http_no_proxy=["127.0.0.1"],
                    sslopt={
                        "ca_certs": str(keys / "ca.crt"),
                        "certfile": str(identity / "tls.crt"),
                        "keyfile": str(identity / "tls.key"),
                        "cert_reqs": ssl.CERT_REQUIRED,
                        "server_hostname": "game-session-service",
                        "check_hostname": True,
                    },
                ),
                plan,
                timeout,
                cap_timeout=cap_timeout,
                **checks,
            )
        except websocket.WebSocketException:
            raise smoke.ProbeOperationalFailure("Installed fixture WebSocket transport failed") from None


def diagnose_before_first_open(scope, gs):
    """Observe the ordinary empty world menu over the run's authenticated transport."""
    import smoke_common as smoke

    result = fixture_websocket_probe(scope, gs, [("WORLDS", ["OK WORLDS"], "WORLDS")], timeout=10)
    smoke.require_unopened_worlds_response(result)
    source = read_json(scope.root / "authored-source-owner-receipt.json")["sourceEvidence"]
    return {"world": f"{source['tenantSlug']}/{source['worldSlug']}", "websocketPodUid": gs.uid}


def report_installed_fixture_command(scope, gs, deadline_seconds):
    """Print the player's step times and any refusal, on success too, so a shrinking margin is visible."""
    from kind_smoke_scope import RetainedPod

    signature = re.compile(
        r"(?:Installed fixture command unavailable command=[A-Z_]+ type=[A-Za-z0-9_]+"
        r" origin=(?:net\.firedevops\.firemud\.[A-Za-z0-9_.$<>]+:-?[0-9]+|unavailable)"
        r"(?: sqlState=(?:[0-9A-Z]{5}|unavailable))?"
        r"|Installed INITIAL Account observation transport failed reason="
        r"(?:REQUEST_EXPIRED|SOCKET_OPEN|SOCKET_METADATA|SOCKET_CONNECT|PEER_CREDENTIAL"
        r"|REQUEST_ENCODING|REQUEST_WRITE|RESPONSE_READ|RESPONSE_EOF|RESPONSE_ENVELOPE)"
        r"(?: deadlineExpired=(?:true|false))?"
        r"|Installed fixture initial Account barrier was refused reason="
        r"(?:ORIGINAL_ATTEMPT_MISMATCH|INITIAL_TARGET_ABSENT|SOURCE_CONTROL_UNAVAILABLE"
        r"|TARGET_NEVER_DISPATCHED|REMOTE_OUTCOME_UNCERTAIN|PHYSICAL_VALUE_MISSING_OR_CONFLICTING"
        r"|PROTECTED_OBSERVATION_UNAVAILABLE|CURRENT_CONTROL_CHANGED)"
        r"|Installed fixture original NEW issuer registration verified"
        r"|Installed fixture original NEW lease received"
        r"|Installed fixture original NEW (?:account index|provisional candidate|region bridge) verified elapsed_ms=[0-9]{1,8}"
        r"|Installed fixture original NEW lease committed elapsed_ms=[0-9]{1,8}"
        r"|Installed fixture original NEW region prepared elapsed_ms=[0-9]{1,8}"
        r"|Installed fixture original NEW final admission verified elapsed_ms=[0-9]{1,8} lease_remaining_ms=-?[0-9]{1,8}"
        r"|Installed fixture original NEW closing owner checks passed elapsed_ms=[0-9]{1,8}"
        r"|Installed fixture original NEW final step attempt=[12] step=[a-z_]{1,32}"
        r" step_ms=[0-9]{1,8} elapsed_ms=[0-9]{1,8}"
        r"|Installed fixture original NEW final attempt=[12] outcome=(?:complete|failed)"
        r" since_last_step_ms=[0-9]{1,8} elapsed_ms=[0-9]{1,8} cpu_throttled_ms=[0-9]{1,8}"
        r" load_average=-?[0-9]{1,4}\.[0-9]{1,17} causes=[A-Za-z0-9_$@:,<\[\]]{1,2048})$"
    )
    create_failure = re.compile(
        r"Initial Account OPEN create attempt did not complete originalRequestId=[0-9a-f-]{36}"
        r" initializerId=[0-9a-f-]{36} failureType=([A-Za-z][A-Za-z0-9_.$]{0,127})$"
    )
    def read_diagnostic_pod():
        try:
            return RetainedPod.read(scope, gs.name, cap_timeout=deadline_seconds)
        except (KeyError, TypeError, AttributeError) as invalid:
            raise ValueError("Malformed installed diagnostic Pod readback") from invalid

    try:
        if read_diagnostic_pod() != gs:
            return
        logs = subprocess.check_output(
            scope.kubectl("logs", f"pod/{gs.name}", "--since=140s", "--tail=2000"),
            text=True, timeout=deadline_seconds(4), stderr=subprocess.DEVNULL,
        )
        if read_diagnostic_pod() != gs:
            return
        matches = []
        for line in logs.splitlines():
            if match := signature.search(line):
                matches.append(match[0])
            elif match := create_failure.search(line):
                matches.append(f"Installed fixture initial Account OPEN create failureType={match[1]}")
        for diagnostic in matches[-40:]:
            print(diagnostic, file=sys.stderr)
    except (OSError, RuntimeError, subprocess.SubprocessError, ValueError):
        print("Installed fixture command diagnostics unavailable.", file=sys.stderr)


def prove_installed_positive_player(scope, proxy, gs, selector, transport, deadline_seconds):
    """Collect an exact successful command receipt from one fresh, real player transport."""
    import smoke_common as smoke
    from installed_kind_held_edge_proof import (
        POSITIVE_PLAYER_COMMAND_BUDGETS,
        PodIdentity,
        prove_open_telnet,
    )
    from kind_play_check_window import read_passed_play_window
    from kind_smoke_ingress import TELNET_HOSTNAME

    expected_labels = ["LOGIN", "WORLDS", "REALMS", "JOIN", "PLAY", "LOOK"]
    rounds = []

    def observe_step(label, outcome, elapsed_ms):
        print(f"Installed {transport} player step={label} outcome={outcome} elapsed_ms={elapsed_ms}", file=sys.stderr)

    try:
        if transport == "telnet":
            prove_open_telnet(
                kubeconfig=scope.kubeconfig,
                context=f"kind-{scope.name}",
                tcp_proxy=PodIdentity(proxy.name, proxy.uid, proxy.container_id),
                telnet_ca_file=scope.root / "keys/ca.crt",
                telnet_hostname=TELNET_HOSTNAME,
                selector=selector,
                username="demo@example.com",
                password="swordfish",
                cap_timeout=deadline_seconds,
                step_results=rounds,
                step_observer=observe_step,
            )
            receiver = proxy
        elif transport == "websocket":
            plan = smoke.canonical_fixture_play_steps(
                "demo@example.com", "swordfish", selector, "OK WORLDS", "OK LOGIN", "OK PLAY", "OK LOOK",
            )[1:]
            plan = [
                (line, [*expected, selector] if label == "WORLDS" else expected, label,
                 POSITIVE_PLAYER_COMMAND_BUDGETS.get(label, timing[0] if timing else None))
                for line, expected, label, *timing in plan
            ]
            fixture_websocket_probe(
                scope, gs, plan, timeout=20, cap_timeout=deadline_seconds, step_results=rounds,
                step_observer=observe_step,
            )
            receiver = gs
        else:
            raise ValueError("Installed positive player proof requires Telnet or WebSocket")
    except (ValueError, RuntimeError, OSError):
        completed = [step["label"] for step in rounds]
        if transport in {"telnet", "websocket"}:
            print(
                f"Installed {transport} failed after {', '.join(completed) or 'no commands'}."
                f" Next expected command: {next(iter(expected_labels[len(completed):]), 'none')}.",
                file=sys.stderr,
            )
            report_installed_fixture_command(scope, gs, deadline_seconds)
        raise
    if [step["label"] for step in rounds] != expected_labels:
        raise ValueError("Installed player command receipt is incomplete")
    for step in rounds:
        lines = [line.split(maxsplit=2)[:2] for line in step["response"].splitlines()]
        if ["OK", step["label"]] not in lines or any(line and line[0] == "ERROR" for line in lines):
            raise ValueError(f"Installed {transport} did not complete {step['label']}")
    if not smoke.fixture_worlds_response_contains_selector(rounds[1]["response"], selector):
        raise ValueError("Installed player did not discover the exact authored fixture")
    write_json(scope.root / f"positive-{transport}-player-receipt.json", {
        "world": selector, "transport": transport, "receiverPodUid": receiver.uid, "steps": expected_labels,
        "ownerChecks": read_passed_play_window(scope.root),
    })
    print(f"Installed {transport} verified {' → '.join(expected_labels)}.", file=sys.stderr)
    # The report reads the cluster three times. The World receiver still has to finish in the same
    # window, so a passed proof reports only when there is ample time left.
    if deadline_seconds(_SUCCESS_REPORT_SECONDS) == _SUCCESS_REPORT_SECONDS:
        report_installed_fixture_command(scope, gs, deadline_seconds)


def prove_held_clients(scope, gateway, proxy, gs, serve_initial_account=None, serve_final_region=None):
    import smoke_common as smoke
    from installed_kind_held_edge_proof import PodIdentity, prove_held_edges
    from kind_serial_hold import post_open_read_seconds
    from kind_smoke_ingress import TELNET_HOSTNAME

    issuer_required = os.environ.get("FIREMUD_SMOKE_INSTALLED_ISSUER_BOOTSTRAP") == "true"
    initial_required = os.environ.get("FIREMUD_SMOKE_INSTALLED_INITIAL_ACCOUNT_BARRIER") == "true"
    original_new_required = os.environ.get("FIREMUD_SMOKE_INSTALLED_ORIGINAL_NEW_PROVISIONAL") == "true"
    final_required = os.environ.get("FIREMUD_SMOKE_INSTALLED_ORIGINAL_NEW_FINAL") == "true"
    if final_required and (not original_new_required or serve_final_region is None):
        raise ValueError("Installed final admission needs live provisional and region owners")
    if original_new_required and not initial_required:
        raise ValueError("Installed provisional admission requires the INITIAL Account owner")

    def prove_issuer_open():
        from kind_installed_issuer_hold import ISSUER_EXCHANGE_SECONDS
        from kind_installed_issuer_storage import read_committed_issuer

        issuer = wait_for(
            lambda: read_committed_issuer(scope, post_open_read_seconds(12)),
            post_open_read_seconds(ISSUER_EXCHANGE_SECONDS),
            "the completed exact run-owned issuer OPEN",
        )
        write_json(scope.root / "installed-issuer-open-receipt.json", issuer)
        print("Installed run-owned issuer completion and matching physical partition readback verified.", file=sys.stderr)

    if initial_required:
        if not issuer_required:
            raise ValueError("INITIAL Account observation needs an open installed issuer")
        prove_issuer_open()

    # This read phase uses its existing independent bounded transport.
    post_open_read_seconds(10)
    keys = scope.root / "keys"
    if not final_required:
        held_edges = prove_held_edges(
            kubeconfig=scope.kubeconfig,
            context=f"kind-{scope.name}",
            gateway=PodIdentity(gateway.name, gateway.uid, gateway.container_id),
            tcp_proxy=PodIdentity(proxy.name, proxy.uid, proxy.container_id),
            telnet_ca_file=keys / "ca.crt",
            telnet_hostname=TELNET_HOSTNAME,
            cap_timeout=post_open_read_seconds,
        )
        post_open_read_seconds(20)
        write_json(
            scope.root / "held-edge-smoke-receipt.json",
            {"gatewayPodUid": gateway.uid, "tcpProxyPodUid": proxy.uid, "heldEdgeVerified": held_edges is not None},
        )
    source = read_json(scope.root / "authored-source-owner-receipt.json")["sourceEvidence"]
    selector = f"{source['tenantSlug']}/{source['worldSlug']}"
    actor_grant = None
    if os.environ.get("FIREMUD_SMOKE_INSTALLED_ACTOR_ASSIGNMENT") == "true":
        from kind_installed_actor_assignment import authorize_installed_fixture_actor

        actor_grant = authorize_installed_fixture_actor(
            scope, post_open_read_seconds, publish_intent=publish_cleanup_record,
        )
    if final_required:
        if actor_grant is None or serve_initial_account is None:
            raise ValueError("Installed positive player proof requires actual actor and INITIAL Account owners")
        selected_transport = os.environ.get("FIREMUD_SMOKE_INSTALLED_POSITIVE_TRANSPORT", "websocket")
        with serve_initial_account(scope, actor_grant), serve_final_region(scope, actor_grant):
            prove_installed_positive_player(scope, proxy, gs, selector, selected_transport, post_open_read_seconds)
        return
    # The authenticated route reports its canonical hold before the PLAY owner is enabled.
    plan = [
        ("WORLDS", ["OK WORLDS"], "WORLDS"),
        # One LOGIN must finish its repeated protected owner readbacks on the hosted runner.
        ("LOGIN demo@example.com swordfish", ["OK LOGIN"], "LOGIN", 100),
    ]
    if actor_grant:
        plan.extend([
            ("WORLDS", ["OK WORLDS"], "WORLDS"),
            (f"REALMS {selector}", ["OK REALMS"], "REALMS"),
            (f"JOIN {selector}", ["OK JOIN"], "JOIN", 65),
        ])
    entitlement_proof_enabled = os.environ.get("FIREMUD_SMOKE_INSTALLED_CANONICAL_ENTITLEMENT_PROOF") == "true"
    if entitlement_proof_enabled and actor_grant is None:
        raise ValueError("Installed entitlement proof requires the current actor scope")
    if initial_required and not entitlement_proof_enabled:
        raise ValueError("Installed INITIAL proof requires verified Account entitlement")
    play_message = (
        "Canonical admission pending after verified Account entitlement"
        if entitlement_proof_enabled else "Canonical gameplay admission unavailable"
    )
    if initial_required:
        play_message = "Canonical admission pending after verified initial Account barrier"
    if original_new_required:
        play_message = "Canonical admission pending after verified provisional candidate"
    play_response = f"ERROR ADMISSION_UNAVAILABLE {play_message}"
    play_timeout = 110 if original_new_required else (65 if initial_required else 20)
    plan.append((f"PLAY {selector}", ["ERROR ADMISSION_UNAVAILABLE"], "PLAY", play_timeout))
    rounds = []
    with ExitStack() as context:
        initial_observer = None
        if initial_required:
            if actor_grant is None or serve_initial_account is None:
                raise ValueError("INITIAL Account observation requires the current actor and issuer hold")
            initial_observer = context.enter_context(serve_initial_account(scope, actor_grant))
        try:
            fixture_websocket_probe(
                scope,
                gs,
                plan,
                timeout=20,
                cap_timeout=post_open_read_seconds,
                step_results=rounds,
                discovery_selector=selector,
                discovery_response_contains_selector=smoke.fixture_worlds_response_contains_selector,
            )
        except smoke.ProbeOperationalFailure:
            completed = [entry["label"] for entry in rounds]
            next_step = plan[len(completed)][2] if len(completed) < len(plan) else "transport-close"
            print(f"Installed WebSocket completed {','.join(completed) or 'none'}; failed at {next_step}.",
                  file=sys.stderr)
            raise
        post_open_read_seconds(20)
        if rounds[-1]["response"] != play_response:
            raise ValueError("Protected PLAY did not return its exact held admission refusal")
        if initial_observer is not None:
            write_json(scope.root / "installed-initial-account-barrier-receipt.json",
                       initial_observer.read_installation_receipt(post_open_read_seconds(8)))
    if actor_grant:
        from kind_installed_actor_assignment import read_installed_fixture_actor

        placement = read_installed_fixture_actor(scope, actor_grant, post_open_read_seconds)
        write_json(scope.root / "installed-actor-placement-receipt.json", placement)
        if original_new_required:
            from kind_initial_account_barrier_owner import read_installed_original_new_receipt

            write_json(scope.root / "installed-original-new-provisional-receipt.json",
                       read_installed_original_new_receipt(
                           scope, actor_grant, placement, post_open_read_seconds(8),
                       ))
    if entitlement_proof_enabled:
        write_json(scope.root / "installed-account-entitlement-receipt.json", {
            "world": selector, "gameSessionPodUid": gs.uid, "response": play_response,
        })
    print(
        "Installed held WebSocket proof: " + ", ".join(f"{entry['label']} {entry['latencyMs']}ms" for entry in rounds),
        file=sys.stderr,
    )
    write_json(
        scope.root / "held-player-smoke-receipt.json",
        {
            "world": selector,
            "websocketPodUid": gs.uid,
            "steps": [entry["command"].split()[0] for entry in rounds],
            "gatewayPodUid": gateway.uid,
            "tcpProxyPodUid": proxy.uid,
            "heldEdgeVerified": held_edges is not None,
        },
    )
    if issuer_required and not initial_required:
        # Discovery, LOGIN and JOIN exercise independent owners while the issuer bootstrap runs.
        prove_issuer_open()
    output = os.environ.get("GITHUB_OUTPUT")
    if output:
        with Path(output).open("a", encoding="utf-8") as stream:
            stream.write("held_play_phase=installed-first-open-held-refusal\n")


def pinned_postgres_source(compose):
    candidates = [
        line.strip().removeprefix("image: ")
        for line in compose.splitlines()
        if line.strip().startswith("image: postgres:")
    ]
    if len(candidates) != 1 or not re.fullmatch(r"postgres:(?:18|19)@sha256:[0-9a-f]{64}", candidates[0]):
        raise ValueError("Installed Smoke requires exactly one PostgreSQL 18 or 19 SHA-256 image pin in Compose")
    return candidates[0]


def retain_pre_open_logs(scope, *, budget_seconds=60):
    """Keep bounded Pod evidence in the private run directory before its cluster is deleted."""
    deadline = time.monotonic() + budget_seconds

    def read(*command):
        return subprocess.run(
            scope.kubectl(*command), check=False, timeout=max(0.1, min(12, deadline - time.monotonic())),
            stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
        ).stdout

    # Raw messages can contain run-owned credentials: never print them.
    descriptor = os.open(scope.root / "pre-open-pod-logs.txt", os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
    with os.fdopen(descriptor, "wb") as retained:
        retained.write(read("get", "pods", "-o", "wide"))
        for pod in read("get", "pods", "-o", "name").decode().splitlines():
            for history in ((), ("--previous",)):
                retained.write(f"\n== {pod} {' '.join(history)}\n".encode())
                retained.write(read("logs", pod, "--all-containers", "--tail=2000", "--limit-bytes=1048576", *history))


PRE_OPEN_CLEANUP_RECEIPT = "pre-open-cleanup-receipt.json"
PRE_OPEN_CLEANUP_INTENT = "pre-open-cleanup-intent.json"
PRE_OPEN_CLEANUP_VOLUME = "pre-open-cleanup-volume.json"
STOPPED_CLEANUP_RECEIPT = "stopped-cleanup-receipt.json"
STOPPED_CLEANUP_INTENT = "stopped-cleanup-intent.json"
STOPPED_CLEANUP_VOLUME = "stopped-cleanup-volume.json"
WORLD_TERMINATION_DISPATCH = "first-open-termination-dispatch.json"
ENTITY_PROOF_UNAVAILABLE = "entity-actor-proof-unavailable.json"
ABANDONED_INTENT = "abandoned-run-intent.json"


@contextmanager
def run_directory_lock(root):
    """Hold a run directory for its live runner, so recovery cannot act beneath it."""
    directory = os.open(root, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        try:
            fcntl.flock(directory, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            raise ValueError("This play run is still in use by another process") from None
        yield
    finally:
        os.close(directory)


class StartedOwnerWorkPending(ValueError):
    """Started owner work has no confirmed World termination, so its evidence must be kept."""


def require_no_started_owner_work(root):
    """Refuse before any pin or deletion, on a new or resumed disposal."""
    started = [name for name in (
        "entity-actor-state-intent.json", "actor-owner/capability.json", WORLD_TERMINATION_DISPATCH,
    ) if os.path.lexists(root / name)]
    if started and not os.path.lexists(root / "first-open-termination-receipt.json"):
        raise StartedOwnerWorkPending(
            "Disposal refused: owner work started (" + ", ".join(started)
            + ") but first-open-termination-receipt.json is missing. The cluster, volume and evidence are kept. "
            "For a local run, --abandon-run RUN_DIR RUN_ID saves the evidence and removes them."
        )


def dispose_stopped_run(scope, failure):
    """Dispose the exact fixture of a run that stopped after first OPEN without terminating World.

    Without started owner work, keeping the cluster only leaks it. Once an owner may have
    committed, the cluster is the only evidence of the outcome and is kept.
    The record proves disposal, never an authenticated termination.
    """
    try:
        require_no_started_owner_work(scope.root)
        owner = {"cluster": scope.name, "node": scope.node, "containerId": scope.container_id}
        opened, retained_scope = stopped_cleanup_context(scope.root, owner)
        if (retained_scope["nodeUid"] != scope.node_uid
                or retained_scope["namespaceUid"] != scope.namespace_uid):
            raise ValueError("Stopped cleanup differs from the live runner scope")
        publish_cleanup_record(
            scope.root / STOPPED_CLEANUP_INTENT,
            {"scope": retained_scope, "firstOpen": opened, "eligible": True},
        )
        try:
            retain_pre_open_logs(scope)
        except Exception as log_error:  # noqa: BLE001 - missing logs must not leave the cluster running
            failure.add_note(f"Stopped run Pod logs could not be fully retained ({type(log_error).__name__}).")
        complete_stopped_cleanup(scope.root)
    except StartedOwnerWorkPending as refusal:
        try:
            retain_pre_open_logs(scope)
        except Exception as log_error:  # noqa: BLE001 - the refusal must still be reported
            failure.add_note(f"Stopped run Pod logs could not be fully retained ({type(log_error).__name__}).")
        failure.add_note(str(refusal))
    except Exception as cleanup_error:  # noqa: BLE001 - retain the original qualification failure
        failure.add_note(f"Stopped run fixture disposal could not be confirmed ({type(cleanup_error).__name__}).")
    else:
        failure.add_note("The run stopped before World termination; its fixture was disposed.")


class PreOpenCleanup:
    """Dispose only the exact runner-owned scope before the World hold can publish."""

    def __init__(self, scope):
        self.scope = scope
        self.backing = None
        self.handed_off = False

    def __enter__(self):
        return self

    def handoff(self):
        # The hold may publish even if its call fails. Never infer sole ownership
        # from absent receipts after this boundary.
        self.handed_off = True

    def __exit__(self, _type, failure, _traceback):
        if failure is None or self.handed_off:
            return
        try:
            owner = {"cluster": self.scope.name, "node": self.scope.node, "containerId": self.scope.container_id}
            retained_scope = pre_open_cleanup_context(self.scope.root, owner)
            if (retained_scope["nodeUid"] != self.scope.node_uid
                    or retained_scope["namespaceUid"] != self.scope.namespace_uid):
                raise ValueError("Pre-OPEN cleanup differs from the live runner scope")
            intent = {"scope": retained_scope, "eligible": True}
            if self.backing is not None:
                # Retain the original backing identity without a live API read.
                intent["backingClusterUid"] = pre_open_backing_cluster_uid(
                    self.backing, self.scope.root, retained_scope,
                )
            # Eligibility is known only here, before handoff. Seal it before
            # interruptible diagnostics, scope reads or volume observation.
            publish_cleanup_record(self.scope.root / PRE_OPEN_CLEANUP_INTENT, intent)
            try:
                retain_pre_open_logs(self.scope)
            except Exception as log_error:  # noqa: BLE001 - missing logs must not leave the cluster running
                failure.add_note(f"Pre-OPEN Pod logs could not be fully retained ({type(log_error).__name__}).")
            complete_pre_open_cleanup(self.scope.root, live_backing=self.backing)
        except Exception as cleanup_error:  # noqa: BLE001 - retain the original qualification failure
            failure.add_note(f"Pre-OPEN fixture disposal could not be confirmed ({type(cleanup_error).__name__}).")
        else:
            failure.add_note("The runner-owned fixture was disposed before World owner hold.")


def stage_installed_postgres(repo, scope, backing, install_postgres):
    postgres_source = pinned_postgres_source((repo / "docker/docker-compose.yml").read_text())
    postgres_tag = f"{scope.name}-postgres:pinned"
    return install_postgres(backing, image_tag=postgres_tag, image_id=local_backing_image(postgres_source, postgres_tag))


def install_smoke_storage(scope, backing, head, *, image_tag, image_id, include_game_logic=False):
    from kind_coordination_tls import REDIS_IMAGE
    from kind_native_backing import install_coordination, install_postgres
    from kind_smoke_images import install_smoke_image
    from kind_smoke_ingress import install_cache
    from kind_smoke_legacy_migration import stage_game_session_migration

    coordination_ref = "docker.io/library/" + REDIS_IMAGE
    subprocess.run(
        (*backing.ctr, "images", "pull", "--platform", "linux/amd64", coordination_ref),
        check=True,
        timeout=130,
        stdout=subprocess.DEVNULL,
    )
    redis_digest = REDIS_IMAGE.rsplit("@", 1)[1]
    redis_canonical = f"docker.io/library/redis@{redis_digest}"
    redis_refs = subprocess.check_output((*backing.ctr, "images", "ls", "-q"), text=True, timeout=12).splitlines()
    if redis_canonical not in redis_refs:
        subprocess.run(
            (*backing.ctr, "images", "tag", coordination_ref, redis_canonical),
            check=True,
            timeout=12,
            stdout=subprocess.DEVNULL,
        )
    observer_password = secrets.token_hex(32)
    redis_installation = install_coordination(backing, migration_observer_password=observer_password)
    driver = install_smoke_image(scope, f"firemud-game-session-migration-driver:{head}", head)
    stage_migration = partial(stage_game_session_migration, scope, backing, redis_installation, observer_password, driver)
    install_postgres(
        backing, image_tag=image_tag, image_id=image_id, game_session_migration=stage_migration,
        include_game_logic=include_game_logic,
    )
    install_cache(scope, backing, coordination_ref)
    return redis_installation


def qualify_installed_smoke(repo, root, kind, node_image, tag, head):
    from kind_first_open_storage import provision_first_open_lifecycle_role
    from kind_native_backing import (
        KindBacking,
        enable_held_login_storage,
        install_world_backing,
        provision_restricted_first_open_role,
    )
    from kind_receiver_staging import InitialReceiverStage, receiver_staging_pin
    from kind_smoke_images import install_smoke_image
    from kind_smoke_ingress import initial_receiver_observation, install_held_ingress
    from kind_smoke_scope import create_installed_smoke_scope
    from native_owner_migrations import migrate_first_open_owners, migrate_game_logic_owner, migrate_observer_owners
    from stage_catalog_observers import stage_catalog_observers
    from stage_game_design import stage_game_design
    from stage_game_logic import stage_game_logic
    from stage_world import stage_world

    include_game_logic = os.environ.get("FIREMUD_SMOKE_INSTALLED_CANONICAL_LOOK") == "true"
    final_admission = os.environ.get("FIREMUD_SMOKE_INSTALLED_ORIGINAL_NEW_FINAL") == "true"
    include_actor_placement = os.environ.get("FIREMUD_SMOKE_INSTALLED_ACTOR_ASSIGNMENT") == "true"
    if include_game_logic and not include_actor_placement:
        raise ValueError("Installed LOOK requires the real actor placement owner")
    if final_admission and (
        not include_game_logic or os.environ.get("FIREMUD_SMOKE_INSTALLED_ORIGINAL_NEW_PROVISIONAL") != "true"
    ):
        raise ValueError("Installed final admission requires provisional storage and LOOK")
    if os.environ.get("FIREMUD_SMOKE_INSTALLED_ACCOUNT_CAPACITY_BIRTH_ENABLED") == "true":
        from kind_installed_issuer_layout import installed_account_capacity_policy

        installed_account_capacity_policy(os.environ)
    scope = create_installed_smoke_scope(root, kind, node_image)
    with run_directory_lock(scope.root), PreOpenCleanup(scope) as cleanup:
        anchor = subprocess.check_output(scope.kubectl("get", "namespace", "kube-system", "-o", "json"), timeout=12)
        backing = KindBacking(
            repo,
            root,
            cluster=scope.name,
            cluster_uid=json.loads(anchor)["metadata"]["uid"],
            namespace_uid=scope.namespace_uid,
            node_uid=scope.node_uid,
            docker_node_id=scope.container_id,
        )
        cleanup.backing = backing
        install_world_backing(scope=backing, world_hold=root / "world-hold", coordination_hold=root / "coordination-hold")
        storage = partial(install_smoke_storage, scope, head=head, include_game_logic=include_game_logic)
        redis_installation = stage_installed_postgres(repo, scope, backing, storage)

        migrate_first_open_owners(repo, root)
        migrate_observer_owners(repo, root)
        if include_game_logic:
            migrate_game_logic_owner(repo, root)
        provision_restricted_first_open_role(backing)
        # Actor placement follows a successful protected JOIN, even before FINAL is enabled.
        enable_held_login_storage(backing, positive_join=include_actor_placement)
        provision_first_open_lifecycle_role(backing)
        if os.environ.get("FIREMUD_SMOKE_INSTALLED_ISSUER_BOOTSTRAP") == "true":
            from kind_installed_issuer_storage import provision_issuer_storage

            provision_issuer_storage(backing)
        if os.environ.get("FIREMUD_SMOKE_INSTALLED_INITIAL_ACCOUNT_BARRIER") == "true":
            from kind_installed_initial_account_storage import provision_initial_account_storage

            provision_initial_account_storage(backing)
        if os.environ.get("FIREMUD_SMOKE_INSTALLED_ORIGINAL_NEW_PROVISIONAL") == "true":
            from kind_installed_original_new_storage import provision_original_new_storage

            provision_original_new_storage(backing)
        if final_admission:
            from kind_installed_final_admission_storage import provision_final_admission_storage

            provision_final_admission_storage(backing)
        stage_script(repo, root, "kind_smoke_owner_inputs.py", receipt="owner-inputs-receipt.json")
        (root / "catalog-request").write_text(__import__("uuid").uuid4().hex + "\n")
        images = {}
        workloads = (*WORKLOADS, "game-logic-service") if include_game_logic else WORKLOADS
        for service in workloads:
            pin = install_smoke_image(scope, runtime_image_tag(tag, service), head)
            key = {"world-management-service": "world", "game-session-service": "game-session"}.get(service, service)
            (root / key).mkdir(mode=0o700, exist_ok=True)
            write_json(root / key / "coherent-image-pin.json", pin)
            images[service] = pin
        install_materializer(repo, scope, head, install_smoke_image)

        stage_game_design(repo, root, head)
        require_installed_game_design_ready(scope)
        wait_for(
            lambda: (
                subprocess.run(
                    (*backing.dock, "test", "-s", "/var/lib/firemud-fixture/dev/authored-world-source/source-receipt.json"),
                    check=False,
                    timeout=8,
                    stdout=subprocess.DEVNULL,
                    stderr=subprocess.DEVNULL,
                ).returncode
                == 0
            ),
            45,
            "the authentic authored World receipt",
        )
        world = stage_world(repo, root, head)
        stage_catalog_observers(repo, root, head)
        if include_game_logic:
            stage_game_logic(backing, head)
        require_installed_world_ready(scope, world)
        install_held_ingress(repo, scope, backing, images)
        stage_script(repo, root, "kind_smoke_receivers.py", "apply")
        staged = {}
        for workload in ("account-service", "game-session-service"):
            stage = InitialReceiverStage(workload)
            stage_deadline = time.monotonic() + _POD_BUDGET
            deployment, pod = wait_for(
                lambda workload=workload, stage=stage, deadline=stage_deadline: initial_receiver_observation(
                    scope, workload, stage, deadline,
                ),
                _POD_BUDGET,
                f"the staged {workload} receiver",
            )
            staged[workload] = receiver_staging_pin(deployment, pod, workload)
        stage_script(repo, root, "kind_smoke_receivers.py", "qualify", json.dumps(staged))
        pods_ready(scope, "deployment/account-service")
        stage_script(repo, root, "kind_smoke_receivers.py", "materializer")

        def account_prepublished():
            snapshot = subprocess.check_output(
                scope.kubectl("get", "configmap", "jwt-jwks", "-o", "json"),
                timeout=10,
            )
            return bool(json.loads(json.loads(snapshot)["data"]["jwks.json"])["keys"])

        wait_for(account_prepublished, 90, "the real Account signer prepublication")
        stage_script(repo, root, "kind_smoke_receivers.py", "release-game-session", seconds=575)
        pods_ready(scope, "deployment/game-session-service")

        def matured_plan():
            try:
                plan = capture_signer_plan(scope)
            except subprocess.TimeoutExpired:
                print("Installed signer plan read timed out; waiting for fresh owner evidence.", file=sys.stderr)
                return False
            return (
                plan
                and plan["validator_inventory_complete"]
                and (plan["not_before_epoch_seconds"] <= time.time() < plan["expires_at_epoch_seconds"])
            )

        wait_for(matured_plan, 410, "Account's exact readiness plan and its cache-age interval")
        stage_script(repo, root, "kind_smoke_receivers.py", "deliver", seconds=150)
        finish_installed_smoke(
            repo, scope, backing, redis_installation, cleanup=cleanup,
            include_actor_placement=include_actor_placement, include_game_logic=include_game_logic,
        )


def finish_installed_smoke(
    repo, scope, backing, redis_installation, *, cleanup, include_actor_placement=False, include_game_logic=False,
):
    from kind_coordination_tls import REDIS_PORT
    from kind_live_coordination_owner import build_coordination_owner
    from kind_login_coordination_hold import private_coordination_socket
    from kind_serial_hold import parallel_current_reads, post_open_read_seconds
    from kind_smoke_ingress import selected_pod
    from kind_smoke_scope import RetainedPod, port_forward
    from kind_smoke_world_hold import hold_installed_world

    root = scope.root
    pods_ready(scope, "pod/account-jwt-materializer")
    gateway, proxy, gs = (
        RetainedPod.read(scope, selected_pod(scope, workload))
        for workload in ("spring-cloud-gateway", "tcp-proxy-service", "game-session-service")
    )
    terminal_receipt = root / "first-open-termination-receipt.json"
    # No World installation socket/admission is published by this invocation
    # until hold_installed_world below. The authenticated fixture receiver is
    # already ready and its current Pod is independently pinned on port-forward.
    # Optional diagnostics must never interrupt owner hold or cleanup.
    before_open = None
    if os.environ.get("FIREMUD_SMOKE_INSTALLED_ORIGINAL_NEW_FINAL") == "true":
        from installed_kind_held_edge_proof import PodIdentity, prove_held_edges
        from kind_smoke_ingress import TELNET_HOSTNAME

        held = prove_held_edges(
            kubeconfig=scope.kubeconfig,
            context=f"kind-{scope.name}",
            gateway=PodIdentity(gateway.name, gateway.uid, gateway.container_id),
            tcp_proxy=PodIdentity(proxy.name, proxy.uid, proxy.container_id),
            telnet_ca_file=root / "keys/ca.crt",
            telnet_hostname=TELNET_HOSTNAME,
        )
        write_json(root / "held-edge-smoke-receipt.json", {
            "gatewayPodUid": gateway.uid, "tcpProxyPodUid": proxy.uid, "heldEdgeVerified": held is not None,
        })
    try:
        if (root / "first-open-terminal-receipt.json").exists() or terminal_receipt.exists():
            raise ValueError("Installed Smoke was not observed before first OPEN")
        before_open = diagnose_before_first_open(scope, gs)
    except Exception as failure:  # noqa: BLE001 - a diagnostic cannot interrupt the owner lifecycle
        print(f"Unqualified before-first-OPEN diagnostic unavailable: {type(failure).__name__}", file=sys.stderr)
    try:
        with ExitStack() as context:
            primary = context.enter_context(port_forward(scope, RetainedPod.read(scope, "redis-coord"), REDIS_PORT))
            replica = context.enter_context(port_forward(scope, RetainedPod.read(scope, "redis-coord-replica"), REDIS_PORT))
            coordination = context.enter_context(
                private_coordination_socket(root / "coordination-hold/coordination.sock")
            )

            def bind_coordination(custody, digest, fence, identities, volumes):
                [policy, _] = fence
                policy_identity, binding_identity = identities
                migration = read_json(root / "postgres-installation-receipt.json")["gameSessionMigration"]
                if migration["legacyDisposition"] != "VERIFIED":
                    raise ValueError("Installed runtime requires the verified Game Session migration")

                custody.require_current()

                def require_exclusion():
                    # The custody hold revalidates World on each exchange before reading
                    # Coordination. Keep the Redis transport pins current independently.
                    parallel_current_reads(
                        primary=lambda: primary.require_current(scope, cap_timeout=post_open_read_seconds),
                        replica=lambda: replica.require_current(scope, cap_timeout=post_open_read_seconds),
                    )

                return build_coordination_owner(
                    backing,
                    redis_installation,
                    installation_digest=digest,
                    fence_name=policy["metadata"]["name"],
                    fence_policy_identity=policy_identity,
                    fence_binding_identity=binding_identity,
                    fenced_volumes=volumes,
                    primary_forward_port=primary.port,
                    replica_forward_port=replica.port,
                    require_exclusion=require_exclusion,
                    migration_redis_run_id=migration["redisRunId"],
                )

            def check_clients(_, serve_initial_account=None, serve_final_region=None):
                if serve_initial_account is None:
                    return prove_held_clients(scope, gateway, proxy, gs)
                return prove_held_clients(scope, gateway, proxy, gs, serve_initial_account, serve_final_region)

            hold_installed_world(
                repo,
                root,
                before_publication=cleanup.handoff,
                coordination_endpoint=coordination,
                coordinate=bind_coordination,
                held_login_storage=True,
                issuer_backing=backing,
                include_actor_placement=include_actor_placement,
                include_game_logic=include_game_logic,
                after_terminal=check_clients,
            )
    finally:
        if terminal_receipt.is_file():
            active_failure = sys.exc_info()[0] is not None
            try:
                complete_cleanup(root, live_scope=scope)
            except PlacementCleanupPending:
                # Preserve backing for independent owner proof/recovery. Do not mask the
                # original placement verification failure with a cleanup-only failure.
                print("Installed World placement cleanup proof pending; retaining exact backing.", file=sys.stderr)
                if not active_failure:
                    raise
            except EntityProofUnavailable as unavailable:
                print(unavailable, file=sys.stderr)
                if not active_failure:
                    raise
            else:
                if before_open is not None:
                    print(
                        "Unqualified installed before-first-OPEN diagnostic: "
                        + json.dumps({**before_open, "fixture": scope.name, "cleanup": "authenticated"}, sort_keys=True),
                        file=sys.stderr,
                    )
        elif (root / "first-open-terminal-receipt.json").exists() and (failure := sys.exc_info()[1]) is not None:
            dispose_stopped_run(scope, failure)


def read_cleanup_record(path):
    with os.fdopen(os.open(path, os.O_RDONLY | os.O_NOFOLLOW), "rb") as source:
        metadata = os.fstat(source.fileno())
        if (
            not stat.S_ISREG(metadata.st_mode)
            or stat.S_IMODE(metadata.st_mode) != 0o600
            or metadata.st_uid != os.geteuid()
        ):
            raise ValueError("Installed Smoke cleanup needs a private owner record")
        data = source.read(16385)
    if len(data) > 16384:
        raise ValueError("Installed Smoke cleanup owner record exceeds its bound")
    return json.loads(data)


def publish_cleanup_record(path, record):
    with NamedTemporaryFile(dir=path.parent) as pending:
        pending.write((json.dumps(record, sort_keys=True) + "\n").encode())
        pending.flush()
        os.fsync(pending.fileno())
        try:
            os.link(pending.name, path, follow_symlinks=False)
        except FileExistsError:
            if read_cleanup_record(path) != record:
                raise ValueError("Installed Smoke cleanup owner record changed") from None
    directory = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        os.fsync(directory)
    finally:
        os.close(directory)


class PlacementCleanupPending(ValueError):
    """Logical termination is retained but physical disposal is not yet authorized."""


class EntityProofUnavailable(ValueError):
    """The terminated fixture was disposed, but its Entity proof was never obtained. The run fails."""


def cleanup_owner(root, *, allow_legacy_disposed_verification=False, entity_proof_pending=False):
    directory = root.lstat()
    if (
        root.resolve() != root
        or not stat.S_ISDIR(directory.st_mode)
        or stat.S_IMODE(directory.st_mode) != 0o700
        or directory.st_uid != os.geteuid()
    ):
        raise ValueError("Installed Smoke cleanup needs the private run directory")
    scope = read_cleanup_record(root / "scope.json")
    opened = read_cleanup_record(root / "first-open-terminal-receipt.json")
    terminal = read_cleanup_record(root / "first-open-termination-receipt.json")
    fields = {"operation", "artifactDigest", "fixture", "outcome"}
    if (
        set(scope) != {"cluster", "directory", "node", "containerId", "nodeUid", "namespaceUid"}
        or not re.fullmatch(r"firemud-play-[0-9a-f]{8}", scope["cluster"])
        or scope["directory"] != str(root)
        or scope["node"] != scope["cluster"] + "-control-plane"
        or not re.fullmatch(r"[0-9a-f]{64}", scope["containerId"])
        or set(opened) != fields
        or set(terminal) not in (fields, fields | {"placementCleanupRequired"})
        or opened["fixture"] != scope["cluster"]
        or terminal["fixture"] != scope["cluster"]
        or opened["outcome"] != "committed"
        or terminal["outcome"] != "terminated"
        or not re.fullmatch(r"sha256:[0-9a-f]{64}", opened["artifactDigest"])
        or terminal["artifactDigest"] != opened["artifactDigest"]
        or opened["operation"] == terminal["operation"]
        or any(
            str(UUID(value)) != value or not UUID(value).int
            for value in (scope["nodeUid"], scope["namespaceUid"], opened["operation"], terminal["operation"])
        )
        or scope["nodeUid"] == scope["namespaceUid"]
    ):
        raise ValueError("Installed Smoke lost its exact authenticated termination or owner scope")
    if os.path.lexists(root / WORLD_TERMINATION_DISPATCH) and read_cleanup_record(
        root / WORLD_TERMINATION_DISPATCH
    ) != {"operation": terminal["operation"], "firstOpen": opened["operation"], "fixture": scope["cluster"]}:
        raise ValueError("Installed Smoke termination differs from its retained dispatch")
    required = terminal.get("placementCleanupRequired")
    # A legacy receipt does not establish whether placement proof was required.
    # Only read-only verification of already-retained completed disposal may proceed.
    if type(required) is not bool and not (allow_legacy_disposed_verification and set(terminal) == fields):
        raise PlacementCleanupPending("Installed Smoke lacks the retained placement cleanup requirement")
    if required:
        try:
            placement = read_cleanup_record(root / "first-open-placement-cleanup-receipt.json")
        except (OSError, ValueError, TypeError):
            raise PlacementCleanupPending("Installed Smoke placement cleanup proof is pending") from None
        if placement != {
            "operation": terminal["operation"], "artifactDigest": terminal["artifactDigest"],
            "fixture": terminal["fixture"], "outcome": "verified",
        }:
            raise PlacementCleanupPending("Installed Smoke placement cleanup proof differs from its termination")
    owner = {"scope": scope, "firstOpen": opened, "world": terminal}
    try:
        entity_intent = read_cleanup_record(root / "entity-actor-state-intent.json")
    except FileNotFoundError:
        # A capability without its write-ahead owner intent is not evidence of no state.
        if os.path.lexists(root / "actor-owner/capability.json"):
            raise PlacementCleanupPending("Installed Entity actor ownership intent is missing") from None
        return owner
    if (entity_intent.get("schema") != "firemud.installed-fixture-entity-state/v1"
            or entity_intent.get("fixture") != scope["cluster"]
            or entity_intent.get("nodeUid") != scope["nodeUid"]
            or entity_intent.get("namespaceUid") != scope["namespaceUid"]
            or entity_intent["grant"]["expectedTarget"]["fixturePolicySeal"]["operationUuid"] != opened["operation"]):
        raise PlacementCleanupPending("Installed Entity intent differs from the authenticated fixture")
    if entity_proof_pending:
        return owner
    if os.path.lexists(root / ENTITY_PROOF_UNAVAILABLE):
        unavailable = read_cleanup_record(root / ENTITY_PROOF_UNAVAILABLE)
        if (os.path.lexists(root / "entity-actor-cleanup-proof.json")
                or set(unavailable) != {"intent", "disposition", "exitCode"}
                or unavailable["intent"] != entity_intent
                or unavailable["disposition"] != "UNVERIFIED_POSTGRES_EXITED"
                or type(unavailable["exitCode"]) is not int):
            raise PlacementCleanupPending("Installed Entity proof record differs from its intent")
        owner["entityProofUnavailable"] = unavailable
        return owner
    try:
        entity = read_cleanup_record(root / "entity-actor-cleanup-proof.json")
    except FileNotFoundError:
        raise PlacementCleanupPending("Installed Entity actor cleanup proof is pending") from None
    if (entity.get("intent") != entity_intent or type(entity.get("publicSchemaUsageViaPublic")) is not bool
            or entity.get("disposition") not in
            {"ABSENT", "RETAINED_FENCED_ACTOR"} or not re.fullmatch(r"sha256:[0-9a-f]{64}", entity.get("rowDigest", ""))):
        raise PlacementCleanupPending("Installed Entity actor cleanup proof differs from its intent")
    owner["entity"] = entity
    return owner


def cleanup_receipt(owner):
    scope = owner["scope"]
    return {
        "world": owner["world"],
        "node": scope["node"],
        "container": scope["containerId"],
        "disposed": True,
        **({"entity": owner["entity"], "entityRowsRetiredByPhysicalDisposal": True}
           if "entity" in owner else {}),
        # Physical disposal only: the actor rows were never read or verified.
        **({"entityProofUnavailable": owner["entityProofUnavailable"]}
           if "entityProofUnavailable" in owner else {}),
    }


def read_cleanup_volume(intent, owner):
    if set(intent) != {*owner, "volume"} or any(intent[key] != value for key, value in owner.items()):
        raise ValueError("Installed Smoke cleanup intent differs from its authenticated owner")
    return intent["volume"]


def complete_cleanup(root, *, live_scope=None):
    from kind_smoke_scope import capture_cleanup_volume, delete_completed_smoke_scope, verify_smoke_scope_disposed

    if any(os.path.lexists(root / name) for name in (PRE_OPEN_CLEANUP_INTENT, STOPPED_CLEANUP_INTENT)):
        raise ValueError("Authenticated cleanup conflicts with an unfinished-run disposal intent")
    qualifying = live_scope is not None
    pending_owner = cleanup_owner(root, entity_proof_pending=True)
    scope = pending_owner["scope"]
    path = root / "smoke-cleanup-intent.json"
    if live_scope is not None and scope != {
        "cluster": live_scope.name,
        "directory": str(live_scope.root),
        "node": live_scope.node,
        "containerId": live_scope.container_id,
        "nodeUid": live_scope.node_uid,
        "namespaceUid": live_scope.namespace_uid,
    }:
        raise ValueError("Installed Smoke cleanup does not match the live owner scope")
    if os.path.lexists(root / "entity-actor-state-intent.json"):
        state_intent = read_cleanup_record(root / "entity-actor-state-intent.json")
        if not any(os.path.lexists(root / name) for name in (
            "entity-actor-cleanup-proof.json", ENTITY_PROOF_UNAVAILABLE,
        )):
            from kind_entity_actor_cleanup import fence_entity

            end = time.monotonic() + 60
            def remaining(cap):
                budget = end - time.monotonic()
                if budget <= 0:
                    raise PlacementCleanupPending("Installed Entity writer sessions did not drain")
                return min(cap, budget)
            try:
                if live_scope is None:
                    from kind_entity_actor_cleanup import recover_entity_cleanup_scope

                    live_scope = recover_entity_cleanup_scope(root, scope, state_intent, remaining)
                proof = fence_entity(live_scope, state_intent, remaining)
                publish_cleanup_record(root / "entity-actor-cleanup-proof.json", proof)
            except PlacementCleanupPending:
                raise
            except (RuntimeError, ValueError, OSError, subprocess.SubprocessError) as failure:
                unavailable = read_exited_entity_owner(root, scope, state_intent)
                if unavailable is None:
                    raise PlacementCleanupPending("Installed Entity actor cleanup proof is pending") from failure
                publish_cleanup_record(root / ENTITY_PROOF_UNAVAILABLE, unavailable)
    owner = cleanup_owner(root)
    if any(owner[key] != pending_owner[key] for key in ("scope", "firstOpen", "world")):
        raise PlacementCleanupPending("Installed Smoke cleanup owner changed during its proof")
    try:
        intent = read_cleanup_record(path)
    except FileNotFoundError:
        if "entityProofUnavailable" in owner:
            if read_exited_entity_owner(root, scope, owner["entityProofUnavailable"]["intent"]) != owner[
                "entityProofUnavailable"
            ]:
                raise PlacementCleanupPending("Installed Entity PostgreSQL exit was not observed again") from None
            retain_unverified_entity_evidence(root, scope)
        elif live_scope is None:
            # A previous invocation may have published the Entity proof just
            # before interruption. Re-observe the exact live owner before the
            # first volume capture; an already-pinned volume needs no live node.
            if "entity" not in owner:
                raise ValueError("Installed Smoke recovery requires a retained cleanup-only intent") from None
            from kind_entity_actor_cleanup import recover_entity_cleanup_scope

            end = time.monotonic() + 60

            def remaining(cap):
                budget = end - time.monotonic()
                if budget <= 0:
                    raise PlacementCleanupPending("Installed Entity cleanup owner read exceeded its budget")
                return min(cap, budget)

            try:
                live_scope = recover_entity_cleanup_scope(root, scope, owner["entity"]["intent"], remaining)
            except PlacementCleanupPending:
                raise
            except (RuntimeError, ValueError, OSError, subprocess.SubprocessError) as failure:
                raise PlacementCleanupPending("Installed Entity actor cleanup owner is unavailable") from failure
        intent = {**owner, "volume": capture_cleanup_volume(scope)}
        publish_cleanup_record(path, intent)
    volume = read_cleanup_volume(intent, owner)
    delete_completed_smoke_scope(scope, volume)
    verify_smoke_scope_disposed(scope, volume)
    publish_cleanup_record(root / "smoke-cleanup-receipt.json", cleanup_receipt(owner))
    if "entityProofUnavailable" in owner:
        if qualifying:
            raise EntityProofUnavailable(ENTITY_PROOF_UNAVAILABLE_MESSAGE)
        print(ENTITY_PROOF_UNAVAILABLE_MESSAGE, file=sys.stderr)


ENTITY_PROOF_UNAVAILABLE_MESSAGE = (
    "Installed Entity PostgreSQL exited before its actor cleanup proof; the terminated fixture was disposed "
    "and the actor state was not verified."
)


def retain_unverified_entity_evidence(root, scope):
    """Copy the only Entity backing out of a local run before its unverified fixture is deleted."""
    if any(os.environ.get(name, "").lower() in {"1", "true"} for name in ("CI", "GITHUB_ACTIONS")):
        # A CI runner is thrown away with everything on it, and the copy could hold run credentials.
        return
    from kind_smoke_abandon import retain_evidence

    try:
        directory, _ = retain_evidence(root, {key: scope[key] for key in ("cluster", "node", "containerId")})
    except (RuntimeError, OSError, ValueError, tarfile.TarError, subprocess.SubprocessError) as failure:
        raise PlacementCleanupPending("Unverified Entity evidence could not be saved") from failure
    print(f"The unverified run's database files are kept in {directory}.", file=sys.stderr)


def read_exited_entity_owner(root, scope, intent):
    """Return a retained observation only when the exact original process is seen terminated."""
    from kind_entity_actor_cleanup import observe_exited_postgres

    end = time.monotonic() + 30

    def remaining(cap):
        budget = end - time.monotonic()
        if budget <= 0:
            raise TimeoutError("Installed Entity PostgreSQL exit read exceeded its budget")
        return min(cap, budget)

    try:
        return observe_exited_postgres(root, scope, intent, remaining)
    except (RuntimeError, ValueError, KeyError, TypeError, OSError, subprocess.SubprocessError):
        return None


def require_unfinished_cleanup_scope(root, owner):
    if (
        not isinstance(owner, dict)
        or set(owner) != {"cluster", "node", "containerId"}
        or not re.fullmatch(r"firemud-play-[0-9a-f]{8}", str(owner["cluster"]))
        or owner["node"] != owner["cluster"] + "-control-plane"
        or not re.fullmatch(r"[0-9a-f]{64}", str(owner["containerId"]))
    ):
        raise ValueError("Installed Smoke unfinished-run disposal record is not an exact owner scope")
    directory = root.lstat()
    if (
        root.resolve() != root
        or not stat.S_ISDIR(directory.st_mode)
        or stat.S_IMODE(directory.st_mode) != 0o700
        or directory.st_uid != os.geteuid()
    ):
        raise ValueError("Installed Smoke cleanup needs the private run directory")
    scope = read_cleanup_record(root / "scope.json")
    if (
        not isinstance(scope, dict)
        or set(scope) != {"cluster", "directory", "node", "containerId", "nodeUid", "namespaceUid"}
        or scope["directory"] != str(root)
        or any(scope[key] != value for key, value in owner.items())
    ):
        raise ValueError("Installed Smoke unfinished-run disposal differs from the retained run scope")
    return scope


def pre_open_cleanup_context(root, owner):
    scope = require_unfinished_cleanup_scope(root, owner)
    if any(os.path.lexists(root / name) for name in (
        "first-open-terminal-receipt.json", "first-open-termination-receipt.json",
        "first-open-placement-cleanup-receipt.json", "smoke-cleanup-intent.json",
        "smoke-cleanup-receipt.json", STOPPED_CLEANUP_INTENT, STOPPED_CLEANUP_RECEIPT,
    )):
        raise ValueError("Pre-OPEN cleanup conflicts with World ownership or another disposal")
    if (
        any(str(UUID(value)) != value or not UUID(value).int
            for value in (scope["nodeUid"], scope["namespaceUid"]))
        or scope["nodeUid"] == scope["namespaceUid"]
    ):
        raise ValueError("Pre-OPEN cleanup lacks the exact retained scope identities")
    return scope


def unfinished_cleanup_volume(root, intent, owner, pin_name, receipt_name, *, capture_missing):
    """A durable eligibility record permits observing only the still-present exact native node."""
    path = root / pin_name
    if "volume" in intent:
        # Older fully pinned intents remain valid and immutable.
        if os.path.lexists(path):
            raise ValueError("Unfinished cleanup has conflicting volume pins")
        return intent["volume"]
    if capture_missing and not os.path.lexists(path):
        if os.path.lexists(root / receipt_name):
            raise ValueError("Unfinished cleanup receipt has no retained volume pin")
        from kind_smoke_scope import capture_cleanup_volume

        # This requires the original immutable container ID/name/cluster and
        # its sole anonymous volume. An absent node or replacement refuses.
        volume = capture_cleanup_volume(owner)
        publish_cleanup_record(path, {"intent": intent, "volume": volume})
    pin = read_cleanup_record(path)
    if not isinstance(pin, dict) or set(pin) != {"intent", "volume"} or pin["intent"] != intent:
        raise ValueError("Unfinished cleanup volume pin differs from its exact eligibility")
    return pin["volume"]


def require_pre_open_backing_uid(scope, cluster_uid):
    if (not isinstance(cluster_uid, str) or str(UUID(cluster_uid)) != cluster_uid
            or not UUID(cluster_uid).int or cluster_uid in (scope["nodeUid"], scope["namespaceUid"])):
        raise ValueError("Pre-OPEN cleanup lacks the exact retained backing cluster UID")
    return cluster_uid


def pre_open_backing_cluster_uid(backing, root, scope):
    if (backing.artifacts != root or backing.cluster != scope["cluster"]
            or backing.node != scope["node"] or backing.docker_node_id != scope["containerId"]
            or backing.node_uid != scope["nodeUid"] or backing.namespace_uid != scope["namespaceUid"]):
        raise ValueError("Pre-OPEN cleanup backing differs from the retained run scope")
    return require_pre_open_backing_uid(scope, backing.cluster_uid)


def require_pre_open_live_backing(root, scope, cluster_uid, live_backing):
    if live_backing is None:
        # Its constructor rechecks the exact Docker node, original private
        # kubeconfig and all retained Kubernetes UIDs. Only reads, no install.
        from kind_native_backing import KindBacking

        KindBacking(
            HERE.parents[3], root, cluster=scope["cluster"], cluster_uid=cluster_uid,
            namespace_uid=scope["namespaceUid"], node_uid=scope["nodeUid"],
            docker_node_id=scope["containerId"],
        )
        return
    if pre_open_backing_cluster_uid(live_backing, root, scope) != cluster_uid:
        raise ValueError("Pre-OPEN cleanup backing cluster changed")
    live_backing.check_scope()


def read_pre_open_cleanup_intent(root, *, capture_missing=False, live_backing=None):
    intent = read_cleanup_record(root / PRE_OPEN_CLEANUP_INTENT)
    if (not isinstance(intent, dict) or not isinstance(intent.get("scope"), dict)
            or (set(intent) != {"scope", "volume"}
                and not (set(intent) in ({"scope", "eligible"}, {"scope", "eligible", "backingClusterUid"})
                         and intent["eligible"] is True))):
        raise ValueError("Pre-OPEN cleanup intent is not an exact retained disposal")
    owner = {key: intent["scope"].get(key) for key in ("cluster", "node", "containerId")}
    scope = pre_open_cleanup_context(root, owner)
    if intent["scope"] != scope:
        raise ValueError("Pre-OPEN cleanup differs from its retained run scope")
    if "backingClusterUid" in intent:
        cluster_uid = require_pre_open_backing_uid(scope, intent["backingClusterUid"])
        if capture_missing and not os.path.lexists(root / PRE_OPEN_CLEANUP_VOLUME):
            # Check before the first volume pin. An interrupted deletion with
            # a retained pin must remain resumable even if the node is gone.
            if os.path.lexists(root / PRE_OPEN_CLEANUP_RECEIPT):
                raise ValueError("Unfinished cleanup receipt has no retained volume pin")
            require_pre_open_live_backing(root, scope, cluster_uid, live_backing)
    volume = unfinished_cleanup_volume(
        root, intent, owner, PRE_OPEN_CLEANUP_VOLUME, PRE_OPEN_CLEANUP_RECEIPT, capture_missing=capture_missing,
    )
    return owner, volume

def complete_pre_open_cleanup(root, *, live_backing=None):
    """Resume only an intent published by the runner before the World handoff."""
    from kind_smoke_scope import delete_completed_smoke_scope, verify_smoke_scope_disposed

    owner, volume = read_pre_open_cleanup_intent(root, capture_missing=True, live_backing=live_backing)
    path = root / PRE_OPEN_CLEANUP_RECEIPT
    receipt = {"owner": owner, "volume": volume, "disposed": True}
    if os.path.lexists(path):
        if read_cleanup_record(path) != receipt:
            raise ValueError("Pre-OPEN cleanup receipt differs from its exact intent")
        verify_smoke_scope_disposed(owner, volume)
        return
    delete_completed_smoke_scope(owner, volume)
    verify_smoke_scope_disposed(owner, volume)
    publish_cleanup_record(path, receipt)


def stopped_cleanup_context(root, owner):
    require_no_started_owner_work(root)
    scope = require_unfinished_cleanup_scope(root, owner)
    if any(os.path.lexists(root / name) for name in (
        "first-open-termination-receipt.json", "first-open-placement-cleanup-receipt.json",
        "smoke-cleanup-intent.json", "smoke-cleanup-receipt.json", PRE_OPEN_CLEANUP_RECEIPT,
        PRE_OPEN_CLEANUP_INTENT,
    )):
        raise ValueError("Stopped cleanup conflicts with another disposal or World termination")
    opened = read_cleanup_record(root / "first-open-terminal-receipt.json")
    if (
        not isinstance(opened, dict)
        or set(opened) != {"operation", "artifactDigest", "fixture", "outcome"}
        or opened["fixture"] != owner["cluster"]
        or opened["outcome"] != "committed"
        or not re.fullmatch(r"sha256:[0-9a-f]{64}", str(opened["artifactDigest"]))
        or any(str(UUID(value)) != value or not UUID(value).int
               for value in (opened["operation"], scope["nodeUid"], scope["namespaceUid"]))
        or scope["nodeUid"] == scope["namespaceUid"]
    ):
        raise ValueError("Stopped cleanup lacks the exact retained first OPEN")
    return opened, scope


def read_stopped_cleanup_intent(root, *, capture_missing=False):
    intent = read_cleanup_record(root / STOPPED_CLEANUP_INTENT)
    if isinstance(intent, dict) and set(intent) == {"owner", "volume", "firstOpen"}:
        owner = intent["owner"]
    elif (isinstance(intent, dict) and set(intent) == {"scope", "firstOpen", "eligible"}
          and intent["eligible"] is True and isinstance(intent["scope"], dict)):
        owner = {key: intent["scope"].get(key) for key in ("cluster", "node", "containerId")}
    else:
        raise ValueError("Stopped cleanup intent is not an exact retained disposal")
    opened, retained_scope = stopped_cleanup_context(root, owner)
    if intent["firstOpen"] != opened or ("scope" in intent and intent["scope"] != retained_scope):
        raise ValueError("Stopped cleanup intent differs from its original first OPEN")
    volume = unfinished_cleanup_volume(
        root, intent, owner, STOPPED_CLEANUP_VOLUME, STOPPED_CLEANUP_RECEIPT, capture_missing=capture_missing,
    )
    return {"owner": owner, "volume": volume, "firstOpen": opened}

def complete_stopped_cleanup(root):
    """Only resume durable stopped-run eligibility and an independently pinned native volume."""
    from kind_smoke_scope import delete_completed_smoke_scope, verify_smoke_scope_disposed

    intent = read_stopped_cleanup_intent(root, capture_missing=True)
    owner = intent["owner"]
    receipt = {"owner": owner, "volume": intent["volume"], "disposed": True}
    path = root / STOPPED_CLEANUP_RECEIPT
    if os.path.lexists(path):
        if read_cleanup_record(path) != receipt:
            raise ValueError("Stopped cleanup receipt differs from its exact intent")
        verify_smoke_scope_disposed(owner, intent["volume"])
        return
    delete_completed_smoke_scope(owner, intent["volume"])
    verify_smoke_scope_disposed(owner, intent["volume"])
    publish_cleanup_record(path, receipt)


def resume_cleanup(root):
    if os.path.lexists(root / ABANDONED_INTENT):
        raise ValueError("This run was abandoned; only --abandon-run RUN_DIR RUN_ID can finish removing it")
    if os.path.lexists(root / PRE_OPEN_CLEANUP_INTENT):
        complete_pre_open_cleanup(root)
    elif os.path.lexists(root / STOPPED_CLEANUP_INTENT):
        complete_stopped_cleanup(root)
    else:
        require_no_started_owner_work(root)
        complete_cleanup(root)


def verify_unfinished_cleanup(root, receipt, stage):
    """A run that failed before World termination: re-verify its recorded fixture disposal.

    The smoke step has already failed; this only proves nothing was left running.
    """
    from kind_smoke_scope import verify_smoke_scope_disposed

    try:
        record = read_cleanup_record(root / receipt)
    except FileNotFoundError:
        raise ValueError(
            f"Installed Smoke failed before {stage} and retained no fixture disposal record"
        ) from None
    if (
        not isinstance(record, dict)
        or set(record) != {"owner", "volume", "disposed"}
        or record["disposed"] is not True
    ):
        raise ValueError("Installed Smoke unfinished-run disposal record is not an exact owner scope")
    owner = record["owner"]
    require_unfinished_cleanup_scope(root, owner)
    verify_smoke_scope_disposed(owner, record["volume"])
    print(
        f"Installed Smoke failed before {stage}; fixture {owner['cluster']} was disposed and that is verified.",
        file=sys.stderr,
    )


def verify_cleanup(root):
    """Verify retained physical disposal, never infer missing legacy placement proof."""
    from kind_smoke_scope import verify_smoke_scope_disposed

    if os.path.lexists(root / ABANDONED_INTENT):
        from kind_smoke_abandon import verify_abandoned

        abandoned = verify_abandoned(root)
        print(
            f"Installed Smoke run {abandoned['scope']['cluster']} was abandoned with an unknown outcome; "
            "its fixture was removed and that is verified.",
            file=sys.stderr,
        )
        return
    if os.path.lexists(root / PRE_OPEN_CLEANUP_INTENT):
        owner, volume = read_pre_open_cleanup_intent(root)
        if read_cleanup_record(root / PRE_OPEN_CLEANUP_RECEIPT) != {
            "owner": owner, "volume": volume, "disposed": True,
        }:
            raise ValueError("Pre-OPEN cleanup receipt differs from its exact intent")
        verify_unfinished_cleanup(root, PRE_OPEN_CLEANUP_RECEIPT, "first OPEN")
        return
    if os.path.lexists(root / STOPPED_CLEANUP_INTENT):
        stopped = read_stopped_cleanup_intent(root)
        if read_cleanup_record(root / STOPPED_CLEANUP_RECEIPT) != {
            "owner": stopped["owner"], "volume": stopped["volume"], "disposed": True,
        }:
            raise ValueError("Stopped cleanup receipt differs from its exact intent")
        verify_unfinished_cleanup(root, STOPPED_CLEANUP_RECEIPT, "World termination")
        return
    if not any((root / name).exists() for name in (
        "first-open-terminal-receipt.json", "first-open-termination-receipt.json",
        "smoke-cleanup-intent.json", "smoke-cleanup-receipt.json",
    )):
        verify_unfinished_cleanup(root, PRE_OPEN_CLEANUP_RECEIPT, "first OPEN")
        return
    if not any((root / name).exists() for name in (
        "first-open-termination-receipt.json", "smoke-cleanup-intent.json", "smoke-cleanup-receipt.json",
    )):
        require_no_started_owner_work(root)
        verify_unfinished_cleanup(root, STOPPED_CLEANUP_RECEIPT, "World termination")
        return
    owner = cleanup_owner(root, allow_legacy_disposed_verification=True)
    intent = read_cleanup_record(root / "smoke-cleanup-intent.json")
    receipt = read_cleanup_record(root / "smoke-cleanup-receipt.json")
    if receipt != cleanup_receipt(owner):
        raise ValueError("Installed Smoke cleanup evidence differs from the exact owner scope")
    verify_smoke_scope_disposed(owner["scope"], read_cleanup_volume(intent, owner))
    if "entityProofUnavailable" in owner:
        print(ENTITY_PROOF_UNAVAILABLE_MESSAGE, file=sys.stderr)


def maybe_queue_heavy_job(repo):
    """Take the shared opt-in queue before starting an installed proof."""
    if "FIREMUD_LOCAL_RESOURCE_SESSION_FD" in os.environ:
        # An inherited session must be the exact live FireMUD resource owner,
        # not merely an environment flag that bypasses queue admission.
        fd_text = os.environ["FIREMUD_LOCAL_RESOURCE_SESSION_FD"]
        if not re.fullmatch(r"[0-9]+", fd_text):
            raise ValueError("Installed Smoke requires a valid inherited FireMUD resource session")
        try:
            fd = int(fd_text)
            if fd < 3:
                raise ValueError("invalid resource session descriptor")
            subprocess.run(
                [sys.executable, str(repo / "dev-tools/validation/gradle-run-supervisor.py"), "--verify-resource-session"],
                check=True,
                pass_fds=(fd,),
            )
        except (OSError, OverflowError, ValueError, subprocess.CalledProcessError) as error:
            raise ValueError("Installed Smoke requires a valid inherited FireMUD resource session") from error
        return
    if os.environ.get("CI", "").lower() in {"true", "1"}:
        return
    prefix = os.environ.get("HEAVY_JOB_RUNNER", "").strip(" \t\n")
    if not prefix:
        return
    runner = re.split(r"[ \t\n]+", prefix)
    executable = shutil.which(runner[0])
    if executable is None:
        return
    env = os.environ.copy()
    env.pop("HEAVY_JOB_RUNNER", None)
    # Replace this process so the queue's status (including admission refusal
    # 75) is the caller's status, and the nested proof cannot queue again.
    os.execve(
        executable,
        [executable, *runner[1:], sys.executable, str(Path(__file__).resolve()), *sys.argv[1:]],
        env,
    )


def main():
    # A stop request must still unwind: dispose of a run's cluster, or unpause one being abandoned.
    signal.signal(signal.SIGTERM, lambda *_: sys.exit(143))
    if len(sys.argv) == 4 and sys.argv[1] == "--abandon-run":
        from kind_smoke_abandon import abandon_run

        os.umask(0o077)
        root = Path(sys.argv[2]).resolve(strict=True)
        with run_directory_lock(root):
            abandon_run(root, sys.argv[3])
        return
    if len(sys.argv) == 3 and sys.argv[1] in {"--verify-cleanup", "--resume-cleanup"}:
        root = Path(sys.argv[2]).resolve(strict=True)
        if sys.argv[1] == "--resume-cleanup":
            # The same source-local owner modules as normal installed Smoke.
            sys.path[:0] = [str(HERE.parent), str(HERE.parents[2] / "smoke")]
            with run_directory_lock(root):
                resume_cleanup(root)
        else:
            verify_cleanup(root)
        return
    parser = argparse.ArgumentParser()
    parser.add_argument("--repo", type=Path, required=True)
    parser.add_argument("--run-directory", type=Path, required=True)
    parser.add_argument("--kind-binary", type=Path, required=True)
    parser.add_argument("--node-image", required=True)
    parser.add_argument("--image-tag", required=True)
    parser.add_argument("--checkout-sha", required=True)
    parser.add_argument(
        "--transport", choices=("telnet", "websocket"),
        help="prove LOGIN, PLAY and LOOK on this transport; without it, PLAY stays held",
    )
    args = parser.parse_args()
    os.umask(0o077)
    repo = args.repo.resolve(strict=True)
    actual = subprocess.check_output(("git", "-C", str(repo), "rev-parse", "HEAD"), text=True).strip()
    if (
        not __debug__
        or actual != args.checkout_sha
        or not re.fullmatch(r"[0-9a-f]{40}", actual)
        or not re.fullmatch(r"[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}", args.image_tag)
    ):
        raise ValueError("Installed Smoke requires the exact CI checkout and local image tag")
    maybe_queue_heavy_job(repo)
    sys.path[:0] = [str(repo / "dev-tools/hosted/account-bootstrap"), str(repo / "dev-tools/smoke")]
    if args.transport:
        os.environ.update(_PLAY_SETTINGS, FIREMUD_SMOKE_INSTALLED_POSITIVE_TRANSPORT=args.transport)
    qualify_installed_smoke(repo, args.run_directory, args.kind_binary, args.node_image, args.image_tag, actual)
    output = os.environ.get("GITHUB_OUTPUT")
    if args.transport and output:
        # Only a finished run with this transport's player receipt qualifies its images.
        read_json(args.run_directory / f"positive-{args.transport}-player-receipt.json")
        with Path(output).open("a", encoding="utf-8") as stream:
            stream.write("preview_artifact_qualified=true\n")


if __name__ == "__main__":
    main()
