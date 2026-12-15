#!/usr/bin/env bash
# Telnet -> Gateway -> Game Session smoke test over TCP Proxy and the authenticated Gateway listener.
# The ordinary baseline requires successful WORLDS, LOGIN, PLAY and LOOK. Held admission
# denial is qualified separately by the run-owned held-admission wrapper.
set -euo pipefail

FIREMUD_REPO_ROOT=${FIREMUD_REPO_ROOT:-$(cd "$(dirname "$0")/../.." && pwd)}
# shellcheck disable=SC1091 # The repository root is resolved at runtime.
source "$FIREMUD_REPO_ROOT/dev-tools/smoke/demo-smoke-defaults.sh"
# shellcheck disable=SC1091 # The repository root is resolved at runtime.
source "$FIREMUD_REPO_ROOT/dev-tools/smoke/run-owned-compose.sh"

TCP_PORT=${TCP_PROXY_PORT:-2323}
SMOKE_HOST=${SMOKE_TELNET_HOST:-localhost}
SMOKE_LOGIN_EMAIL=${SMOKE_LOGIN_EMAIL:-$DEMO_SMOKE_EMAIL}
SMOKE_PASSWORD=${SMOKE_PASSWORD:-$DEMO_SMOKE_PASSWORD}
SMOKE_SESSION_ID=${SMOKE_SESSION_ID:-1}
SMOKE_TENANT_ID=${SMOKE_TENANT_ID:-1}
SMOKE_ACCOUNT_API_BASE=${SMOKE_ACCOUNT_API_BASE:-http://localhost:8081}
SMOKE_GAME_LOGIC_API_BASE=${SMOKE_GAME_LOGIC_API_BASE:-http://localhost:8085}
SMOKE_GAME_SESSION_API_BASE=${SMOKE_GAME_SESSION_API_BASE:-http://localhost:8086}
SMOKE_GATEWAY_API_BASE=${SMOKE_GATEWAY_API_BASE:-http://localhost:8080}
SMOKE_TCP_PROXY_API_BASE=${SMOKE_TCP_PROXY_API_BASE:-http://localhost:8089}
SMOKE_WORLDS_EXPECT=${SMOKE_WORLDS_EXPECT:-"OK WORLDS"}
SMOKE_LOGIN_EXPECT=${SMOKE_LOGIN_EXPECT:-"OK LOGIN"}
SMOKE_PLAY_EXPECT=${SMOKE_PLAY_EXPECT:-"OK PLAY"}
SMOKE_LOOK_EXPECT=${SMOKE_LOOK_EXPECT:-"OK LOOK"}
SMOKE_STARTUP_EXPECT=${SMOKE_STARTUP_EXPECT:-"DISCONNECT startup_unavailable"}
SMOKE_TIMEOUT_SECONDS=${SMOKE_TIMEOUT_SECONDS:-10}
SMOKE_MUTATION_EXTENSION=${SMOKE_MUTATION_EXTENSION:-false}
SMOKE_MUTATION_BOUNDARY=${SMOKE_MUTATION_BOUNDARY:-}
if [[ ( "$SMOKE_MUTATION_EXTENSION" == true || "$SMOKE_MUTATION_EXTENSION" == 1 ) &&
      "${FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED:-false}" == true ]]; then
  echo "Telnet mutation smoke is not supported with the canonical admission fixture." >&2
  exit 1
fi
require_smoke_mutation_boundary
if [[ "$SMOKE_MUTATION_EXTENSION" == "true" ]]; then
  if [[ "$SMOKE_HOST" != "localhost" || "$TCP_PORT" != "2323" || "${TCP_PROXY_PORT:-2323}" != "2323" ]]; then
    echo "Mutation mode requires the canonical Telnet endpoint localhost:2323; refusing endpoint override." >&2
    exit 1
  fi
  require_run_owned_compose_service tcp-proxy-service 2323 2323
fi
export FIREMUD_REPO_ROOT

if command -v python3 >/dev/null 2>&1; then
  PYTHON=python3
elif command -v python >/dev/null 2>&1; then
  PYTHON=python
else
  echo "Python 3 or python is required to run this smoke test" >&2
  exit 1
fi

if [[ "$SMOKE_MUTATION_EXTENSION" == "true" ]]; then
  echo "Running Telnet baseline plus explicit item/container/equipment mutation extension against ${SMOKE_HOST}:${TCP_PORT}"
elif [[ "${FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED:-false}" == true ]]; then
  echo "Running Telnet WORLDS + LOGIN + WORLDS + REALMS + JOIN + PLAY + LOOK baseline against ${SMOKE_HOST}:${TCP_PORT}"
else
  echo "Running Telnet WORLDS + LOGIN + PLAY + LOOK baseline against ${SMOKE_HOST}:${TCP_PORT}"
fi
echo "Using login credentials (email and password redacted)"
echo "Using session='${SMOKE_SESSION_ID}' tenant='${SMOKE_TENANT_ID}'"
echo "Using account API base '${SMOKE_ACCOUNT_API_BASE}' for smoke validation"

"$PYTHON" - <<'PYTHON'
import os
import socket
import sys
import time
from pathlib import Path

repo_root = Path(os.environ["FIREMUD_REPO_ROOT"])
sys.path.insert(0, str(repo_root / "dev-tools" / "smoke"))

from smoke_common import (
    canonical_fixture_play_steps,
    fixture_worlds_response_contains_selector,
    gameplay_item_container_equipment_steps,
    http_readiness_up,
    is_localhost_equivalent,
    login_play_look_steps,
    recv_until_socket,
    run_telnet_smoke_session,
    verify_smoke_account,
    wait_for_account_schema,
    wait_for_http_readiness,
    worlds_response_contains_selector,
)

host = os.environ.get("SMOKE_TELNET_HOST", "localhost")
port = int(os.environ.get("TCP_PORT", "2323"))
login_email = os.environ.get("SMOKE_LOGIN_EMAIL", os.environ["DEMO_SMOKE_EMAIL"])
password = os.environ.get("SMOKE_PASSWORD", os.environ["DEMO_SMOKE_PASSWORD"])
session_id = os.environ.get("SMOKE_SESSION_ID", "1")
tenant_id = os.environ.get("SMOKE_TENANT_ID", "1")
account_api_base = os.environ.get("SMOKE_ACCOUNT_API_BASE", "http://localhost:8081")
game_logic_api_base = os.environ.get("SMOKE_GAME_LOGIC_API_BASE", "http://localhost:8085")
game_session_api_base = os.environ.get("SMOKE_GAME_SESSION_API_BASE", "http://localhost:8086")
gateway_api_base = os.environ.get("SMOKE_GATEWAY_API_BASE", "http://localhost:8080")
tcp_proxy_api_base = os.environ.get("SMOKE_TCP_PROXY_API_BASE", "http://localhost:8089")
worlds_expect = os.environ.get("SMOKE_WORLDS_EXPECT", "OK WORLDS")
login_expect = os.environ.get("SMOKE_LOGIN_EXPECT", "OK LOGIN")
play_expect = os.environ.get("SMOKE_PLAY_EXPECT", "OK PLAY")
look_expect = os.environ.get("SMOKE_LOOK_EXPECT", "OK LOOK")
startup_expect = os.environ.get("SMOKE_STARTUP_EXPECT", "DISCONNECT startup_unavailable")
timeout_seconds = int(os.environ.get("SMOKE_TIMEOUT_SECONDS", "10"))
startup_wait_seconds = int(os.environ.get("SMOKE_STARTUP_WAIT_SECONDS", "90"))

if not is_localhost_equivalent(host):
    raise RuntimeError(
        "Plaintext Telnet smoke requires a localhost-equivalent target; "
        f"{host!r} requires TLS before credentials may be sent"
    )

def verify_pre_readiness_telnet_admission():
    readiness_url = f"{tcp_proxy_api_base}/actuator/health/readiness"
    deadline = time.time() + startup_wait_seconds
    observed_unready_window = False
    while time.time() < deadline:
        if http_readiness_up(readiness_url, timeout_seconds):
            if observed_unready_window:
                print("Confirmed pre-readiness Telnet refusal before tcp-proxy readiness converged.")
            else:
                print("tcp-proxy reported ready before a pre-readiness admission window was observable; skipping startup refusal assertion.")
            return
        observed_unready_window = True
        try:
            with socket.create_connection((host, port), timeout=timeout_seconds) as sock:
                response = recv_until_socket(sock, "\n", timeout_seconds).strip()
                print("=== Pre-readiness Telnet response ===")
                print(response or "<no data>")
                # A pre-readiness admission block may surface as either an explicit
                # startup refusal or an immediate close before any payload is sent.
                if not response:
                    print("Observed empty pre-readiness response; treating as acceptable blocked admission.")
                    time.sleep(1)
                    continue
                if startup_expect not in response:
                    raise RuntimeError(
                        "Expected pre-readiness Telnet refusal containing "
                        f"'{startup_expect}', got '{response or '<no data>'}'"
                    )
        except ConnectionRefusedError:
            print("Pre-readiness Telnet connect refused before listener bind; acceptable while traffic is still blocked.")
        except OSError as exc:
            raise RuntimeError(f"Pre-readiness Telnet verification failed: {exc}") from exc
        time.sleep(1)
    raise RuntimeError("tcp-proxy readiness did not converge after verifying pre-readiness admission behavior")


verify_pre_readiness_telnet_admission()
wait_for_account_schema(startup_wait_seconds, timeout_seconds)
wait_for_http_readiness(
    "account-service", account_api_base, startup_wait_seconds, timeout_seconds
)
wait_for_http_readiness(
    "game-logic-service", game_logic_api_base, startup_wait_seconds, timeout_seconds
)
wait_for_http_readiness(
    "game-session-service", game_session_api_base, startup_wait_seconds, timeout_seconds
)
wait_for_http_readiness(
    "spring-cloud-gateway", gateway_api_base, startup_wait_seconds, timeout_seconds
)
wait_for_http_readiness(
    "tcp-proxy-service", tcp_proxy_api_base, startup_wait_seconds, timeout_seconds
)
verify_smoke_account(account_api_base, login_email, password, timeout_seconds)
world = os.environ.get("SMOKE_WORLD") or os.environ["DEMO_SMOKE_WORLD"]
fixture_mode = os.environ.get("FIREMUD_SMOKE_INITIAL_ADMISSION_FIXTURE_ENABLED") == "true"
if os.environ["SMOKE_MUTATION_EXTENSION"] == "true":
    steps = gameplay_item_container_equipment_steps(
        login_email,
        password,
        worlds_expect,
        login_expect,
        play_expect,
        look_expect,
        world,
    )
    discovery_selector = world
    login_wait_seconds = 0
    discovery_matcher = worlds_response_contains_selector
elif fixture_mode:
    steps = canonical_fixture_play_steps(
        login_email, password, world, worlds_expect, login_expect, play_expect, look_expect,
        startup_discovery_timeout=startup_wait_seconds,
    )
    discovery_selector = world
    # The pre-v1 Account signer may still be promoting after Account is ready.
    login_wait_seconds = int(os.environ.get("SMOKE_TELNET_LOGIN_WAIT_SECONDS", "480"))
    discovery_matcher = fixture_worlds_response_contains_selector
else:
    steps = login_play_look_steps(
        login_email, password, world, worlds_expect, login_expect, play_expect, look_expect,
    )
    discovery_selector = world
    # Authenticated LOGIN answers UNAVAILABLE until the Account JWT signer is promoted, which the
    # pre-v1 stand-ins complete a few minutes after Account starts.
    login_wait_seconds = int(os.environ.get("SMOKE_TELNET_LOGIN_WAIT_SECONDS", "480"))
    discovery_matcher = worlds_response_contains_selector
run_telnet_smoke_session(
    host,
    port,
    steps,
    timeout_seconds,
    retry_window_seconds=login_wait_seconds,
    retry_interval_seconds=15,
    tls_enabled=False,
    discovery_selector=discovery_selector,
    discovery_response_contains_selector=discovery_matcher,
    retry_login_upstream_failure=login_wait_seconds > 0,
)

if os.environ["SMOKE_MUTATION_EXTENSION"] == "true":
    print("Telnet WORLDS + LOGIN + PLAY + item/container/equipment mutation extension passed.")
elif fixture_mode:
    print("Telnet WORLDS + LOGIN + WORLDS + REALMS + JOIN + PLAY + LOOK baseline smoke test passed.")
else:
    print("Telnet WORLDS + LOGIN + PLAY + LOOK baseline smoke test passed.")
PYTHON
