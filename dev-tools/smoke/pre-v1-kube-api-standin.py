#!/usr/bin/env python3
"""Pre-v1 stand-in for the Kubernetes API that Account's JWT signer lifecycle reads.

Compose smoke only; production trust and readiness are not qualified. It serves the fixed endpoints in
AccountJwtJwksApiBinding.ApiCall over TLS with one bearer token: SelfSubjectReview, the
kube-system and target namespaces, and the jwt-jwks ConfigMap with resourceVersion CAS. A real
cluster API and its RBAC are owed before v1.
"""

import argparse
import hmac
import json
import os
import re
import shutil
import ssl
import stat
import tempfile
import threading
import time
import urllib.parse
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

CONFIG_MAP_NAME = "jwt-jwks"
CONFIG_MAP_DATA_KEYS = frozenset({"jwks.json", "jwt-generation.json"})
PROJECTION_STATE_FILE = "..configmap-state.json"
POD_TEMPLATE_HASH = "standin1"
RUNTIME_CONFIG_ENV = "FIREMUD_JWT_VERIFIER_CONFIG"


def runtime_config(validator):
    profiles = sorted(
        ({"audience": p["audience"], "tokenProfile": p["tokenProfile"]} for p in validator["profiles"]),
        key=lambda p: (p["tokenProfile"], p["audience"]),
    )
    return json.dumps(
        {
            "algorithm": "RS256",
            "jwksUri": validator["jwksUri"],
            "maxCacheAgeSeconds": validator["maxCacheAgeSeconds"],
            "profiles": profiles,
        },
        sort_keys=True,
        separators=(",", ":"),
    )


def pod_template(validator, extra_labels):
    labels = dict(validator["selector"])
    labels.update(extra_labels)
    return {
        "metadata": {"labels": labels},
        "spec": {
            "containers": [
                {
                    "name": validator["containerName"],
                    "image": validator["image"],
                    "env": [{"name": RUNTIME_CONFIG_ENV, "value": runtime_config(validator)}],
                }
            ]
        },
    }


class Validators:
    """Deployment, ReplicaSet and Pods for each validator in the protected inventory binding."""

    def __init__(self, inventory_file, namespace):
        self.namespace = namespace
        self.by_deployment = {}
        self.by_replica_set = {}
        self.by_selector = {}
        if not inventory_file:
            return
        with open(inventory_file, encoding="utf-8") as handle:
            inventory = json.load(handle)
        for validator in inventory["validators"]:
            replica_set = validator["deploymentName"] + "-" + POD_TEMPLATE_HASH
            replica_set_uid = str(uuid.uuid5(uuid.NAMESPACE_URL, "rs/" + validator["deploymentUid"]))
            self.by_deployment[validator["deploymentName"]] = validator
            self.by_replica_set[replica_set] = (validator, replica_set_uid)
            selector = ",".join(f"{k}={v}" for k, v in sorted(validator["selector"].items()))
            self.by_selector[selector] = (validator, replica_set, replica_set_uid)

    def deployment(self, name):
        validator = self.by_deployment.get(name)
        if validator is None:
            return None
        replicas = validator["replicas"]
        return {
            "apiVersion": "apps/v1",
            "kind": "Deployment",
            "metadata": {
                "name": name,
                "namespace": self.namespace,
                "uid": validator["deploymentUid"],
                "resourceVersion": "1",
                "generation": 1,
            },
            "spec": {
                "replicas": replicas,
                "selector": {"matchLabels": dict(validator["selector"])},
                "template": pod_template(validator, {}),
            },
            "status": {
                "observedGeneration": 1,
                "replicas": replicas,
                "updatedReplicas": replicas,
                "readyReplicas": replicas,
                "availableReplicas": replicas,
            },
        }

    def replica_set(self, name):
        entry = self.by_replica_set.get(name)
        if entry is None:
            return None
        validator, uid = entry
        labels = {"pod-template-hash": POD_TEMPLATE_HASH}
        selector = dict(validator["selector"])
        selector.update(labels)
        return {
            "apiVersion": "apps/v1",
            "kind": "ReplicaSet",
            "metadata": {
                "name": name,
                "namespace": self.namespace,
                "uid": uid,
                "resourceVersion": "1",
                "generation": 1,
                "ownerReferences": [
                    {
                        "apiVersion": "apps/v1",
                        "kind": "Deployment",
                        "name": validator["deploymentName"],
                        "uid": validator["deploymentUid"],
                        "controller": True,
                    }
                ],
            },
            "spec": {
                "replicas": validator["replicas"],
                "selector": {"matchLabels": selector},
                "template": pod_template(validator, labels),
            },
            "status": {"observedGeneration": 1, "replicas": validator["replicas"],
                       "readyReplicas": validator["replicas"]},
        }

    def pods(self, selector):
        entry = self.by_selector.get(selector)
        items = []
        if entry is not None:
            validator, replica_set, replica_set_uid = entry
            digest = validator["image"].rsplit("@", 1)[1]
            template = pod_template(validator, {"pod-template-hash": POD_TEMPLATE_HASH})
            for index, pin in enumerate(validator["receiverPods"]):
                items.append(
                    {
                        "apiVersion": "v1",
                        "kind": "Pod",
                        "metadata": {
                            "name": f"{replica_set}-{index}",
                            "namespace": self.namespace,
                            "uid": pin["podUid"],
                            "resourceVersion": "1",
                            "labels": template["metadata"]["labels"],
                            "ownerReferences": [
                                {
                                    "apiVersion": "apps/v1",
                                    "kind": "ReplicaSet",
                                    "name": replica_set,
                                    "uid": replica_set_uid,
                                    "controller": True,
                                }
                            ],
                        },
                        "spec": template["spec"],
                        "status": {
                            "phase": "Running",
                            "podIP": pin["podIp"],
                            "conditions": [{"type": "Ready", "status": "True"}],
                            "containerStatuses": [
                                {
                                    "name": validator["containerName"],
                                    "ready": True,
                                    "imageID": "docker-pullable://standin@" + digest,
                                }
                            ],
                        },
                    }
                )
        return {"apiVersion": "v1", "kind": "PodList", "metadata": {"resourceVersion": "1"},
                "items": items}


class State:
    def __init__(self, args):
        self.lock = threading.Lock()
        self.username = args.username
        self.namespace = args.namespace
        self.namespace_uid = args.namespace_uid
        self.cluster_uid = args.cluster_uid
        with open(args.token_file, encoding="ascii") as token_file:
            self.token = token_file.read().strip()
        self.config_map_uid = args.config_map_uid
        self.projection_dir = args.projection_dir
        self.validators = Validators(args.inventory, args.namespace)
        self.resource_version = 1
        # Helm seeds the public ConfigMap with an empty key set; Account enrolls against it.
        self.data = {"jwks.json": json.dumps({"keys": []}, separators=(",", ":"))}

    @staticmethod
    def valid_data(data):
        if not isinstance(data, dict) or "jwks.json" not in data or not data.keys() <= CONFIG_MAP_DATA_KEYS:
            return False
        if any(not isinstance(value, str) for value in data.values()):
            return False
        try:
            jwks = json.loads(data["jwks.json"])
            marker = json.loads(data["jwt-generation.json"]) if "jwt-generation.json" in data else {}
        except ValueError:
            return False
        return isinstance(jwks, dict) and isinstance(jwks.get("keys"), list) and isinstance(marker, dict)

    def identity(self):
        return [self.cluster_uid, self.namespace_uid, self.namespace, self.config_map_uid]

    def restore_or_seed(self):
        if not self.projection_dir:
            return
        current = os.path.join(self.projection_dir, "..data")
        if not os.path.lexists(current):
            if not self._can_seed_projection():
                raise ValueError(
                    "Projected ConfigMap contains retained data without a current pointer; "
                    "restore the projection before starting the stand-in"
                )
            self.project(self.data, self.resource_version)
            return
        generation = os.readlink(current)
        if not re.fullmatch(r"\.\.[1-9][0-9]*_[a-z0-9_]+", generation):
            raise ValueError("Unexpected projected ConfigMap generation")
        with open(os.path.join(current, PROJECTION_STATE_FILE), encoding="utf-8") as handle:
            retained = json.load(handle)
        version = retained["version"]
        data = retained["data"]
        if (
            retained["identity"] != self.identity()
            or type(version) is not int
            or str(version) != generation[2:].split("_", 1)[0]
            or not self.valid_data(data)
        ):
            raise ValueError("Unexpected projected ConfigMap state")
        for key, value in data.items():
            link = os.path.join(self.projection_dir, key)
            if not os.path.islink(link) or os.readlink(link) != os.path.join("..data", key):
                raise ValueError("Unexpected projected ConfigMap key link")
            # Compare the bytes projection actually represents, not universal-newline text.
            with open(link, encoding="utf-8", newline="") as handle:
                if handle.read() != value:
                    raise ValueError("Projected ConfigMap data disagrees with retained state")
        self.data, self.resource_version = data, version

    def _can_seed_projection(self):
        # mkdtemp creates a private directory before the first publication
        # writes anything. A crash in that window may leave the empty
        # directory behind. Ignore it without removing or traversing links.
        flags = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
        root = os.open(self.projection_dir, flags)
        try:
            with os.scandir(root) as entries:
                for entry in entries:
                    if not re.fullmatch(r"\.\.1_[a-z0-9_]{8}", entry.name) or not entry.is_dir(
                        follow_symlinks=False
                    ):
                        return False
                    directory = os.open(entry.name, flags, dir_fd=root)
                    try:
                        info = os.fstat(directory)
                        if info.st_uid != os.geteuid() or stat.S_IMODE(info.st_mode) != 0o700:
                            return False
                        with os.scandir(directory) as children:
                            if next(children, None) is not None:
                                return False
                    finally:
                        os.close(directory)
            return True
        finally:
            os.close(root)

    def _owned_projection(self, root, name):
        if not isinstance(name, str) or not re.fullmatch(r"\.\.[1-9][0-9]*_[a-z0-9_]+", name):
            return None
        flags = os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW
        try:
            directory = os.open(os.path.join(root, name), flags)
            try:
                info = os.fstat(directory)
                if info.st_uid != os.geteuid() or stat.S_IMODE(info.st_mode) != 0o755:
                    return None
                fd = os.open(PROJECTION_STATE_FILE, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK, dir_fd=directory)
                with os.fdopen(fd, encoding="utf-8") as handle:
                    state_info = os.fstat(handle.fileno())
                    if not stat.S_ISREG(state_info.st_mode) or state_info.st_uid != os.geteuid():
                        return None
                    retained = json.load(handle)
                if (
                    not isinstance(retained, dict)
                    or retained.get("identity") != self.identity()
                    or str(retained.get("version")) != name[2:].split("_", 1)[0]
                    or not self.valid_data(retained.get("data"))
                ):
                    return None
                if set(os.listdir(directory)) != {PROJECTION_STATE_FILE, *retained["data"]}:
                    return None
                return retained, [name, info.st_dev, info.st_ino]
            finally:
                os.close(directory)
        except (OSError, ValueError):
            return None

    def project(self, data, resource_version):
        """Publish public files and retained CAS state with one AtomicWriter symlink swap."""
        if not self.projection_dir:
            return
        root = self.projection_dir
        current = os.path.join(root, "..data")
        previous = os.readlink(current) if os.path.lexists(current) else None
        if previous is not None and not re.fullmatch(r"\.\.[1-9][0-9]*_[a-z0-9_]+", previous):
            raise ValueError("Unexpected projected ConfigMap generation")
        prior = self._owned_projection(root, previous)
        expired = prior[0].get("previous") if prior else None
        version = tempfile.mkdtemp(prefix=f"..{resource_version}_", dir=root)
        generation = os.path.basename(version)
        data_tmp = os.path.join(root, f"..data_tmp_{generation.removeprefix('..')}")
        created_links = []
        try:
            for key, value in data.items():
                with open(os.path.join(version, key), "w", encoding="utf-8", newline="") as handle:
                    handle.write(value)
                os.chmod(os.path.join(version, key), 0o444)
            state_path = os.path.join(version, PROJECTION_STATE_FILE)
            with open(state_path, "w", encoding="utf-8") as handle:
                json.dump(
                    {
                        "identity": self.identity(),
                        "version": resource_version,
                        "data": data,
                        "previous": prior[1] if prior else None,
                    },
                    handle,
                )
            os.chmod(state_path, 0o600)
            # Do not leave a readable empty generation if interrupted before the first write.
            os.chmod(version, 0o755)
            for key in data:
                link = os.path.join(root, key)
                target = os.path.join("..data", key)
                if not os.path.lexists(link):
                    os.symlink(target, link)
                    created_links.append((link, target))
                elif os.readlink(link) != target:
                    raise ValueError("Unexpected projected ConfigMap key link")
            os.symlink(generation, data_tmp)
            created_links.append((data_tmp, generation))
            os.replace(data_tmp, current)
        except (OSError, ValueError):
            # An I/O failure might make the result uncertain. Keep a published
            # generation (or one that cannot be checked) rather than unlink it.
            try:
                unpublished = os.readlink(current) != generation
            except FileNotFoundError:
                unpublished = True
            except OSError:
                unpublished = False
            if unpublished:
                for link, target in reversed(created_links):
                    try:
                        if os.readlink(link) == target:
                            os.unlink(link)
                    except OSError:
                        # Preserve the original failure; unresolved artifacts
                        # make the next startup fail closed instead of reseeding.
                        pass
                shutil.rmtree(version, ignore_errors=True)
            raise
        # A reader may have resolved ..data immediately before its swap.
        # Keep that entire generation; prune only our recorded older one.
        if isinstance(expired, list) and len(expired) == 3 and expired[0] not in (previous, generation):
            owned = self._owned_projection(root, expired[0])
            try:
                still_current = os.readlink(current) == generation
            except OSError:
                still_current = False
            if still_current and owned is not None and owned[1] == expired:
                shutil.rmtree(os.path.join(root, expired[0]), ignore_errors=True)

    def config_map(self):
        return {
            "apiVersion": "v1",
            "kind": "ConfigMap",
            "metadata": {
                "name": CONFIG_MAP_NAME,
                "namespace": self.namespace,
                "uid": self.config_map_uid,
                "resourceVersion": str(self.resource_version),
            },
            "data": dict(self.data),
        }


def namespace_body(name, uid):
    return {
        "apiVersion": "v1",
        "kind": "Namespace",
        "metadata": {"name": name, "uid": uid},
        "status": {"phase": "Active"},
    }


def make_handler(state):
    class Handler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt, *args):
            return

        def reply(self, status, body, *, close=False):
            raw = json.dumps(body).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(raw)))
            if close:
                self.close_connection = True
                self.send_header("Connection", "close")
            self.end_headers()
            self.wfile.write(raw)

        def authorized(self):
            supplied = self.headers.get("Authorization", "")
            return hmac.compare_digest(supplied, "Bearer " + state.token)

        def body(self):
            lengths = self.headers.get_all("Content-Length", [])
            if (
                self.headers.get_all("Transfer-Encoding")
                or len(lengths) != 1
                or not re.fullmatch(r"[1-9][0-9]{0,9}", lengths[0])
            ):
                self.reply(400, {"kind": "Status", "code": 400}, close=True)
                return None
            size = int(lengths[0])
            if size > MAX_BODY_BYTES:
                self.reply(413, {"kind": "Status", "code": 413}, close=True)
                return None
            deadline = time.monotonic() + BODY_TIMEOUT_SECONDS
            previous_timeout = self.connection.gettimeout()
            data = bytearray()
            status = 400
            try:
                while len(data) < size:
                    remaining = deadline - time.monotonic()
                    if remaining <= 0:
                        raise TimeoutError
                    self.connection.settimeout(remaining if previous_timeout is None else min(remaining, previous_timeout))
                    # read1 performs at most one raw read. Recalculate time
                    # between reads rather than relying on inactivity alone.
                    chunk = self.rfile.read1(min(size - len(data), 64 << 10))
                    if time.monotonic() >= deadline:
                        raise TimeoutError
                    if not chunk:
                        break
                    data.extend(chunk)
                if len(data) == size:
                    return data
            except TimeoutError:
                status = 408
            except OSError:
                pass
            finally:
                self.connection.settimeout(previous_timeout)
            self.reply(status, {"kind": "Status", "code": status}, close=True)
            return None

        def do_GET(self):
            if not self.authorized():
                return self.reply(401, {"kind": "Status", "code": 401})
            if self.path == "/api/v1/namespaces/kube-system":
                return self.reply(200, namespace_body("kube-system", state.cluster_uid))
            if self.path == "/api/v1/namespaces/" + state.namespace:
                return self.reply(200, namespace_body(state.namespace, state.namespace_uid))
            if self.path == f"/api/v1/namespaces/{state.namespace}/configmaps/{CONFIG_MAP_NAME}":
                with state.lock:
                    snapshot = state.config_map()
                return self.reply(200, snapshot)
            apps = f"/apis/apps/v1/namespaces/{state.namespace}/"
            found = None
            if self.path.startswith(apps + "deployments/"):
                found = state.validators.deployment(self.path[len(apps + "deployments/"):])
            elif self.path.startswith(apps + "replicasets/"):
                found = state.validators.replica_set(self.path[len(apps + "replicasets/"):])
            elif self.path.startswith(f"/api/v1/namespaces/{state.namespace}/pods?"):
                query = urllib.parse.parse_qs(urllib.parse.urlsplit(self.path).query)
                found = state.validators.pods(query.get("labelSelector", [""])[0])
            if found is not None:
                return self.reply(200, found)
            return self.reply(404, {"kind": "Status", "code": 404})

        def do_POST(self):
            if not self.authorized():
                return self.reply(401, {"kind": "Status", "code": 401}, close=True)
            if self.body() is None:
                return
            if self.path == "/apis/authentication.k8s.io/v1/selfsubjectreviews":
                return self.reply(
                    201,
                    {
                        "apiVersion": "authentication.k8s.io/v1",
                        "kind": "SelfSubjectReview",
                        "status": {"userInfo": {"username": state.username}},
                    },
                )
            return self.reply(404, {"kind": "Status", "code": 404})

        def do_PATCH(self):
            if not self.authorized():
                return self.reply(401, {"kind": "Status", "code": 401}, close=True)
            if self.path != f"/api/v1/namespaces/{state.namespace}/configmaps/{CONFIG_MAP_NAME}":
                return self.reply(404, {"kind": "Status", "code": 404}, close=True)
            if self.headers.get("Content-Type") != "application/merge-patch+json":
                return self.reply(415, {"kind": "Status", "code": 415}, close=True)
            body = self.body()
            if body is None:
                return
            try:
                patch = json.loads(body)
            except ValueError:
                return self.reply(400, {"kind": "Status", "code": 400})
            if not isinstance(patch, dict):
                return self.reply(400, {"kind": "Status", "code": 400})
            metadata = patch.get("metadata", {})
            updates = patch.get("data")
            if (not isinstance(metadata, dict) or not isinstance(updates, dict)
                    or not updates or not updates.keys() <= CONFIG_MAP_DATA_KEYS):
                return self.reply(400, {"kind": "Status", "code": 400})
            with state.lock:
                status, response = self.apply_config_map_patch(metadata, updates)
            return self.reply(status, response)

        def apply_config_map_patch(self, metadata, updates):
            """Build a response while holding the ConfigMap state lock."""
            if metadata.get("uid") not in (None, state.config_map_uid):
                return 409, {"kind": "Status", "code": 409}
            expected = metadata.get("resourceVersion")
            if expected != str(state.resource_version):
                return 409, {"kind": "Status", "code": 409}
            candidate = state.data | updates
            if not state.valid_data(candidate):
                return 400, {"kind": "Status", "code": 400}
            version = state.resource_version + 1
            try:
                state.project(candidate, version)
            except (OSError, ValueError):
                return 500, {"kind": "Status", "code": 500}
            state.data, state.resource_version = candidate, version
            return 200, state.config_map()

    return Handler


HANDSHAKE_TIMEOUT_SECONDS = 5
HTTP_IO_TIMEOUT_SECONDS = 5
BODY_TIMEOUT_SECONDS = 5
MAX_BODY_BYTES = 1 << 20


class TlsThreadingHTTPServer(ThreadingHTTPServer):
    def __init__(self, server_address, request_handler, tls_context):
        self.tls_context = tls_context
        super().__init__(server_address, request_handler)

    def process_request_thread(self, request, client_address):
        # Accept the raw connection in the listener; the bounded TLS handshake
        # belongs to this request's worker and cannot delay the next accept.
        connection = request
        try:
            request.settimeout(HANDSHAKE_TIMEOUT_SECONDS)
            connection = self.tls_context.wrap_socket(request, server_side=True)
            # Bound fixture HTTP request/response I/O after TLS, too.
            connection.settimeout(HTTP_IO_TIMEOUT_SECONDS)
        except OSError:
            connection.close()
            return
        super().process_request_thread(connection, client_address)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=6443)
    parser.add_argument("--cert", required=True)
    parser.add_argument("--key", required=True)
    parser.add_argument("--token-file", required=True)
    parser.add_argument("--username", required=True)
    parser.add_argument("--namespace", required=True)
    parser.add_argument("--namespace-uid", required=True)
    parser.add_argument("--cluster-uid", required=True)
    parser.add_argument("--config-map-uid", required=True)
    parser.add_argument("--projection-dir", help="directory mirroring jwt-jwks ConfigMap data")
    parser.add_argument("--inventory", help="protected validator inventory binding to serve")
    args = parser.parse_args()
    state = State(args)
    state.restore_or_seed()
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.minimum_version = ssl.TLSVersion.TLSv1_2
    context.load_cert_chain(args.cert, args.key)
    server = TlsThreadingHTTPServer(("0.0.0.0", args.port), make_handler(state), context)
    server.serve_forever()


if __name__ == "__main__":
    main()
