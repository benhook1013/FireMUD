"""Render private ingress inputs for the run-owned dev Kind fixture.

The owner verifies image provenance and existing Secret contents before use.
The pinned Gateway readiness gate keeps both Gateway Service endpoints withdrawn.
TCP Proxy inherits the held state through its authenticated readiness poll.
Owner-scoped negative probes may target the exact Pods over loopback forwards:
Gateway HTTP port 8080 for the classified first-party upgrade refusal, and TCP
Proxy port 2323 with verified server TLS for startup_unavailable and closure.
The direct fixture WebSocket uses a separate Game Session listener on 8444.
"""

import re
from dataclasses import dataclass

from kind_coordination_tls import PRIMARY_HOST, REDIS_PORT

GATEWAY = "spring-cloud-gateway"
GATEWAY_MTLS = "spring-cloud-gateway-mtls"
TCP_PROXY = "tcp-proxy-service"
GAME_SESSION = "game-session-service"
GATEWAY_MTLS_PORT = 8443
GAME_SESSION_MTLS_PORT = 8444
TELNET_PORT = 2323


@dataclass(frozen=True)
class SecretKey:
    name: str
    key: str


@dataclass(frozen=True)
class TlsSecret:
    """An existing Secret carrying one leaf/key pair and its peer trust bundle."""

    name: str
    cert_key: str = "tls.crt"
    private_key: str = "tls.key"
    ca_key: str = "ca.crt"

    def volume(self, role: str) -> dict:
        return {
            "name": role,
            "secret": {
                "secretName": self.name,
                "defaultMode": 0o440,
                "items": [
                    {"key": self.cert_key, "path": "tls.crt"},
                    {"key": self.private_key, "path": "tls.key"},
                    {"key": self.ca_key, "path": "ca.crt"},
                ],
            },
        }


def game_session_listener_environment(
    *,
    fixture_client_certificate_sha256: str,
) -> dict[str, str]:
    """Bind the connector and exact client leaf for /ws/game/run-owned-fixture.

    The existing firemud-grpc PEM bundle supplies the connector. The handshake
    also requires the separately verified run-owned capability and fixture mode.
    """
    if not re.fullmatch(r"[a-f0-9]{64}", fixture_client_certificate_sha256):
        raise ValueError("Expected the lowercase SHA-256 fingerprint of the fixture client leaf")
    return {
        "FIREMUD_GAMEPLAY_AUTHENTICATED_LISTENER_ENABLED": "true",
        "FIREMUD_GAMEPLAY_AUTHENTICATED_LISTENER_PORT": str(GAME_SESSION_MTLS_PORT),
        "FIREMUD_SMOKE_FIXTURE_WEBSOCKET_CERTIFICATE_SHA256": (fixture_client_certificate_sha256),
    }


def _deployment(name, node, service_account, image, ports, env, jwt, tls):
    labels = {"app": name}
    volumes = [secret.volume(role) for role, secret in tls.items()]
    mounts = [{"name": role, "mountPath": "/tls/" + role, "readOnly": True} for role in tls]
    for suffix, path in (
        ("CERT_CHAIN_PATH", "tls.crt"),
        ("PRIVATE_KEY_PATH", "tls.key"),
        ("CA_CERT_PATH", "ca.crt"),
    ):
        env[f"FIREMUD_GRPC_{suffix}"] = f"/tls/grpc/{path}"
    env_rows = [{"name": key, "value": value} for key, value in env.items()]
    env_rows.append(
        {
            "name": "FIREMUD_AUTH_JWT_SECRET",
            "valueFrom": {"secretKeyRef": {"name": jwt.name, "key": jwt.key}},
        }
    )

    def health_probe(group):
        return {"httpGet": {"path": f"/actuator/health/{group}", "port": "http"}}

    pod = {
        "nodeName": node,
        "serviceAccountName": service_account,
        "automountServiceAccountToken": False,
        "enableServiceLinks": False,
        "securityContext": {"fsGroup": 1000},
        "volumes": volumes,
        "containers": [
            {
                "name": name,
                "image": image,
                "imagePullPolicy": "Never",
                "securityContext": {
                    "runAsNonRoot": True,
                    "runAsUser": 1000,
                    "runAsGroup": 1000,
                    "allowPrivilegeEscalation": False,
                },
                "ports": [{"name": port_name, "containerPort": port} for port_name, port in ports.items()],
                "env": env_rows,
                "volumeMounts": mounts,
                "startupProbe": {
                    **health_probe("liveness"),
                    "failureThreshold": 30,
                    "periodSeconds": 10,
                },
                "livenessProbe": health_probe("liveness"),
                "readinessProbe": health_probe("readiness"),
            }
        ],
    }
    return {
        "apiVersion": "apps/v1",
        "kind": "Deployment",
        "metadata": {"name": name, "namespace": "dev"},
        "spec": {
            "replicas": 1,
            "strategy": {"type": "Recreate"},
            "selector": {"matchLabels": labels},
            "template": {"metadata": {"labels": labels}, "spec": pod},
        },
    }


def _service(name, workload, name_to_port):
    return {
        "apiVersion": "v1",
        "kind": "Service",
        "metadata": {"name": name, "namespace": "dev"},
        "spec": {
            "type": "ClusterIP",
            "selector": {"app": workload},
            "ports": [{"name": target, "port": port, "targetPort": target} for target, port in name_to_port.items()],
        },
    }


def render_ingress(
    *,
    node: str,
    gateway_image: str,
    tcp_proxy_image: str,
    gateway_service_account: str,
    tcp_proxy_service_account: str,
    gateway_jwt: SecretKey,
    tcp_proxy_jwt: SecretKey,
    gateway_grpc: TlsSecret,
    tcp_proxy_grpc: TlsSecret,
    gateway_ws_server: TlsSecret,
    tcp_proxy_ws_client: TlsSecret,
    gateway_gameplay_client: TlsSecret,
    tcp_proxy_telnet_server: TlsSecret,
    cache_host: str,
    cache_port: int,
    installed_tcp_readiness: bool = False,
) -> list[dict]:
    """Return the scoped ingress resources. Secret references carry no private values.

    The Gateway WS server leaf needs DNS SAN spring-cloud-gateway-mtls.dev.svc.cluster.local.
    Game Session needs a matching server DNS SAN at game-session-service.dev.svc.cluster.local.
    The dedicated bridge client leaves carry their respective Gateway and TCP Proxy SPIFFE
    identities in dev. The Telnet smoke driver needs the CA and hostname for its server leaf.
    """
    for image in (gateway_image, tcp_proxy_image):
        if not re.fullmatch(r"[^\s@]+@sha256:[a-f0-9]{64}", image):
            raise ValueError("Ingress images must be imported with immutable SHA-256 references")
    tls_names = [
        secret.name
        for secret in (
            gateway_grpc,
            tcp_proxy_grpc,
            gateway_ws_server,
            tcp_proxy_ws_client,
            gateway_gameplay_client,
            tcp_proxy_telnet_server,
        )
    ]
    if len(set(tls_names)) != len(tls_names):
        raise ValueError("Each ingress TLS role requires a distinct leaf Secret")

    common = {
        "SPRING_PROFILES_ACTIVE": "prod",
        "FIREMUD_GRPC_WORKLOAD_NAMESPACE": "dev",
        "GRPC_SERVER_TLS_ENABLED": "true",
        "FIREMUD_REDIS_COORD_HOST": PRIMARY_HOST,
        "FIREMUD_REDIS_COORD_PORT": str(REDIS_PORT),
    }
    gateway = _deployment(
        GATEWAY,
        node,
        gateway_service_account,
        gateway_image,
        {"http": 8080, "grpc": 6565, "gateway-ws-mtls": GATEWAY_MTLS_PORT},
        {
            **common,
            "FIREMUD_REDIS_CACHE_HOST": cache_host,
            "FIREMUD_REDIS_CACHE_PORT": str(cache_port),
            "FIREMUD_GATEWAY_GAMEPLAY_BRIDGE_AUTHENTICATED_UPSTREAM_URL": (
                f"wss://{GAME_SESSION}.dev.svc.cluster.local:{GAME_SESSION_MTLS_PORT}/ws/game/tcp"
            ),
            "FIREMUD_GATEWAY_GAMEPLAY_BRIDGE_TLS_CERT_CHAIN_PATH": ("/tls/gameplay-client/tls.crt"),
            "FIREMUD_GATEWAY_GAMEPLAY_BRIDGE_TLS_PRIVATE_KEY_PATH": ("/tls/gameplay-client/tls.key"),
            "FIREMUD_GATEWAY_GAMEPLAY_BRIDGE_TLS_CA_CERT_PATH": "/tls/gameplay-client/ca.crt",
            **({"FIREMUD_GATEWAY_GAMEPLAY_BRIDGE_INSTALLED_TCP_READINESS_ENABLED": "true"}
               if installed_tcp_readiness else {}),
            "FIREMUD_GATEWAY_TCP_PROXY_TLS_ENABLED": "true",
            "FIREMUD_GATEWAY_TCP_PROXY_TLS_BIND_ADDRESS": "0.0.0.0",
            "FIREMUD_GATEWAY_TCP_PROXY_TLS_PORT": str(GATEWAY_MTLS_PORT),
            "FIREMUD_GATEWAY_TCP_PROXY_TLS_CERT_CHAIN_PATH": "/tls/ws-server/tls.crt",
            "FIREMUD_GATEWAY_TCP_PROXY_TLS_PRIVATE_KEY_PATH": "/tls/ws-server/tls.key",
            "FIREMUD_GATEWAY_TCP_PROXY_TLS_CLIENT_CA_PATH": "/tls/ws-server/ca.crt",
            "FIREMUD_GATEWAY_TCP_PROXY_TRUST_ENVIRONMENT": "local-dev",
            "FIREMUD_GATEWAY_TCP_PROXY_TRUST_PROFILE": "production_uri",
            "FIREMUD_GATEWAY_TCP_PROXY_TRUST_URI_SAN": f"spiffe://firemud/ns/dev/sa/{TCP_PROXY}",
            "FIREMUD_GATEWAY_HEADER_TRUST_TCP_PROXY_ALLOW_INSECURE_HEADERS_FROM_TRUSTED_CIDRS": ("false"),
            "FIREMUD_GATEWAY_HEADER_TRUST_TCP_PROXY_INSECURE_TRUSTED_CIDRS_0": "172.16.0.0/12",
        },
        gateway_jwt,
        {
            "grpc": gateway_grpc,
            "ws-server": gateway_ws_server,
            "gameplay-client": gateway_gameplay_client,
        },
    )
    tcp_proxy = _deployment(
        TCP_PROXY,
        node,
        tcp_proxy_service_account,
        tcp_proxy_image,
        {"http": 8080, "grpc": 6565, "telnet": TELNET_PORT},
        {
            **common,
            "GATEWAY_WS_URL": f"wss://{GATEWAY_MTLS}.dev.svc.cluster.local/ws/game",
            "FIREMUD_GATEWAY_WS_CLIENT_CERT_CHAIN_PATH": "/tls/ws-client/tls.crt",
            "FIREMUD_GATEWAY_WS_CLIENT_PRIVATE_KEY_PATH": "/tls/ws-client/tls.key",
            "FIREMUD_GATEWAY_WS_CA_CERT_PATH": "/tls/ws-client/ca.crt",
            **({"FIREMUD_TCP_PROXY_PROTECTED_GAMEPLAY_READINESS": "true"} if installed_tcp_readiness else {}),
            "TCP_PROXY_PORT": str(TELNET_PORT),
            "TCP_PROXY_TLS_ENABLED": "true",
            "TCP_PROXY_TLS_CERT": "/tls/telnet-server/tls.crt",
            "TCP_PROXY_TLS_KEY": "/tls/telnet-server/tls.key",
        },
        tcp_proxy_jwt,
        {
            "grpc": tcp_proxy_grpc,
            "ws-client": tcp_proxy_ws_client,
            "telnet-server": tcp_proxy_telnet_server,
        },
    )
    gateway_mtls = _service(GATEWAY_MTLS, GATEWAY, {"gateway-ws-mtls": 443})
    if installed_tcp_readiness:
        # The authenticated private listener supplies its own readiness decision.
        # Gateway's separate first-party readiness remains held in this fixture.
        gateway_mtls["spec"]["publishNotReadyAddresses"] = True
    return [
        gateway,
        tcp_proxy,
        _service(GATEWAY, GATEWAY, {"http": 80, "grpc": 6565}),
        gateway_mtls,
        _service(TCP_PROXY, TCP_PROXY, {"telnet": TELNET_PORT}),
    ]
