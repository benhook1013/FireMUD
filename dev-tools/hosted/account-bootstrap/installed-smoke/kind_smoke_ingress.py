"""Install the canonical held ingress in the same run-owned dev scope."""

import base64
import json
import os
import runpy
import secrets
import subprocess
import sys
import time

from installed_kind_ingress_spec import SecretKey, TlsSecret, render_ingress

TELNET_HOSTNAME = "tcp-proxy-service.dev.svc.cluster.local"


def _secret(name, fields):
    return {
        "apiVersion": "v1",
        "kind": "Secret",
        "metadata": {"name": name, "namespace": "dev"},
        "immutable": True,
        "type": "Opaque",
        "data": {key: base64.b64encode(value).decode("ascii") for key, value in fields.items()},
    }


def install_held_ingress(repo, scope, backing, images):
    leaves = runpy.run_path(str(repo / "dev-tools/smoke/pre-v1-signer-fixtures.py"))["leaf"]
    keys = scope.root / "keys"
    ca = (keys / "ca.crt").read_bytes()

    def grpc(name, filename):
        return _secret(
            name,
            {
                "tls.crt": (keys / f"{filename}.crt").read_bytes(),
                "tls.key": (keys / f"{filename}.key").read_bytes(),
                "ca.crt": ca,
            },
        )

    def leaf(name, hostname, spiffe, client):
        directory = keys / name
        sans = [f"DNS:{hostname}"]
        if spiffe is not None:
            sans.append(f"URI:spiffe://firemud/ns/dev/sa/{spiffe}")
        certificate, key = leaves(keys, directory, hostname, sans, client)
        return _secret(name, {"tls.crt": certificate.read_bytes(), "tls.key": key.read_bytes(), "ca.crt": ca})

    jwt = "installed-held-ingress-jwt"
    tls_names = {
        "gateway_grpc": "gateway-grpc-tls",
        "tcp_proxy_grpc": "tcp-proxy-grpc-tls",
        "gateway_ws_server": "gateway-ws-server-tls",
        "tcp_proxy_ws_client": "tcp-proxy-ws-client-tls",
        "gateway_gameplay_client": "gateway-gameplay-client-tls",
        "tcp_proxy_telnet_server": "tcp-proxy-telnet-server-tls",
    }
    objects = [
        _secret(jwt, {"secret": secrets.token_bytes(48).hex().encode("ascii")}),
        grpc(tls_names["gateway_grpc"], "gateway"),
        grpc(tls_names["tcp_proxy_grpc"], "tcp-proxy-service"),
        leaf(tls_names["gateway_ws_server"], "spring-cloud-gateway-mtls.dev.svc.cluster.local", None, False),
        leaf(tls_names["tcp_proxy_ws_client"], TELNET_HOSTNAME, "tcp-proxy-service", True),
        leaf(
            tls_names["gateway_gameplay_client"],
            "spring-cloud-gateway.dev.svc.cluster.local",
            "spring-cloud-gateway",
            True,
        ),
        leaf(tls_names["tcp_proxy_telnet_server"], TELNET_HOSTNAME, None, False),
    ]
    for name in ("spring-cloud-gateway", "tcp-proxy-service"):
        objects.append(
            {
                "apiVersion": "v1",
                "kind": "ServiceAccount",
                "metadata": {"name": name, "namespace": "dev"},
                "automountServiceAccountToken": False,
            }
        )
    objects.extend(
        render_ingress(
            node=scope.node,
            gateway_image=images["spring-cloud-gateway"]["runtimeRef"],
            tcp_proxy_image=images["tcp-proxy-service"]["runtimeRef"],
            gateway_service_account="spring-cloud-gateway",
            tcp_proxy_service_account="tcp-proxy-service",
            gateway_jwt=SecretKey(jwt, "secret"),
            tcp_proxy_jwt=SecretKey(jwt, "secret"),
            cache_host="redis-cache",
            cache_port=6379,
            installed_tcp_readiness=(
                os.environ.get("FIREMUD_SMOKE_INSTALLED_ORIGINAL_NEW_FINAL") == "true"
                and os.environ.get("FIREMUD_SMOKE_INSTALLED_POSITIVE_TRANSPORT") == "telnet"
            ),
            **{role: TlsSecret(name) for role, name in tls_names.items()},
        )
    )
    backing.create(objects, scope.root / "authored-edge-ingress-stage.yaml")


def install_cache(scope, backing, image):
    """Bind an empty non-Coordination cache for the same fixture namespace."""
    labels = {"firemud.dev/workload": "redis-cache"}

    def obj(kind, **fields):
        return {"apiVersion": "v1", "kind": kind, "metadata": {"name": "redis-cache", "namespace": "dev"}, **fields}

    objects = [
        obj(
            "ConfigMap",
            immutable=True,
            data={"redis-cache.conf": (backing.repo / "config/redis/redis-cache.conf").read_text()},
        ),
        obj("Service", spec={"selector": labels, "ports": [{"name": "redis", "port": 6379, "targetPort": 6379}]}),
        obj(
            "Pod",
            spec={
                "nodeName": scope.node,
                "restartPolicy": "Never",
                "automountServiceAccountToken": False,
                "enableServiceLinks": False,
                "containers": [
                    {
                        "name": "redis-cache",
                        "image": image,
                        "imagePullPolicy": "Never",
                        "args": ["redis-server", "/etc/firemud/redis-cache/redis-cache.conf"],
                        "volumeMounts": [{"name": "config", "mountPath": "/etc/firemud/redis-cache", "readOnly": True}],
                        "readinessProbe": {"exec": {"command": ["redis-cli", "ping"]}, "periodSeconds": 2},
                    }
                ],
                "volumes": [{"name": "config", "configMap": {"name": "redis-cache"}}],
            },
        ),
    ]
    objects[-1]["metadata"]["labels"] = labels
    backing.create(objects, scope.root / "authored-redis-cache-stage.yaml")
    subprocess.run(
        scope.kubectl("wait", "--for=condition=Ready", "pod/redis-cache", "--timeout=45s"),
        check=True,
        timeout=52,
        stdout=subprocess.DEVNULL,
    )


class ReceiverNotVisible(ValueError):
    """The installer has not observed its running receiver yet."""


def selected_pod_observation(scope, workload, *, strict=False):
    data = subprocess.check_output(
        scope.kubectl("get", "deployment", workload, "-o", "json"),
        timeout=12,
    )
    deployment = json.loads(data)
    match = deployment["spec"]["selector"]["matchLabels"]
    selector = ",".join(f"{key}={value}" for key, value in sorted(match.items()))
    data = subprocess.check_output(scope.kubectl("get", "pods", "-l", selector, "-o", "json"), timeout=12)
    from kind_receiver_staging import receiver_pod_cohort

    candidates = receiver_pod_cohort(json.loads(data)["items"], strict=strict)
    if strict and (len(candidates) > 1 or any(pod["metadata"].get("deletionTimestamp") for pod in candidates)):
        raise RuntimeError(f"Multiple or deleting original receiver candidates: {workload}")
    running = [item for item in candidates if item["status"]["phase"] == "Running"]
    if not running:
        raise ReceiverNotVisible(f"Staged receiver is not Running: {workload}")
    [pod] = running
    return deployment, pod



def initial_receiver_observation(scope, workload, stage, deadline):
    def read(kind, resource, *arguments):
        remaining = min(12, deadline - time.monotonic())
        request_ms = int(remaining * 1000)
        if request_ms <= 0:
            raise TimeoutError(f"Installed receiver staging observation timed out: {workload}")
        command = scope.kubectl("get", kind, resource, *arguments, "-o", "json", f"--request-timeout={request_ms}ms")
        return json.loads(subprocess.check_output(command, timeout=remaining))

    deployment = read("deployment", workload)
    match = deployment["spec"]["selector"]["matchLabels"]
    selector = ",".join(f"{key}={value}" for key, value in sorted(match.items()))
    replica_sets = read("rs", "-l", selector)["items"]
    pods = read("pods", "-l", selector)["items"]
    if not replica_sets and pods and stage.replica_set is None:
        # The controller may have created the first ReplicaSet between these lists.
        replica_sets = read("rs", "-l", selector)["items"]
    previous = stage.wait_reason
    if deadline <= time.monotonic():
        raise TimeoutError(f"Installed receiver staging observation timed out: {workload}")
    result = stage.observe(deployment, replica_sets, pods)
    if result is None and stage.wait_reason != previous:
        print(f"Installed receiver staging {workload}: {stage.wait_reason}", file=sys.stderr)
    return result

def selected_pod(scope, workload):
    _, pod = selected_pod_observation(scope, workload)
    return pod["metadata"]["name"]
