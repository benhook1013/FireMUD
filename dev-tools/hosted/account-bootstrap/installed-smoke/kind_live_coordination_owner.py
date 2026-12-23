"""Wire actual native Redis and Kubernetes observations into the installed verifier."""

import http.client
import json
import socket
import ssl
import time
from base64 import b64decode
from contextlib import contextmanager
from dataclasses import replace
from hashlib import sha256
from tempfile import NamedTemporaryFile
from threading import Timer
from urllib.parse import quote, urlsplit
from uuid import UUID, uuid4

from kind_native_backing import require, run, write_private
from kind_serial_hold import (
    bound_post_open_socket,
    current_read_seconds,
    parallel_current_reads,
    post_open_read_deadline,
    post_open_read_seconds,
)


def _api_client(kube, cluster_name, artifacts):
    config = json.loads(run(kube + ["config", "view", "--raw", "--minify", "-o", "json"]))
    (selected,) = config["contexts"]
    (cluster,) = config["clusters"]
    (user,) = config["users"]
    require(
        selected["name"] == config["current-context"] == "kind-" + cluster_name
        and selected["context"]["cluster"] == cluster["name"]
        and selected["context"]["user"] == user["name"],
        "Installed API kubeconfig scope differs",
    )
    settings = cluster["cluster"]
    address = urlsplit(settings["server"])
    require(
        address.scheme == "https"
        and address.hostname == "127.0.0.1"
        and address.port
        and not (address.path or address.query or address.fragment or address.username or address.password)
        and not any(settings.get(option) for option in ("insecure-skip-tls-verify", "proxy-url", "tls-server-name")),
        "Installed API must be the isolated loopback Kind TLS endpoint",
    )
    credentials = user["user"]
    require(set(credentials) == {"client-certificate-data", "client-key-data"}, "Expected embedded Kind mTLS only")
    ca = b64decode(settings["certificate-authority-data"], validate=True).decode("ascii")
    context = ssl.create_default_context(cadata=ca)
    with NamedTemporaryFile(dir=artifacts) as private_pem:
        private_pem.write(
            b64decode(credentials["client-certificate-data"], validate=True)
            + b"\n"
            + b64decode(credentials["client-key-data"], validate=True)
        )
        private_pem.flush()
        context.load_cert_chain(private_pem.name)
    return address.port, context


_MAX_LIST_BYTES = 16 * 1024 * 1024


def _api_read_seconds(deadline):
    remaining = deadline - time.monotonic()
    if remaining <= 0:
        raise TimeoutError("Installed API list read exceeded its deadline")
    return current_read_seconds(remaining)


@contextmanager
def _bound_api_read(connection, deadline):
    def interrupt():
        try:
            connection.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass

    timeout = _api_read_seconds(deadline)
    connection.settimeout(timeout)
    timer = Timer(timeout, interrupt)
    timer.daemon = True
    timer.start()
    try:
        yield
        _api_read_seconds(deadline)
    finally:
        timer.cancel()
        timer.join()


def read_current_kind_lists(client, paths):
    """Read one group of fixed resource and list paths over one authenticated Kind connection."""
    port, context = client
    host = "127.0.0.1"
    group_deadline = time.monotonic() + current_read_seconds(15)
    deadline = min(group_deadline, time.monotonic() + 8)
    connection = http.client.HTTPSConnection(host, port, context=context)
    documents = []
    try:
        with (
            socket.create_connection((host, port), timeout=_api_read_seconds(deadline)) as raw,
            context.wrap_socket(raw, server_hostname=host, do_handshake_on_connect=False) as tls,
        ):
            with _bound_api_read(tls, deadline):
                tls.do_handshake()
            connection.sock = tls
            for path in paths:
                require(connection.sock is tls, "Installed API list connection closed during its group")
                with _bound_api_read(tls, deadline):
                    connection.request("GET", path, headers={"Accept": "application/json"})
                    with connection.getresponse() as response:
                        length = response.length
                        require(response.status == 200 and (
                            response.chunked or type(length) is int and 0 < length <= _MAX_LIST_BYTES
                        ), "Installed API list response status or size differs")
                        payload = response.read(_MAX_LIST_BYTES + 1)
                        require(0 < len(payload) <= _MAX_LIST_BYTES and (length is None or length == len(payload)),
                                "Installed API list response is empty, oversized or incomplete")
                    documents.append(json.loads(payload))
                deadline = min(group_deadline, time.monotonic() + 8)
    except (http.client.HTTPException, UnicodeError, ValueError, RecursionError):
        raise ValueError("Installed API list response is unavailable or invalid") from None
    finally:
        connection.close()
    return tuple(documents)


def _read_coordination_resources(api, node, members, fence):
    core = "/api/v1"
    dev = f"{core}/namespaces/dev"
    policy = "/apis/admissionregistration.k8s.io/v1"
    selectors = {
        "anchor": f"{core}/namespaces/kube-system",
        "namespace": dev,
        "node": f"{core}/nodes/{quote(node, safe='')}",
        "pods": f"{dev}/pods",
        "endpoint_slices": "/apis/discovery.k8s.io/v1/namespaces/dev/endpointslices",
        "primary_service": f"{dev}/services/redis-coord",
        "fence_policy": f"{policy}/validatingadmissionpolicies/{quote(fence, safe='')}",
        "fence_binding": f"{policy}/validatingadmissionpolicybindings/{quote(fence, safe='')}",
    }
    grouped = {
        "secrets": {
            pin.secret_name: f"{dev}/secrets/{quote(pin.secret_name, safe='')}" for pin in members
        },
        "claims": {
            pin.claim_name: f"{dev}/persistentvolumeclaims/{quote(pin.claim_name, safe='')}"
            for pin in members
        },
        "volumes": {
            pin.claim.volume_name: f"{core}/persistentvolumes/{quote(pin.claim.volume_name, safe='')}"
            for pin in members
        },
    }
    paths = (*selectors.values(), *(path for group in grouped.values() for path in group.values()))
    responses = dict(zip(paths, read_current_kind_lists(api, paths), strict=True))
    current = {name: responses[path] for name, path in selectors.items()}
    current.update({
        name: {key: responses[path] for key, path in group.items()} for name, group in grouped.items()
    })
    return current


def _dry_run(client, probe):
    port, context = client
    connection = http.client.HTTPSConnection("127.0.0.1", port, context=context, timeout=post_open_read_seconds(5))
    try:
        # Post-OPEN only: connect with the capped timeout, then interrupt the
        # exact connected socket at the receiver deadline even during trickle.
        bound_socket = None
        if post_open_read_deadline() is not None:
            connection.timeout = post_open_read_seconds(5)
            connection.connect()
            bound_socket = connection.sock
            require(bound_socket is not None, "Installed fence response lost its bounded socket")
        with bound_post_open_socket(bound_socket):
            connection.request(
                "POST",
                "/api/v1/namespaces/dev/configmaps?dryRun=All",
                body=json.dumps(probe),
                headers={"Content-Type": "application/json", "Accept": "application/json"},
            )
            if bound_socket is not None:
                bound_socket.settimeout(post_open_read_seconds(5))
            response = connection.getresponse()
            if bound_socket is not None:
                bound_socket.settimeout(post_open_read_seconds(5))
            payload = response.read(65537)
            post_open_read_seconds(5)
            require(len(payload) <= 65536 and response.status == 403, "Installed fence did not deny the server dry-run")
            return json.loads(payload)
    finally:
        connection.close()


def _configuration_digest(protection, current):
    configuration = json.dumps(
        {
            "deployment": protection.scope.protected_binding_id,
            "generation": protection.generation,
            "primary": dict(current.native.primary_configuration),
            "replica": dict(current.native.replica_configuration),
        },
        sort_keys=True,
        separators=(",", ":"),
    ).encode("ascii")
    return "sha256:" + sha256(configuration).hexdigest()


def read_installed_issuer_deployment(scope, owner, registry_digest):
    """Recheck the actual retained Pods, TLS, config, AOF and exact volume incarnations."""
    from kind_installed_issuer_hold import IssuerDeploymentObservation, IssuerStorageMember

    require(owner.issuer_ops_digest is not None, "Issuer ops policy has no verified observation")
    current = owner.read_verified_current()
    members = []
    pins = (owner.members["redis-coord"], owner.members["redis-coord-replica"])
    run_ids = (current.native.primary_run_id, current.native.replica_run_id)
    paths = [pin.backing_path + "/appendonlydir" for pin in pins]
    rows = run(
        scope.dock + ["stat", "-c", "%F:%d:%i:%u:%g", "--", *paths],
        timeout=current_read_seconds(5),
    ).splitlines()
    for pin, redis_run_id, row in zip(pins, run_ids, rows, strict=True):
        device, inode = pin.backing_identity
        metadata = row.split(":")
        require(len(metadata) == 5 and metadata[0] == "directory" and metadata[-2:] == ["999", "999"],
                "The retained Redis AOF directory is not on the expected owner backing")
        members.append(IssuerStorageMember(
            pin.pod_uid, pin.container_id, redis_run_id, pin.claim.volume_uid, pin.claim.claim_uid,
            device, inode, int(metadata[1]), int(metadata[2]),
        ))
    owner.require_exclusion()
    return IssuerDeploymentObservation(
        owner.protection.scope.protected_binding_id, owner.protection.generation, owner.node_uid,
        owner.transport.image, tuple(members), owner.issuer_ops_digest,
        _configuration_digest(owner.protection, current),
        "sha256:" + owner.retained_aof.readback_sha256, registry_digest,
    )


def build_coordination_owner(
    scope,
    installation,
    *,
    installation_digest,
    fence_name,
    fence_policy_identity,
    fence_binding_identity,
    fenced_volumes,
    primary_forward_port,
    replica_forward_port,
    require_exclusion,
    migration_redis_run_id,
    owner_images=None,
):
    """Bind observations after terminal LOGIN and hold custody through final delivery.

    require_exclusion must raise if the owner loses mutation exclusion or the
    independently owned Pod forwards. No replacement or restore path may
    proceed while the returned readback is in service.
    """
    from kind_coordination_live_readback import CoordinationOwnerReadback, CoordinationReadback
    from kind_coordination_native import CoordinationNativeProbe
    from kind_login_coordination_hold import CoordinationProtection
    from kind_play_mutation_fence import denial_probe, render_fence

    api = _api_client(scope.kube, scope.cluster, scope.artifacts)
    identity_paths = (
        "/api/v1/namespaces/kube-system",
        "/api/v1/namespaces/dev",
        f"/api/v1/nodes/{quote(scope.node, safe='')}",
    )

    def held():
        parallel_current_reads(
            exclusion=require_exclusion,
            scope=lambda: scope.check_scope(
                cap_timeout=current_read_seconds,
                read_identities=lambda: read_current_kind_lists(api, identity_paths),
            ),
        )

    held()
    run_scope = installation.run_scope
    require(
        run_scope.run_id == scope.cluster
        and str(run_scope.cluster_uid) == scope.cluster_uid
        and str(run_scope.namespace_uid) == scope.namespace_uid
        and installation.receipt["nodeUid"] == scope.node_uid,
        "Redis installation belongs to another run",
    )
    protection = CoordinationProtection(run_scope, installation_digest, fence_policy_identity.generation)
    fenced_volumes = tuple(fenced_volumes)
    policy, _ = render_fence(fence_name, scope.node, fenced_volumes)
    probe = denial_probe(policy)
    native = CoordinationNativeProbe(
        installation.transport, installation.owner, primary_forward_port, replica_forward_port
    )
    dispatch_epoch = uuid4()
    members = dict(installation.members)
    for name, member in members.items():
        pod = scope.check_pod(name, member.pod_uid, installation.transport.image)
        require(
            pod["status"]["containerStatuses"][0]["containerID"] == member.container_id,
            "Redis container changed before owner dispatch",
        )
    retained = native.capture_retained_aof(dispatch_epoch, migration_redis_run_id)
    held()

    def owned_backing(path):
        require(path in {member.backing_path for member in members.values()}, "Unexpected Redis backing directory")
        observed = run(
            scope.dock + ["stat", "-c", "%d:%i:%u:%g:%a", path], timeout=current_read_seconds(50),
        ).strip()
        current_read_seconds(50)
        device, inode, owner, group, mode = observed.split(":")
        require((owner, group, mode) == ("999", "999", "700"), "Retained Redis directory ownership differs")
        return scope.node_uid, (int(device), int(inode))

    def read_current(challenge):
        # The owner invokes held immediately before and after this private readback.
        observed = parallel_current_reads(
            resources=lambda: _read_coordination_resources(api, scope.node, members.values(), fence_name),
            fence_denial=lambda: _dry_run(api, probe),
            native=native.read_current,
        )
        resources = observed.pop("resources")
        anchor = resources.pop("anchor")
        return CoordinationReadback(
            challenge,
            dispatch_epoch,
            UUID(anchor["metadata"]["uid"]),
            **resources,
            **observed,
        )

    owner = CoordinationOwnerReadback(
        protection,
        installation.transport,
        dispatch_epoch,
        retained,
        scope.node,
        scope.node_uid,
        members,
        installation.endpoint,
        installation.endpoint_slice_uid,
        fence_name,
        fence_policy_identity,
        fence_binding_identity,
        fenced_volumes,
        held,
        read_current,
        owned_backing,
        owner_images,
    )
    if installation.transport.installed_issuer_bootstrap:
        owner()
        digest = native.verify_installed_ops_policy(retained)
        current = owner.read_verified_current()
        # This receipt contains native deployment facts for the issuer consumer. It carries
        # no application credential, authority decision or replacement permission.
        write_private(
            scope.artifacts / "installed-issuer-coordination-observation.json",
            json.dumps(
                {
                    "runId": run_scope.run_id,
                    "namespaceUid": str(run_scope.namespace_uid),
                    "deployment": run_scope.protected_binding_id,
                    "fenceGeneration": protection.generation,
                    "installedImage": installation.transport.image,
                    "primaryPodUid": members["redis-coord"].pod_uid,
                    "replicaPodUid": members["redis-coord-replica"].pod_uid,
                    "primaryRedisRunId": retained.primary_run_id,
                    "replicaRedisRunId": retained.replica_run_id,
                    "opsPolicySha256": digest,
                    "observedConfigurationSha256": _configuration_digest(protection, current),
                    "aofProbeReadbackSha256": retained.readback_sha256,
                },
                sort_keys=True,
                separators=(",", ":"),
            ),
        )
        held()
        def require_initial_account_access(tenant_tag, account_id, state_namespace):
            held()
            native.verify_installed_initial_account_access(retained, tenant_tag, account_id, state_namespace)
            held()

        def read_installed_region_custody(region_ids, actor_runtime_id):
            held()
            types = native.read_installed_region_work_types(retained, region_ids, actor_runtime_id)
            recovery = native.verify_installed_recovery_exclusion(retained, types[0][0])
            held()
            return types, recovery

        owner = replace(
            owner, issuer_ops_digest=digest,
            require_initial_account_access=require_initial_account_access
            if installation.transport.installed_initial_account_barrier else None,
            read_installed_region_custody=read_installed_region_custody
            if installation.transport.installed_original_new_final else None,
        )
    return owner
