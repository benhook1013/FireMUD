import contextlib
import ipaddress
import json
import os
import re
import socket
import ssl
import subprocess
import threading
import time
import urllib.error
import urllib.request
from urllib.parse import quote


class ProbeOperationalFailure(RuntimeError):
    """An expected transport, upstream, or protocol failure from a live probe."""


class ExplicitProtocolFailure(ProbeOperationalFailure):
    """A protocol rejection, preserving exact response evidence without parsing logs."""

    def __init__(self, response):
        super().__init__(f"Command failed explicitly: {response}")
        self.response = response


class PlayEntitlementUnavailable(ProbeOperationalFailure):
    """Direct backend PLAY rejected after a successful LOGIN; never runtime success."""


class ProbeCommandTimeout(ProbeOperationalFailure):
    """The bounded command-response deadline expired without its expected output."""


class TransientUpstreamSmokeFailure(ProbeOperationalFailure):
    """A startup-time upstream error that a bounded smoke retry may retry."""


LEGACY_PLAY_ENTITLEMENT_REFUSAL = "ERROR ENTITLEMENT_UNAVAILABLE"
LEGACY_PLAY_ENTITLEMENT_REFUSALS = frozenset({
    LEGACY_PLAY_ENTITLEMENT_REFUSAL,
    f"{LEGACY_PLAY_ENTITLEMENT_REFUSAL} Gameplay entitlement is temporarily unavailable. Retry PLAY shortly.",
})


RETRYABLE_STARTUP_COMMAND_LABELS = frozenset({"WORLDS", "LOGIN"})
INVALID_COMMAND_LINE_ERROR = "commands must not contain embedded CR or LF"
PLAINTEXT_TELNET_HOST_ERROR = "tls_enabled=False requires a localhost-equivalent Telnet host"
WORLD_DISCOVERY_ROW = re.compile(
    r"^\s*\S(?:.*?\S)?\s+\(([^()\r\n]+)\)\s*$"
)
WORLD_DISCOVERY_POLL_INTERVAL_SECONDS = 0.5
RETRYABLE_UPSTREAM_FAILURE_PREFIXES = ("ERROR UPSTREAM_FAILURE", "ERROR UNAVAILABLE")
DISCOVERY_RETRYABLE_UPSTREAM_PREFIXES = (
    *RETRYABLE_UPSTREAM_FAILURE_PREFIXES,
    "ERROR UPSTREAM_UNAVAILABLE",
)


def is_localhost_equivalent(host):
    if not isinstance(host, str):
        return False
    normalized = host.strip().casefold()
    if normalized in {"localhost", "localhost."}:
        return True
    if normalized.startswith("[") and normalized.endswith("]"):
        normalized = normalized[1:-1]
    try:
        address = ipaddress.ip_address(normalized)
    except ValueError:
        return False
    if address.is_loopback:
        return True
    mapped = getattr(address, "ipv4_mapped", None)
    return mapped is not None and mapped.is_loopback


def compose_postgres_container_name():
    compose_project_name = os.environ.get("COMPOSE_PROJECT_NAME", "docker")
    return f"{compose_project_name}-postgres-1"


def verify_smoke_account(account_api_base, username, password, timeout_seconds):
    payload = json.dumps(
        {
            "username": username,
            "password": password,
        }
    ).encode("utf-8")
    request = urllib.request.Request(
        f"{account_api_base}/auth/login",
        data=payload,
        headers={"Content-Type": "application/json"},
        method="POST",
    )
    for attempt in range(1, 4):
        try:
            with urllib.request.urlopen(request, timeout=timeout_seconds) as response:
                response.read()
                print(f"Smoke account validation returned status {response.status}")
                return
        except urllib.error.HTTPError as exc:
            exc.read()
            if exc.code >= 500:
                if attempt < 3:
                    time.sleep(1)
                    continue
                raise RuntimeError(f"Smoke account validation failed with status {exc.code}") from exc
            raise RuntimeError(f"Smoke account validation failed with status {exc.code}") from exc
        except OSError as exc:
            if attempt < 3:
                time.sleep(1)
                continue
            raise RuntimeError("Smoke account validation failed due to a transport error") from exc


def http_request_json(url, timeout_seconds, method="GET", payload=None, headers=None):
    return http_request_json_with_headers(
        url,
        timeout_seconds,
        method=method,
        payload=payload,
        headers=headers,
    )[0]


def http_request_json_with_headers(url, timeout_seconds, method="GET", payload=None, headers=None):
    request_headers = {"Content-Type": "application/json"}
    if headers:
        request_headers.update(headers)
    body = None
    if payload is not None:
        body = json.dumps(payload).encode("utf-8")
    request = urllib.request.Request(
        url,
        data=body,
        headers=request_headers,
        method=method,
    )
    try:
        with urllib.request.urlopen(request, timeout=timeout_seconds) as response:
            return json.loads(response.read().decode("utf-8")), response.headers
    except (UnicodeDecodeError, json.JSONDecodeError) as exc:
        raise ProbeOperationalFailure(f"Request {method} {url} returned invalid JSON: {exc}") from exc
    except urllib.error.HTTPError as exc:
        body = exc.read().decode("utf-8", errors="ignore").strip()
        raise ProbeOperationalFailure(
            f"Request {method} {url} failed with status {exc.code}: {body or '<empty>'}"
        ) from exc
    except urllib.error.URLError as exc:
        raise ProbeOperationalFailure(f"Request {method} {url} failed: {exc}") from exc


def quote_path(value):
    return quote(value, safe="")


def wait_for_account_schema(startup_wait_seconds, timeout_seconds):
    deadline = time.time() + startup_wait_seconds
    query = "select to_regclass('account_service.accounts');"
    postgres_container = compose_postgres_container_name()
    while time.time() < deadline:
        try:
            table_name = subprocess.check_output(
                [
                    "docker",
                    "exec",
                    postgres_container,
                    "psql",
                    "-U",
                    "firemud",
                    "-d",
                    "firemud",
                    "-tAc",
                    query,
                ],
                text=True,
                timeout=timeout_seconds,
            ).strip()
            if table_name == "account_service.accounts":
                print("Confirmed account schema is ready.")
                return
        except (OSError, subprocess.CalledProcessError, subprocess.TimeoutExpired):
            pass
        time.sleep(2)
    raise RuntimeError("Account schema readiness did not converge before smoke execution")


class _NoRedirectHandler(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, _request, _response, _code, _message, _headers, _url):
        return None


def http_readiness_up(readiness_url, timeout_seconds):
    try:
        opener = urllib.request.build_opener(_NoRedirectHandler())
        with opener.open(readiness_url, timeout=timeout_seconds) as response:
            if not 200 <= response.status < 300:
                return False
            body = json.loads(response.read().decode("utf-8"))
            return isinstance(body, dict) and body.get("status") == "UP"
    except (urllib.error.URLError, OSError, UnicodeError, ValueError):
        return False


def wait_for_http_readiness(name, base_url, startup_wait_seconds, timeout_seconds):
    deadline = time.time() + startup_wait_seconds
    readiness_url = f"{base_url}/actuator/health/readiness"
    while time.time() < deadline:
        if http_readiness_up(readiness_url, timeout_seconds):
            print(f"Confirmed {name} readiness via {readiness_url}.")
            return
        time.sleep(2)
    raise RuntimeError(f"{name} readiness did not report UP at {readiness_url}")


def run_command_plan(steps, executor, first_step_precondition=None, *, step_observer=None):
    for index, step in enumerate(steps):
        if len(step) == 3:
            line, expected_substrings, label = step
            timeout = None
        elif len(step) == 4:
            line, expected_substrings, label, timeout = step
        else:
            raise ValueError(f"Unsupported command-plan step: {step!r}")
        execute = executor
        if index == 0 and first_step_precondition is not None:
            if line.strip().casefold() != "worlds" or label != "WORLDS":
                raise ValueError("World discovery requires the command plan to begin with WORLDS")
            execute = first_step_precondition
        if step_observer is None:
            execute(line, expected_substrings, label, timeout)
            continue
        started = time.monotonic()
        try:
            execute(line, expected_substrings, label, timeout)
        except BaseException as primary:
            try:
                step_observer(label, "failed", round((time.monotonic() - started) * 1000))
            except Exception as observer_error:  # noqa: BLE001 -- diagnostics must not replace the primary failure
                primary.add_note(f"Step observer failed ({type(observer_error).__name__})")
            raise
        else:
            step_observer(label, "passed", round((time.monotonic() - started) * 1000))


def worlds_response_contains_selector(response, selector):
    if not isinstance(selector, str) or not selector.strip():
        raise ValueError("World discovery selector must be a non-empty string")
    normalized_selector = selector.strip().casefold()
    slugs = []
    for line in response.splitlines():
        match = WORLD_DISCOVERY_ROW.fullmatch(line)
        if match is not None:
            slugs.append(match.group(1).strip().casefold())

    matches = [slug for slug in slugs if slug == normalized_selector]

    if len(matches) > 1:
        raise ProbeOperationalFailure(f"Configured smoke world selector {selector!r} appears ambiguously in WORLDS")
    return len(matches) == 1


def fixture_worlds_response_contains_selector(response, selector):
    """Match the receiver's exact tenant/world selector or its unique tenant alias."""
    if not isinstance(selector, str) or not selector.strip():
        raise ValueError("World discovery selector must be a non-empty string")
    normalized_selector = selector.strip().casefold()
    matches = []
    for line in response.splitlines():
        row = line.strip().casefold()
        if not re.fullmatch(r"[a-z0-9_-]+/[a-z0-9_-]+", row):
            continue
        if normalized_selector in (row, row.split("/", 1)[0]):
            matches.append(row)
    if len(matches) > 1:
        raise ProbeOperationalFailure(f"Configured smoke world selector {selector!r} appears ambiguously in WORLDS")
    return len(matches) == 1


def wait_for_world_discovery(
    selector, expected_substrings, timeout_seconds, execute_worlds,
    response_contains_selector=worlds_response_contains_selector,
    *, monotonic_deadline=None,
):
    clock = time.time if monotonic_deadline is None else time.monotonic
    deadline = clock() + timeout_seconds if monotonic_deadline is None else monotonic_deadline
    while True:
        remaining = deadline - clock()
        if remaining <= 0:
            raise ProbeOperationalFailure(
                f"Configured smoke world selector {selector!r} was not listed in "
                f"WORLDS before the {timeout_seconds}s discovery deadline"
            )
        try:
            response = execute_worlds("WORLDS", expected_substrings, "WORLDS", remaining)
        except ProbeCommandTimeout as expired:
            raise ProbeOperationalFailure(
                f"Configured smoke world selector {selector!r} was not listed in "
                f"WORLDS before the {timeout_seconds}s discovery deadline"
            ) from expired
        except TransientUpstreamSmokeFailure:
            remaining = deadline - clock()
            if remaining <= 0:
                raise ProbeOperationalFailure(
                    f"Configured smoke world selector {selector!r} was not listed in "
                    f"WORLDS before the {timeout_seconds}s discovery deadline"
                )
            time.sleep(min(WORLD_DISCOVERY_POLL_INTERVAL_SECONDS, remaining))
            continue
        if clock() >= deadline:
            raise ProbeOperationalFailure(
                f"Configured smoke world selector {selector!r} was not listed in "
                f"WORLDS before the {timeout_seconds}s discovery deadline"
            )
        if response_contains_selector(response, selector):
            return response
        remaining = deadline - clock()
        if remaining <= 0:
            raise ProbeOperationalFailure(
                f"Configured smoke world selector {selector!r} was not listed in "
                f"WORLDS before the {timeout_seconds}s discovery deadline"
            )
        time.sleep(min(WORLD_DISCOVERY_POLL_INTERVAL_SECONDS, remaining))


def run_transport_session(
    open_session,
    execute_session,
    session_label,
    retry_window_seconds=0,
    retry_interval_seconds=2,
    retriable_exceptions=(OSError,),
    *, close_session=None,
):
    close = close_session if close_session is not None else lambda session: session.close()
    deadline = time.time() + retry_window_seconds if retry_window_seconds > 0 else None
    while True:
        try:
            session = open_session()
        except retriable_exceptions as exc:
            if deadline is None:
                raise ProbeOperationalFailure(f"Failed to open {session_label}: {exc}") from exc
            remaining = deadline - time.time()
            if remaining <= 0:
                raise ProbeOperationalFailure(f"Failed to open {session_label}: {exc}") from exc
            time.sleep(min(retry_interval_seconds, remaining))
            if time.time() >= deadline:
                raise ProbeOperationalFailure(f"Failed to open {session_label}: {exc}") from exc
            continue

        try:
            result = execute_session(session)
        except TransientUpstreamSmokeFailure as primary:
            try:
                close(session)
            except Exception as exc:
                if close_session is not None:
                    raise primary from exc
                raise ProbeOperationalFailure(f"Failed to close {session_label}: {exc}") from exc
            if deadline is None:
                raise
            remaining = deadline - time.time()
            if remaining <= 0:
                raise
            time.sleep(min(retry_interval_seconds, remaining))
            if time.time() >= deadline:
                raise
            continue
        except PlayEntitlementUnavailable as primary:
            # The temporary CI classification also requires a clean transport close.
            try:
                close(session)
            except Exception as close_exc:
                failure = ProbeOperationalFailure(
                    f"Failed to close {session_label} after known PLAY refusal: {close_exc}"
                )
                if close_session is not None:
                    raise failure from primary
                raise failure from close_exc
            raise
        except retriable_exceptions as exc:
            try:
                close(session)
            except Exception as close_exc:  # noqa: BLE001 - transport close failures vary by client
                raise ProbeOperationalFailure(
                    f"Failed during {session_label}: {exc}; close failed: {close_exc}"
                ) from exc
            raise ProbeOperationalFailure(f"Failed during {session_label}: {exc}") from exc
        except Exception:
            # A secondary close failure must not hide the primary command failure.
            with contextlib.suppress(Exception):
                close(session)
            raise
        else:
            try:
                close(session)
            except Exception as exc:
                raise ProbeOperationalFailure(f"Failed to close {session_label}: {exc}") from exc
            return result


def login_play_look_steps(
    username,
    password,
    world,
    worlds_expect,
    login_expect,
    play_expect,
    look_expect,
    look_timeout=None,
    realm=None,
    character=None,
):
    play_parts = ["PLAY", world]
    if realm:
        play_parts.append(realm)
    if character:
        play_parts.append(character)
    steps = [
        ("WORLDS", [worlds_expect], "WORLDS"),
        (f"LOGIN {username} {password}", [login_expect], "LOGIN"),
        (" ".join(play_parts), [play_expect], "PLAY"),
        ("LOOK", [look_expect], "LOOK"),
    ]
    if look_timeout is None:
        return steps
    return [
        (line, expected, label, look_timeout) if label == "LOOK" else (line, expected, label)
        for (line, expected, label) in steps
    ]


def authenticated_telnet_login_steps(username, password, world, login_expect):
    """Telnet steps the authenticated Gateway path supports before canonical admission.

    Telnet WORLDS/REALMS/JOIN/PLAY/LOOK is deferred until the canonical admission chain
    (realm catalog, initial admission, final binding) has a runtime owner; WebSocket keeps
    the LOGIN -> PLAY -> LOOK proof. Until then Telnet PLAY must stay fail-closed.
    """
    return [
        (f"LOGIN {username} {password}", [login_expect], "LOGIN"),
        (f"PLAY {world}", ["ERROR ADMISSION_UNAVAILABLE"], "PLAY"),
    ]


def require_unopened_worlds_response(responses):
    """An ordinary backend can browse an empty catalog before the fixture opens."""
    if [response.strip() for response in responses] != ["OK WORLDS"]:
        raise ProbeOperationalFailure("Expected an empty world catalog before fixture first OPEN")


def held_login_steps(username, password, world):
    """Prove discovery and authenticated LOGIN while legacy backend PLAY is held."""
    return [
        ("WORLDS", ["OK WORLDS"], "WORLDS"),
        (f"LOGIN {username} {password}", ["OK LOGIN"], "LOGIN"),
        (f"PLAY {world}", [LEGACY_PLAY_ENTITLEMENT_REFUSAL], "PLAY"),
    ]


def canonical_fixture_play_steps(
    username, password, world, worlds_expect, login_expect, play_expect, look_expect, look_timeout=30
):
    """Run the canonical fixture lobby, PLAY, and LOOK on one live connection."""
    return [
        ("WORLDS", [worlds_expect], "WORLDS"),
        (f"LOGIN {username} {password}", [login_expect], "LOGIN"),
        ("WORLDS", [worlds_expect], "WORLDS"),
        (f"REALMS {world}", ["OK REALMS"], "REALMS"),
        (f"JOIN {world}", ["OK JOIN"], "JOIN"),
        (f"PLAY {world}", [play_expect], "PLAY", 30),
        ("LOOK", [look_expect, "Candle-lit Antechamber"], "LOOK", look_timeout),
    ]


def redact_login_credential(response, command):
    if not isinstance(response, str) or not isinstance(command, str):
        return response
    command_parts = command.strip().split(maxsplit=2)
    if len(command_parts) != 3 or command_parts[0].casefold() not in {"login", "logon"}:
        return response

    credential = command_parts[2]
    normalized_credential = " ".join(credential.split())
    credential_variants = sorted(
        {value for value in (credential, normalized_credential) if value},
        key=len,
        reverse=True,
    )
    redacted = response
    for value in credential_variants:
        redacted = re.sub(
            re.escape(value),
            "[REDACTED]",
            redacted,
            flags=re.ASCII | re.IGNORECASE,
        )
    return redacted


def _normalize_command_line(command):
    if not isinstance(command, str):
        raise TypeError("command must be a string")
    normalized = command.rstrip("\r\n")
    if "\r" in normalized or "\n" in normalized:
        raise ValueError(INVALID_COMMAND_LINE_ERROR)
    try:
        normalized.encode("iso-8859-1")
    except UnicodeEncodeError as exc:
        raise ValueError(INVALID_COMMAND_LINE_ERROR) from exc
    return normalized


def redact_login_command(command):
    if not isinstance(command, str):
        return command
    command_parts = command.strip().split(maxsplit=2)
    if len(command_parts) != 3 or command_parts[0].casefold() not in {"login", "logon"}:
        return command
    return f"{command_parts[0]} {command_parts[1]} [REDACTED]"


def unexpected_explicit_failure_line(response, explicit_failure_prefixes, expected_substrings):
    expected_failures = [
        substring
        for substring in expected_substrings
        if any(substring.startswith(prefix) for prefix in explicit_failure_prefixes)
    ]
    accepted_expected_failures = set()
    response_ends_with_line_break = response.endswith(("\n", "\r"))
    response_lines = response.splitlines()
    for index, line in enumerate(response_lines):
        stripped = line.strip()
        # A held-admission proof cannot accept a positive PLAY response,
        # even if a denial line is also present in the same step.
        if (
            "ERROR ADMISSION_UNAVAILABLE" in expected_failures
            and stripped.split(maxsplit=2)[:2] == ["OK", "PLAY"]
        ):
            return stripped
        if not any(stripped.startswith(prefix) for prefix in explicit_failure_prefixes):
            continue
        matching_expected_failure = next(
            (
                expected_index
                for expected_index, expected in enumerate(expected_failures)
                if expected_index not in accepted_expected_failures
                and (
                    stripped.split(maxsplit=2)[:2] == expected.split()
                    if expected == "ERROR ADMISSION_UNAVAILABLE"
                    else stripped.startswith(expected)
                )
            ),
            None,
        )
        if matching_expected_failure is not None:
            accepted_expected_failures.add(matching_expected_failure)
            continue
        if (
            index == len(response_lines) - 1
            and not response_ends_with_line_break
            and any(expected.startswith(stripped) for expected in expected_failures)
        ):
            continue
        return stripped
    return None


def _without_authored_text(response, authored_after):
    """What the server itself says: everything up to the line that announces a world's own text."""
    if authored_after is not None:
        lines = response.splitlines(keepends=True)
        for index, line in enumerate(lines):
            if f"{line.strip()} ".startswith(f"{authored_after} "):
                return "".join(lines[:index + 1])
    return response


def raise_for_explicit_failure(
    response,
    explicit_failure_prefixes,
    expected_substrings,
    retry_upstream_failure,
    sanitize_response,
    retryable_upstream_prefixes=RETRYABLE_UPSTREAM_FAILURE_PREFIXES,
    authored_after=None,
):
    failure_line = unexpected_explicit_failure_line(
        _without_authored_text(response, authored_after), explicit_failure_prefixes, expected_substrings)
    if failure_line is None:
        return
    diagnostic_response = (sanitize_response(response) if sanitize_response else response).strip()
    if retry_upstream_failure and failure_line.startswith(retryable_upstream_prefixes):
        raise TransientUpstreamSmokeFailure(f"Command failed explicitly: {diagnostic_response}")
    raise ExplicitProtocolFailure(diagnostic_response)


def wait_for_incremental_response(
    next_chunk,
    responses,
    start_index,
    expected_substrings,
    timeout,
    combine_responses,
    drain_remaining=None,
    explicit_failure_prefixes=("ERROR ", "DISCONNECT "),
    idle_sleep_seconds=0.05,
    retry_upstream_failure=False,
    sanitize_response=None,
    deadline=None,
    retryable_upstream_prefixes=RETRYABLE_UPSTREAM_FAILURE_PREFIXES,
    chunks_are_messages=False,
    authored_after=None,
):
    if deadline is None:
        deadline = time.time() + timeout
    response = combine_responses(responses[start_index:])
    while time.time() < deadline:
        chunk = next_chunk()
        if chunk:
            responses.append(chunk)
            response = combine_responses(responses[start_index:])
            raise_for_explicit_failure(
                response,
                explicit_failure_prefixes,
                expected_substrings,
                retry_upstream_failure,
                sanitize_response,
                retryable_upstream_prefixes,
                authored_after,
            )
            if all(
                any(
                    (chunks_are_messages or line.endswith(("\n", "\r")))
                    and line.split(maxsplit=2)[:2] == substring.split()
                    for line in response.splitlines(keepends=True)
                )
                if (
                    substring == "ERROR ADMISSION_UNAVAILABLE"
                    or (chunks_are_messages and substring == "OK LOGIN")
                )
                else substring in response
                for substring in expected_substrings
            ):
                if drain_remaining is not None:
                    trailing = drain_remaining()
                    if trailing:
                        responses.append(trailing)
                    drained_response = combine_responses(responses[start_index:])
                    raise_for_explicit_failure(
                        drained_response,
                        explicit_failure_prefixes,
                        expected_substrings,
                        retry_upstream_failure,
                        sanitize_response,
                        retryable_upstream_prefixes,
                        authored_after,
                    )
                    response = drained_response
                return response
        else:
            time.sleep(min(idle_sleep_seconds, max(0, deadline - time.time())))
    diagnostic_response = sanitize_response(response) if sanitize_response else response
    raise ProbeCommandTimeout(f"Expected response containing {expected_substrings}, got '{diagnostic_response}'")


def gameplay_item_container_equipment_steps(
    username,
    password,
    worlds_expect,
    login_expect,
    play_expect,
    look_expect,
    world="demo",
    look_timeout=None,
):
    steps = login_play_look_steps(
        username,
        password,
        world,
        worlds_expect,
        login_expect,
        play_expect,
        look_expect,
    ) + [
        ("INV HERE", ["Room Inventory:", "Torch", "Backpack"], "INV HERE"),
        ("GET Torch", ["You pick up Torch."], "GET"),
        ("INVENTORY", ["Inventory:", "- Torch"], "INVENTORY after GET"),
        (
            "CONTAINER Backpack",
            ["Container: Backpack [backpack#1]", "Ration"],
            "CONTAINER",
        ),
        (
            "PUT Torch INTO Backpack",
            ["You put Torch into Backpack.", "Container: Backpack [backpack#1]", "Torch"],
            "PUT",
        ),
        (
            "TAKE Torch FROM Backpack",
            ["You take Torch from Backpack.", "Container: Backpack [backpack#1]", "Ration"],
            "TAKE",
        ),
        ("DROP Torch", ["You drop Torch."], "DROP"),
        ("INV HERE", ["Room Inventory:", "Torch", "Backpack"], "INV HERE after DROP"),
        ("EQUIPMENT", ["You have nothing equipped."], "EQUIPMENT empty"),
        ("WEAR Leather Cap", ["You wear Leather Cap."], "WEAR"),
        ("EQUIPMENT", ["Equipment:", "HEAD", "Leather Cap"], "EQUIPMENT worn"),
        ("REMOVE HEAD", ["You remove Leather Cap."], "REMOVE"),
        ("EQUIPMENT", ["You have nothing equipped."], "EQUIPMENT empty again"),
        (
            "WEAR Iron Boots",
            ["ERROR SLOT_INCOMPATIBLE", "Iron Boots cannot be worn by this body layout"],
            "WEAR incompatible",
        ),
    ]
    if look_timeout is None:
        return steps
    return [
        (line, expected, label, look_timeout)
        if label in {"LOOK", "REMOVE", "WEAR incompatible"}
        else (line, expected, label)
        for (line, expected, label) in steps
    ]


def recv_until_socket(sock, expected_substring, timeout=None, *, deadline=None):
    if deadline is None:
        if timeout is None:
            raise TypeError("recv_until_socket requires timeout or deadline")
        deadline = time.time() + timeout
    chunks = []
    while time.time() < deadline:
        try:
            remaining = deadline - time.time()
            if remaining <= 0:
                break
            sock.settimeout(remaining)
            data = sock.recv(4096)
        except (TimeoutError, BlockingIOError):
            break
        if not data:
            break
        chunks.append(data.decode("iso-8859-1", errors="ignore"))
        joined = "".join(chunks)
        if expected_substring in joined:
            return joined
    return "".join(chunks)


def drain_available_socket(sock, quiet_timeout=0.25, deadline=None):
    quiet_deadline = time.time() + quiet_timeout
    if deadline is not None:
        quiet_deadline = min(quiet_deadline, deadline)
    chunks = []
    while time.time() < quiet_deadline:
        try:
            remaining = quiet_deadline - time.time()
            if remaining <= 0:
                break
            sock.settimeout(remaining)
            data = sock.recv(4096)
        except (TimeoutError, BlockingIOError):
            break
        if not data:
            break
        chunks.append(data.decode("iso-8859-1", errors="ignore"))
    return "".join(chunks)


def send_telnet_command_and_expect(
    sock,
    responses,
    line,
    expected_substrings,
    label,
    timeout_seconds,
    drain_timeout=0.25,
    step_results=None,
    retry_upstream_failure=True,
    retryable_upstream_prefixes=RETRYABLE_UPSTREAM_FAILURE_PREFIXES,
    authored_after=None,
):
    line = _normalize_command_line(line)
    start_index = len(responses)
    started_at = time.time()
    command_deadline = started_at + timeout_seconds
    command_bytes = line.encode("iso-8859-1").replace(b"\xff", b"\xff\xff")
    remaining_timeout = command_deadline - time.time()
    if remaining_timeout <= 0:
        raise ProbeCommandTimeout(f"Timed out before sending {label}")
    sock.settimeout(remaining_timeout)
    sock.sendall(command_bytes + b"\r\n")
    remaining_timeout = max(0, command_deadline - time.time())
    response = wait_for_incremental_response(
        lambda: recv_until_socket(sock, "", deadline=command_deadline),
        responses,
        start_index,
        expected_substrings,
        remaining_timeout,
        "".join,
        lambda: drain_available_socket(
            sock,
            min(drain_timeout, max(0, command_deadline - time.time())),
            deadline=command_deadline,
        ),
        retry_upstream_failure=(retry_upstream_failure and label in RETRYABLE_STARTUP_COMMAND_LABELS),
        sanitize_response=lambda value: redact_login_credential(value, line),
        deadline=command_deadline,
        retryable_upstream_prefixes=retryable_upstream_prefixes,
        authored_after=authored_after,
    )
    diagnostic_response = redact_login_credential(response, line)
    print(f"=== {label} response ===")
    print(diagnostic_response.strip() or "<no data>")
    if step_results is not None:
        step_results.append(
            {
                "label": label,
                "command": redact_login_command(line),
                "latencyMs": round((time.time() - started_at) * 1000, 3),
                "response": diagnostic_response.strip(),
            }
        )
    return response


def run_telnet_command_plan(
    sock,
    steps,
    timeout_seconds,
    play_drain_timeout=1.0,
    default_drain_timeout=0.25,
    step_results=None,
    discovery_selector=None,
    retry_login_upstream_failure=False,
    discovery_response_contains_selector=worlds_response_contains_selector,
):
    responses = []

    def execute(line, expected_substrings, label, timeout):
        return send_telnet_command_and_expect(
            sock,
            responses,
            line,
            expected_substrings,
            label,
            timeout_seconds if timeout is None else timeout,
            play_drain_timeout if label == "PLAY" else default_drain_timeout,
            step_results,
            retry_upstream_failure=(
                discovery_selector is None or (retry_login_upstream_failure and label == "LOGIN")
            ),
        )

    def send_discovery_worlds(command, expected, label, remaining):
        return send_telnet_command_and_expect(
            sock,
            responses,
            command,
            expected,
            label,
            remaining,
            default_drain_timeout,
            step_results,
            retry_upstream_failure=True,
            retryable_upstream_prefixes=DISCOVERY_RETRYABLE_UPSTREAM_PREFIXES,
        )

    def precondition(_line, expected_substrings, _label, _timeout):
        return wait_for_world_discovery(
            discovery_selector,
            expected_substrings,
            timeout_seconds,
            send_discovery_worlds,
            discovery_response_contains_selector,
        )

    run_command_plan(
        steps,
        execute,
        first_step_precondition=(precondition if discovery_selector is not None else None),
    )
    return responses


def open_telnet_socket(
    host,
    port,
    timeout_seconds,
    *,
    tls_enabled,
    tls_server_hostname=None,
    tls_ca_file=None,
):
    if not isinstance(tls_enabled, bool):
        raise TypeError("tls_enabled must be explicitly set to true or false")
    if tls_enabled:
        if not isinstance(tls_server_hostname, str) or not tls_server_hostname.strip():
            raise ValueError("TLS Telnet connections require an explicit server hostname")
    elif tls_server_hostname is not None or tls_ca_file is not None:
        raise ValueError("TLS server hostname and CA file are only valid for TLS Telnet connections")
    if not tls_enabled and not is_localhost_equivalent(host):
        raise ValueError(PLAINTEXT_TELNET_HOST_ERROR)

    raw_socket = socket.create_connection((host, port), timeout=timeout_seconds)
    if not tls_enabled:
        return raw_socket
    try:
        context = (
            ssl.create_default_context(cafile=str(tls_ca_file))
            if tls_ca_file is not None
            else ssl.create_default_context()
        )
        context.check_hostname = True
        context.verify_mode = ssl.CERT_REQUIRED
        return context.wrap_socket(
            raw_socket,
            server_hostname=tls_server_hostname,
        )
    except Exception:
        raw_socket.close()
        raise


def run_telnet_smoke_session(
    host,
    port,
    steps,
    timeout_seconds,
    open_session=None,
    retry_window_seconds=0,
    retry_interval_seconds=2,
    play_drain_timeout=1.0,
    default_drain_timeout=0.25,
    step_results=None,
    *,
    tls_enabled,
    tls_server_hostname=None,
    tls_ca_file=None,
    discovery_selector=None,
    retry_login_upstream_failure=False,
    discovery_response_contains_selector=worlds_response_contains_selector,
):
    return run_transport_session(
        open_session
        or (
            lambda: open_telnet_socket(
                host,
                port,
                timeout_seconds,
                tls_enabled=tls_enabled,
                tls_server_hostname=tls_server_hostname,
                tls_ca_file=tls_ca_file,
            )
        ),
        lambda sock: run_telnet_command_plan(
            sock,
            steps,
            timeout_seconds,
            play_drain_timeout=play_drain_timeout,
            default_drain_timeout=default_drain_timeout,
            step_results=step_results,
            discovery_selector=discovery_selector,
            retry_login_upstream_failure=retry_login_upstream_failure,
            discovery_response_contains_selector=discovery_response_contains_selector,
        ),
        f"Telnet session {host}:{port}",
        retry_window_seconds=retry_window_seconds,
        retry_interval_seconds=retry_interval_seconds,
    )


def recv_text_websocket(ws, label, timeout=None, *, deadline=None):
    if deadline is None:
        if timeout is None:
            raise TypeError("recv_text_websocket requires timeout or deadline")
        deadline = time.time() + timeout
    last_error = None
    while time.time() < deadline:
        remaining = deadline - time.time()
        if remaining <= 0:
            break
        ws.settimeout(remaining)
        try:
            return ws.recv()
        except Exception as exc:
            if exc.__class__.__name__ != "WebSocketTimeoutException" and not isinstance(exc, TimeoutError):
                raise
            last_error = exc
    timeout_description = f"{timeout}s" if timeout is not None else "the command deadline"
    raise ProbeOperationalFailure(f"Timed out waiting for {label} after {timeout_description}") from last_error


def recv_optional_websocket_chunk(ws, label, timeout=None, *, deadline=None):
    try:
        return recv_text_websocket(ws, label, timeout, deadline=deadline).strip()
    except ProbeOperationalFailure:
        return ""


def drain_available_websocket(ws, responses, quiet_timeout=0.25, *, deadline=None):
    quiet_deadline = time.time() + quiet_timeout
    if deadline is not None:
        quiet_deadline = min(quiet_deadline, deadline)
    while time.time() < quiet_deadline:
        chunk = recv_optional_websocket_chunk(ws, "drain chunk", deadline=quiet_deadline)
        if not chunk:
            return
        responses.append(chunk)


@contextlib.contextmanager
def _interrupt_capped_websocket_io(ws, deadline, label):
    if deadline is None:
        yield
        return

    def timeout():
        return ProbeCommandTimeout(f"Timed out during {label} at the command deadline")

    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise timeout()
    transport = ws.sock
    if transport is None:
        raise ProbeOperationalFailure("WebSocket command transport is unavailable")

    def interrupt():
        # Do not contend for websocket-client locks or close its object here.
        # Wake the exact session transport; foreground teardown owns cleanup.
        with contextlib.suppress(OSError):
            transport.shutdown(socket.SHUT_RDWR)

    timer = threading.Timer(remaining, interrupt)
    timer.start()
    try:
        if time.monotonic() >= deadline:
            raise timeout()
        yield
    except Exception as exc:
        if time.monotonic() >= deadline:
            raise timeout() from exc
        raise
    finally:
        timer.cancel()
        timer.join()

    if time.monotonic() >= deadline:
        raise timeout()


def send_websocket_command_and_expect(
    ws,
    responses,
    line,
    expected_substrings,
    label,
    timeout_seconds,
    step_results=None,
    retry_upstream_failure=True,
    retryable_upstream_prefixes=RETRYABLE_UPSTREAM_FAILURE_PREFIXES,
    *, monotonic_deadline=None, authored_after=None,
):
    line = _normalize_command_line(line)
    start_index = len(responses)
    started_at = time.time()
    command_deadline = started_at + timeout_seconds
    remaining_timeout = command_deadline - time.time()
    if remaining_timeout <= 0:
        raise ProbeCommandTimeout(f"Timed out before sending {label}")
    try:
        with _interrupt_capped_websocket_io(ws, monotonic_deadline, label):
            ws.settimeout(remaining_timeout)
            ws.send(line)
            remaining_timeout = max(0, command_deadline - time.time())
            response = wait_for_incremental_response(
                lambda: recv_optional_websocket_chunk(ws, f"{label} response chunk", deadline=command_deadline),
                responses,
                start_index,
                expected_substrings,
                remaining_timeout,
                lambda parts: "\n".join(chunk for chunk in parts if chunk),
                lambda: drain_available_websocket(ws, responses, deadline=command_deadline),
                retry_upstream_failure=(retry_upstream_failure and label in RETRYABLE_STARTUP_COMMAND_LABELS),
                sanitize_response=lambda value: redact_login_credential(value, line),
                deadline=command_deadline,
                retryable_upstream_prefixes=retryable_upstream_prefixes,
                chunks_are_messages=True,
                authored_after=authored_after,
            )
    except ExplicitProtocolFailure as exc:
        if (
            label == "PLAY"
            and line.startswith("PLAY ")
            and exc.response in LEGACY_PLAY_ENTITLEMENT_REFUSALS
            and step_results
            and step_results[-1]["label"] == "LOGIN"
            and step_results[-1]["response"].startswith("OK LOGIN")
        ):
            raise PlayEntitlementUnavailable(exc.response) from exc
        raise
    if (
        label == "PLAY"
        and expected_substrings == [LEGACY_PLAY_ENTITLEMENT_REFUSAL]
        and response.strip() not in LEGACY_PLAY_ENTITLEMENT_REFUSALS
    ):
        # Match the entire collected WebSocket response, including any drained frames.
        raise ExplicitProtocolFailure(response.strip())
    diagnostic_response = redact_login_credential(response, line)
    print(f"=== {label} response ===")
    print(diagnostic_response.strip() or "<empty>")
    if step_results is not None:
        step_results.append(
            {
                "label": label,
                "command": redact_login_command(line),
                "latencyMs": round((time.time() - started_at) * 1000, 3),
                "response": diagnostic_response.strip(),
            }
        )
    return response


def run_websocket_command_plan(
    ws, steps, timeout_seconds, step_results=None, discovery_selector=None,
    discovery_response_contains_selector=worlds_response_contains_selector, cap_timeout=None,
    *, step_observer=None,
):
    responses = []

    def command_budget(timeout):
        if cap_timeout is None:
            return timeout, None
        started_at = time.monotonic()
        remaining = cap_timeout(timeout)
        return remaining, started_at + remaining

    def execute(line, expected_substrings, label, timeout):
        budget, deadline = command_budget(timeout_seconds if timeout is None else timeout)
        return send_websocket_command_and_expect(
            ws,
            responses,
            line,
            expected_substrings,
            label,
            budget,
            step_results,
            retry_upstream_failure=discovery_selector is None,
            monotonic_deadline=deadline,
        )

    def precondition(_line, expected_substrings, _label, _timeout):
        budget, deadline = command_budget(timeout_seconds)

        def send_discovery_worlds(command, expected, label, remaining):
            return send_websocket_command_and_expect(
                ws,
                responses,
                command,
                expected,
                label,
                remaining,
                step_results,
                retry_upstream_failure=True,
                retryable_upstream_prefixes=DISCOVERY_RETRYABLE_UPSTREAM_PREFIXES,
                monotonic_deadline=deadline,
            )

        return wait_for_world_discovery(
            discovery_selector,
            expected_substrings,
            budget,
            send_discovery_worlds,
            discovery_response_contains_selector,
            monotonic_deadline=deadline,
        )

    run_command_plan(
        steps,
        execute,
        first_step_precondition=(precondition if discovery_selector is not None else None),
        step_observer=step_observer,
    )
    return responses


def _close_bounded_websocket(ws, cap_timeout):
    # websocket-client starts a new receive window after sending the frame.
    # Its abort() will not wake close(), which clears connected before sending.
    try:
        deadline = time.monotonic() + cap_timeout(3)
        transport = ws.sock
        if transport is None:
            ws.shutdown()
            return

        def interrupt_close():
            # Only wake I/O on this session's socket. Foreground close still
            # owns closing the object and clearing websocket-client's state.
            with contextlib.suppress(OSError):
                transport.shutdown(socket.SHUT_RDWR)

        remaining = deadline - time.monotonic()
        if remaining <= 0:
            raise ProbeCommandTimeout("WebSocket close deadline expired")
        timer = threading.Timer(remaining, interrupt_close)
        timer.start()
        try:
            remaining = deadline - time.monotonic()
            if remaining <= 0:
                raise ProbeCommandTimeout("WebSocket close deadline expired")
            current = ws.gettimeout()
            ws.settimeout(remaining if current is None else min(current, remaining))
            ws.close(timeout=remaining)
        finally:
            timer.cancel()
            timer.join()
        if time.monotonic() >= deadline:
            raise ProbeCommandTimeout("WebSocket close deadline expired")
    except Exception:
        # An expired receiver still owns this transport until local cleanup.
        with contextlib.suppress(Exception):
            ws.shutdown()
        raise


def run_websocket_smoke_session(
    open_session,
    steps,
    timeout_seconds,
    retry_window_seconds=0,
    retry_interval_seconds=2,
    retriable_exceptions=(OSError,),
    session_label="WebSocket session",
    step_results=None,
    discovery_selector=None,
    discovery_response_contains_selector=worlds_response_contains_selector,
    cap_timeout=None,
    *,
    step_observer=None,
):
    return run_transport_session(
        open_session,
        lambda ws: run_websocket_command_plan(
            ws,
            steps,
            timeout_seconds,
            step_results=step_results,
            discovery_selector=discovery_selector,
            discovery_response_contains_selector=discovery_response_contains_selector,
            cap_timeout=cap_timeout,
            step_observer=step_observer,
        ),
        session_label,
        retry_window_seconds=retry_window_seconds,
        retry_interval_seconds=retry_interval_seconds,
        retriable_exceptions=retriable_exceptions,
        close_session=None if cap_timeout is None else lambda ws: _close_bounded_websocket(ws, cap_timeout),
    )
