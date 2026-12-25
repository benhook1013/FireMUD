"""Publish only the issuer source qualified by the current isolated installation owner."""

import hashlib
import json
import os
import re
import socket
import stat
import struct
import sys
import time
from contextlib import contextmanager
from dataclasses import dataclass
from pathlib import Path
from uuid import UUID

from kind_installation_hold import KindInstallationHold, publish_hold_digest
from kind_installed_issuer_layout import installed_issuer_layout
from kind_login_coordination_hold import private_coordination_socket, serve_coordination_during_play
from kind_serial_hold import bind_post_open_owner_read, post_open_read_seconds

_SCHEMA = "firemud-kind-issuer-coordination-hold/v1"
_REGISTRY = "run-owned-issuer-bootstrap-script-catalog/v1"
_SCRIPT_ID = "game-session.issuer-bootstrap-partition-build.v1"
_SCRIPT = "game-session-issuer-bootstrap-partition-build"
_ISSUER = "firemud-account-service"
_DIGEST = re.compile(r"sha256:[0-9a-f]{64}\Z")
_NATIVE_ID = re.compile(r"[0-9a-f]{40}\Z")
ISSUER_EXCHANGE_SECONDS = 240

_COMPLETION_FILE = "qualified-completion-digest"
_COMPLETION_COMMAND = "ISSUER-COMPLETE"
_COMPLETION_MAX = 800


def issuer_completion_digest(capability_digest, fields):
    """Bind the exact original owner tuple, not the transient CLOSE challenge."""
    return _digest(("firemud:installed-issuer-completion/v1:" + capability_digest
                    + ":" + " ".join(fields)).encode("ascii"))


def read_issuer_completion(path):
    """Read the same private, immutable owner witness without following aliases."""
    try:
        fd = os.open(path, os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
    except FileNotFoundError:
        return None
    with os.fdopen(fd, "rb") as source:
        info = os.fstat(source.fileno())
        _require(stat.S_ISREG(info.st_mode) and stat.S_IMODE(info.st_mode) == 0o400
                 and info.st_uid == os.getuid() and os.path.samestat(info, path.lstat()))
        raw = source.read(73)
    _require(len(raw) == 72 and raw.endswith(b"\n"))
    digest = raw[:-1].decode("ascii")
    _require(_DIGEST.fullmatch(digest))
    return digest


class IssuerCompletionHold:
    """Only the issuer socket accepts an explicit post-CLOSE completion command."""

    def __init__(self, hold, require_current, capability_digest, request, layout_digest, witness_path):
        self.hold = hold
        self.require_current = require_current
        self.capability_digest = capability_digest
        self.request = request
        self.layout_digest = layout_digest
        self.witness_path = witness_path
        self.last_close = None
        self.completed_close = None

    @property
    def uncertain(self):
        return self.hold.uncertain

    def confirmed_close(self, challenge):
        self.last_close = challenge

    def complete(self, line):
        # The close challenge is never accepted as proof on its own. The owner explicitly
        # sends this only after its independently qualified operation returns successfully.
        fields = line.decode("ascii").removesuffix("\n").split(" ")
        _require(line.endswith(b"\n") and len(fields) == 11 and fields[0] == _COMPLETION_COMMAND)
        _, challenge, request, operation, epoch, anchor, layout, incarnation, partition, checkpoint, event = fields
        _require(not self.uncertain and re.fullmatch(r"[0-9a-f]{32}", challenge))
        if challenge == self.completed_close:
            # This only replays the acknowledgement of the immutable witness. The current
            # issuer partition can legitimately differ from its original bootstrap baseline.
            digest = issuer_completion_digest(self.capability_digest, fields[2:])
            _require(read_issuer_completion(self.witness_path) == digest)
            self.require_current()
            return digest
        _require(self.last_close is not None and challenge == self.last_close)
        # Any attempted completion of the exact closed scope consumes its challenge.
        # A refused or ambiguous retry must qualify a new scope and revalidate the original evidence.
        self.last_close = None
        _require(request == self.request and str(UUID(operation)) == operation and UUID(operation).int != 0
                 and re.fullmatch(r"[1-9][0-9]{0,19}", epoch)
                 and layout == self.layout_digest
                 and all(_DIGEST.fullmatch(value) for value in (anchor, layout, incarnation, partition, checkpoint))
                 and (event == "-" or _DIGEST.fullmatch(event)))
        self.require_current()
        digest = issuer_completion_digest(self.capability_digest, fields[2:])
        try:
            publish_hold_digest(self.witness_path, digest)
        except FileExistsError:
            _require(read_issuer_completion(self.witness_path) == digest)
        directory = os.open(self.witness_path.parent, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            os.fsync(directory)
        finally:
            os.close(directory)
        self.completed_close = challenge
        return digest

    def serve(self, connection, *, idle_seconds, stop_admission=None):
        connection.settimeout(idle_seconds)
        try:
            if connection.recv(1, socket.MSG_PEEK) != b"I":
                self.last_close = None
                self.hold.serve(connection, idle_seconds=idle_seconds, stop_admission=stop_admission,
                                on_close=self.confirmed_close)
                return
            peer = connection.getsockopt(socket.SOL_SOCKET, socket.SO_PEERCRED, struct.calcsize("3i"))
            _, uid, _ = struct.unpack("3i", peer)
            _require(uid == os.getuid() and (stop_admission is None or not stop_admission.is_set()))
            with connection.makefile("rb") as source:
                line = source.readline(_COMPLETION_MAX + 1)
                _require(len(line) <= _COMPLETION_MAX)
                self.complete(line)
            connection.sendall(b"OK ISSUER-COMPLETE\n")
        except (OSError, RuntimeError, ValueError):
            try:
                connection.sendall(b"UNAVAILABLE\n")
            except OSError:
                pass


def _require(condition):
    if not condition:
        raise ValueError("The installed issuer source differs from the held Coordination deployment")


def _digest(data):
    return "sha256:" + hashlib.sha256(data).hexdigest()


def _encode(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=True).encode("ascii")


def issuer_registry(resources: Path) -> str:
    """Bind the owned descriptor to the exact resource used by the typed issuer writer."""
    descriptor = (resources / "redis/scripts" / f"{_SCRIPT}.json").read_bytes()
    data = json.loads(descriptor)
    script_path = f"redis/lua/{_SCRIPT}.lua"
    script = (resources / script_path).read_bytes()
    script_sha = _digest(script)
    _require(data["scriptId"] == _SCRIPT_ID and data["resourcePath"] == script_path
             and data["owner"] == "game-session-service" and data["role"] == "COORDINATION"
             and data["principal"] == "gamesession_coord_app" and data["sha256"] == script_sha[7:])
    return _digest(_encode({"version": _REGISTRY, "descriptor": _digest(descriptor), "script": script_sha}))


@dataclass(frozen=True)
class IssuerStorageMember:
    pod_uid: str
    container_identity: str
    redis_run_id: str
    volume_uid: str
    claim_uid: str
    data_device: int
    data_inode: int
    aof_device: int
    aof_inode: int

    def __post_init__(self):
        for identity in (self.pod_uid, self.volume_uid, self.claim_uid):
            _require(str(UUID(identity)) == identity and UUID(identity).int != 0)
        _require(self.container_identity.startswith("containerd://")
                 and len(self.container_identity) > len("containerd://")
                 and _NATIVE_ID.fullmatch(self.redis_run_id)
                 and all(type(number) is int and number > 0 for number in (
                     self.data_device, self.data_inode, self.aof_device, self.aof_inode,
                 )))


@dataclass(frozen=True)
class IssuerDeploymentObservation:
    deployment: str
    generation: int
    node_uid: str
    redis_image: str
    members: tuple[IssuerStorageMember, IssuerStorageMember]
    ops_acl_digest: str
    observed_config_digest: str
    durable_probe_digest: str
    registry_digest: str

    def __post_init__(self):
        _require(bool(self.deployment) and type(self.generation) is int and self.generation > 0
                 and str(UUID(self.node_uid)) == self.node_uid and UUID(self.node_uid).int != 0
                 and bool(re.fullmatch(r"redis:[0-9.]+@sha256:[0-9a-f]{64}", self.redis_image))
                 and len(self.members) == 2 and len({entry.redis_run_id for entry in self.members}) == 2
                 and len({entry.volume_uid for entry in self.members}) == 2
                 and len({entry.pod_uid for entry in self.members}) == 2
                 and all(_DIGEST.fullmatch(value) for value in (
                     self.ops_acl_digest, self.observed_config_digest, self.durable_probe_digest, self.registry_digest,
                 )))

    def deployment_evidence(self, registry_version):
        return {
            "deploymentIdentity": self.deployment,
            "deploymentGeneration": str(self.generation),
            "canonicalNodeSet": sorted(m.pod_uid for m in self.members),
            "redisBuildIdentity": self.redis_image,
            "luaScriptRegistryVersion": registry_version,
            "luaScriptRegistryDigest": self.registry_digest,
            "startupState": "READY",
            "bootGeneration": _digest(_encode([m.redis_run_id for m in self.members])),
            "startupGeneration": _digest(_encode([
                self.node_uid, [[m.pod_uid, m.container_identity] for m in self.members]
            ])),
            "storageGeneration": _digest(_encode([
                [m.volume_uid, m.claim_uid, m.data_device, m.data_inode] for m in self.members
            ])),
            "aofGeneration": _digest(_encode([
                [m.volume_uid, m.aof_device, m.aof_inode] for m in self.members
            ])),
        }

    def exact_bytes(self, run, namespace, capability, layout):
        _require(layout == installed_issuer_layout(run, namespace, capability))
        payload = {
            "schema": _SCHEMA,
            "runId": run,
            "namespace": namespace,
            "issuerId": _ISSUER,
            "capabilitySha256": _digest(capability)[7:],
            "authorizedLayoutSha256": _digest(layout)[7:],
            "attestorBinding": "firemud-kind-run-owner:" + run,
            "targetDeploymentEvidence": self.deployment_evidence(_REGISTRY),
            "coordOpsRoAclDigest": self.ops_acl_digest,
            "coordRedisConfigObservedDigest": self.observed_config_digest,
        }
        payload["acceptedAttestationDigest"] = _digest(_encode({
            "issuerScope": payload,
            "durableProbeSha256": self.durable_probe_digest,
        }))
        return _encode(payload)


def seal_issuer_hold(endpoint, *, read_current, run, namespace, capability, layout, witness_path=None, window=None):
    """Bind an immutable transcript and reread the exact owner facts throughout each lease."""
    read_current = bind_post_open_owner_read(read_current)
    before = read_current()
    contents = before.exact_bytes(run, namespace, capability, layout)
    digest = _digest(contents)

    def require_current():
        endpoint.require_current()
        _require(read_current() == before)
        endpoint.require_current()

    require_current()
    endpoint.publish_digest(digest)
    require_current()
    hold = KindInstallationHold(
        contents, digest, require_current, diagnostic_scope="issuer", window=window,
        require_local_current=None if window is None else bind_post_open_owner_read(endpoint.require_current),
    )
    if witness_path is None:
        return hold
    capability_digest = _digest(capability)[7:]
    request = str(UUID(bytes=hashlib.md5(
        f"firemud:installed-issuer-bootstrap/v1:{capability_digest}".encode("ascii"),
        usedforsecurity=False).digest(), version=3))
    return IssuerCompletionHold(hold, require_current, capability_digest, request,
                                _digest(layout), witness_path)


@contextmanager
def serve_installed_issuer_hold(scope, owner, repo, root, require_custody, *, window=None):
    from kind_live_coordination_owner import read_installed_issuer_deployment

    certificate_scope = owner.protection.scope
    capability = (root / "capability.json").read_bytes()
    layout = (root / "coordination-hold/issuer-layout.json").read_bytes()
    registry = issuer_registry(repo / "services/game-session-service/src/main/resources")
    directory = root / "coordination-hold/issuer"
    directory.mkdir(mode=0o700)

    def read_current():
        started = time.monotonic()
        first_custody = deployment = None
        try:
            require_custody()
            first_custody = time.monotonic()
            observation = read_installed_issuer_deployment(scope, owner, registry)
            deployment = time.monotonic()
            require_custody()
            return observation
        finally:
            ended = time.monotonic()
            details = ""
            if first_custody is not None and deployment is not None:
                details = (
                    f" custody_before_ms={int((first_custody - started) * 1000)}"
                    f" deployment_ms={int((deployment - first_custody) * 1000)}"
                    f" custody_after_ms={int((ended - deployment) * 1000)}"
                )
            print(f"Installed issuer owner recheck took {ended - started:.3f}s{details}",
                  file=sys.stderr, flush=True)

    with private_coordination_socket(directory / "coordination.sock") as endpoint:
        hold = seal_issuer_hold(
            endpoint,
            read_current=read_current,
            run=certificate_scope.run_id,
            namespace=certificate_scope.namespace,
            capability=capability,
            layout=layout,
            witness_path=directory / _COMPLETION_FILE,
            window=window,
        )
        with serve_coordination_during_play(
            endpoint, hold, exchange_seconds=int(post_open_read_seconds(ISSUER_EXCHANGE_SECONDS)),
        ):
            yield
