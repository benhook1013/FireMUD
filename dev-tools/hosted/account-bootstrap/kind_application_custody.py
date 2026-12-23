"""Fail-closed building blocks for one disposable application installer.

Only the trusted run process that exclusively owns the runner's Kubernetes,
container runtime and backing inputs may use this guard. The process must route
*all* its install mutations through the guard, and must never give app Pods,
background tools or external actors that authority. These helpers do not
establish host isolation, create a cluster, or authorize an existing one.
"""

import hashlib
import re
import socket
from collections.abc import Callable, Iterable
from contextlib import contextmanager
from dataclasses import dataclass
from threading import Lock, RLock

from kind_application_owner import KindApplicationOwner, KindApplicationOwnerUnavailable
from kind_installation_hold import KindInstallationHold
from kind_login_coordination_hold import CoordinationProtection, PrivateCoordinationSocket

_DIGEST = re.compile(r"sha256:[0-9a-f]{64}\Z")


class FixtureCustodyUnavailable(RuntimeError):
    """The installer cannot establish the required closed custody."""


def _require(condition: bool, message: str) -> None:
    if not condition:
        raise FixtureCustodyUnavailable(message)


class _GuardedHold:
    def __init__(self, hold: KindInstallationHold, scope_lock):
        self._hold = hold
        self._scope_lock = scope_lock

    @property
    def uncertain(self) -> bool:
        return self._hold.uncertain

    def serve(self, connection: socket.socket, *, idle_seconds: float = 120, stop_admission=None) -> None:
        # Exclude authenticated terminal teardown even between CURRENT queries.
        with self._scope_lock:
            self._hold.serve(connection, idle_seconds=idle_seconds, stop_admission=stop_admission)


class FixtureInstallationCustody:
    """Serialize the sole installer's mutations and permanently seal one generation.

    The supplied readback and terminal verifier belong to the trusted run
    owner, not World or a candidate image. This is not a lock against cluster
    administrators, workload controllers, node restarts, or external writers;
    an owner that cannot exclude those replacement paths must decline to seal.
    """

    def __init__(self, run_id: str, installation_digest: str | None = None):
        _require(type(run_id) is str and bool(run_id.strip()), "installation run identity is required")
        self._lock = RLock()
        self._scope_lock = Lock()
        self._phase = "installing"
        self._active_mutations = 0
        self._run_id = run_id
        self._owner: KindApplicationOwner | None = None
        self._digest = installation_digest
        self._verify_current: Callable[[], None] | None = None
        self._coordination_hold: KindInstallationHold | None = None
        self._world_hold: _GuardedHold | None = None
        self._post_open_world_active = False
        self._post_open_world_uncertain = False
        self._current_checks_started = 0
        self._current_check_passed = 0

    def mutate_installation(self, operation: Callable[[], object]) -> object:
        with self._lock:
            _require(self._phase == "installing", "installation is no longer mutable")
            self._active_mutations += 1
            try:
                return operation()
            finally:
                self._active_mutations -= 1

    def quarantine_uncertain_mutation(self) -> None:
        """Refuse further authority when an owned mutation has no terminal result."""
        with self._lock:
            _require(self._phase == "installing" and self._active_mutations > 0,
                     "no live installation mutation to quarantine")
            self._phase = "quarantined"

    def seal(self, operation_id: str, artifact: bytes,
             verify_exclusive_installation: Callable[[], None], *,
             installation_digest: str | None = None) -> _GuardedHold:
        """Bind the manifest only after the installer proves complete isolation."""
        with self._lock:
            _require(self._phase == "installing", "installation already sealed")
            _require(not self._active_mutations, "installation mutation is still active")
            # Neither a failed/uncertain seal nor a badly composed
            # verifier may unfreeze installation mutation.
            self._phase = "quarantined"
            digest = self._digest if installation_digest is None else installation_digest
            _require(digest is not None and (self._digest is None or self._digest == digest),
                     "installation digest differs from the retained pin")
            verify_exclusive_installation()
            hold = KindInstallationHold(artifact, digest, self.require_current)
            owner = KindApplicationOwner(self._run_id, digest)
            owner.acquire(operation_id)
            self._digest = digest
            self._owner = owner
            self._verify_current = verify_exclusive_installation
            self._phase = "sealed"
            self._world_hold = _GuardedHold(hold, self._scope_lock)
            return self._world_hold

    @contextmanager
    def track_post_open_world_hold(self, hold: _GuardedHold):
        """Keep an exact later World scope separate from first-OPEN cleanup evidence."""
        with self._scope_lock, self._lock:
            _require(self._phase == "sealed" and hold is self._world_hold
                     and not self._post_open_world_active, "post-OPEN World hold is unavailable")
            _require(not hold.uncertain, "post-OPEN work requires a clean World release")
            self._post_open_world_active = True
        try:
            yield
        finally:
            with self._scope_lock, self._lock:
                if hold.uncertain:
                    self._post_open_world_uncertain = True
                self._post_open_world_active = False

    def require_current(self) -> None:
        """Give every caller a complete check that began after it asked.

        Checks run one at a time. Callers that queued behind a running check share the next one.
        """
        asked_after = self._current_checks_started
        with self._lock:
            _require(self._phase == "sealed" and self._verify_current is not None,
                     "installation is not held")
            if self._current_check_passed > asked_after:
                return
            self._current_checks_started += 1
            check = self._current_checks_started
            try:
                self._verify_current()
            except Exception:
                self._phase = "quarantined"
                raise
            self._current_check_passed = check

    def bind_initial_login_coordination(
        self,
        endpoint: PrivateCoordinationSocket,
        protection: CoordinationProtection,
        read_redis_owner: Callable[[], CoordinationProtection],
    ) -> _GuardedHold:
        """Issue one listener for the configured Redis binding of this sealed installation.

        The installer pins protection from retained installation evidence. Its
        owner readback must confirm continued control of primary, replica and
        backing state, excluding every reset, restore and promotion path.
        All owner mutations still use this custody, including terminal teardown.
        """
        with self._scope_lock, self._lock:
            _require(self._phase == "sealed", "installation is not held")
            _require(self._coordination_hold is None, "initial LOGIN Coordination hold is already bound")
            _require(protection.scope.run_id == self._run_id
                     and protection.installation_digest == self._digest,
                     "Coordination protection differs from the sealed installation")
            artifact = protection.artifact()

            def require_protection_current() -> None:
                try:
                    endpoint.require_current()
                    self.require_current()
                    current = read_redis_owner()
                    _require(type(current) is CoordinationProtection and current == protection,
                             "retained Coordination protection changed")
                    endpoint.require_current()
                except Exception:
                    with self._lock:
                        self._phase = "quarantined"
                    raise

            require_protection_current()
            digest = f"sha256:{hashlib.sha256(artifact).hexdigest()}"
            endpoint.publish_digest(digest)
            hold = KindInstallationHold(
                artifact, digest, require_protection_current, diagnostic_scope="initial-login",
            )
            self._coordination_hold = hold
            return _GuardedHold(hold, self._scope_lock)

    def cleanup(self, verify_terminal: Callable[[], tuple[str, str, str]],
                remove_installation: Callable[[], None]) -> None:
        """Use exact terminal evidence; removals must tolerate partial completion."""
        with self._scope_lock, self._lock:
            _require(self._phase in ("sealed", "quarantined", "removing") and self._owner is not None,
                     "installation cannot be cleaned")
            # World can be terminal before an Account dispatch under a Redis lease.
            # Its receipt cannot prove a disconnected caller finished that work.
            _require(self._coordination_hold is None or not self._coordination_hold.uncertain,
                     "installation cannot be cleaned after an uncertain Coordination release")
            _require(not self._post_open_world_active and not self._post_open_world_uncertain,
                     "installation cannot be cleaned with an active or uncertain post-OPEN World hold")
            terminal = verify_terminal()
            _require(type(terminal) is tuple and len(terminal) == 3,
                     "exact terminal evidence is required")
            operation_id, digest, outcome = terminal
            try:
                self._owner.record_terminal(operation_id, digest, outcome)
                if self._phase != "removing":
                    self._owner.cleanup(digest)
                    self._phase = "removing"
            except KindApplicationOwnerUnavailable as exc:
                raise FixtureCustodyUnavailable("exact terminal evidence is required") from exc
            # Even an uncertain deletion attempt must not reopen the old seal.
            remove_installation()
            self._phase = "consumed"


@dataclass(frozen=True)
class OwnerObservedImage:
    """Exact CRI/containerd observation from the held fixture node."""

    runtime_image_id: str
    manifest_digest: str
    config_digest: str


@dataclass(frozen=True)
class OwnerImageIdentity:
    """Resolve only an independently witnessed alias of this exact container."""

    node: str
    node_uid: str
    pinned_configs: dict[str, str]
    observations: dict[tuple[str, str, str], OwnerObservedImage]

    def matches(self, node, pod_uid, container_id, image, runtime_image_id):
        if not self.node_uid or node != self.node or not runtime_image_id:
            return False
        row = self.observations.get((self.node_uid, pod_uid, container_id))
        expected_config = self.pinned_configs.get(image, "")
        _, separator, expected_manifest = image.rpartition("@")
        return (
            isinstance(row, OwnerObservedImage)
            and bool(separator)
            and _DIGEST.fullmatch(expected_manifest) is not None
            and _DIGEST.fullmatch(expected_config) is not None
            and row.runtime_image_id == runtime_image_id
            and row.manifest_digest == expected_manifest
            and row.config_digest == expected_config
        )


def matches_pinned_runtime_image(*, image, runtime_image_id, node, node_uid,
                                 pod_uid, container_id, owner_images=None):
    """Accept a direct digest or the exact held node's same-container alias."""
    if not isinstance(runtime_image_id, str) or not isinstance(image, str):
        return False
    _, marker, expected_digest = image.rpartition("@")
    if not marker or _DIGEST.fullmatch(expected_digest) is None:
        return False
    _, runtime_marker, runtime_digest = runtime_image_id.removeprefix("docker-pullable://").rpartition("@")
    if runtime_marker:
        return runtime_digest == expected_digest
    return (
        owner_images is not None
        and owner_images.node_uid == node_uid
        and owner_images.matches(node, pod_uid, container_id, image, runtime_image_id)
    )


def verify_fixed_pod_incarnations(
    expected: dict[str, dict[tuple[str, str], str]], live: Iterable[dict], namespace: str,
    *, owner_images: OwnerImageIdentity | None = None,
) -> dict[tuple[str, str, str], tuple[str, str]]:
    """Compare complete fixed Pods and all app/init members to an independent OCI plan.

    Return Pod UID/container ID pairs to pin and recheck under the owner hold.
    The owner still has to prevent independent actors from replacing Pods or
    their inputs, and compare the entire sealed identity on later checks.
    """
    observed = set()
    incarnations = {}
    for item in live:
        metadata, spec, status = (item[key] for key in ("metadata", "spec", "status"))
        pod, uid = metadata.get("name"), metadata.get("uid")
        _require(item.get("kind") == "Pod" and item.get("apiVersion") == "v1"
                 and metadata.get("namespace") == namespace
                 and pod in expected and pod not in observed
                 and isinstance(uid, str) and bool(uid)
                 and not metadata.get("ownerReferences") and not metadata.get("deletionTimestamp")
                 and spec.get("restartPolicy") == "Never"
                 and spec.get("automountServiceAccountToken") is False
                 and not spec.get("ephemeralContainers")
                 and not any(spec.get(key) for key in ("hostNetwork", "hostIPC", "hostPID"))
                 and status.get("phase") == "Running",
                 "live workload is not a fixed, active run-owned Pod")
        observed.add(pod)
        members = {}
        for label, spec_key, status_key in (
            ("APPLICATION", "containers", "containerStatuses"),
            ("INIT", "initContainers", "initContainerStatuses"),
        ):
            status_by_name = {entry["name"]: entry for entry in status.get(status_key, [])}
            declared = spec.get(spec_key, [])
            _require(len(status_by_name) == len(status.get(status_key, []))
                     and len(declared) == len(status_by_name)
                     and {entry["name"] for entry in declared} == set(status_by_name),
                     "Pod member and status inventory differ")
            for entry in declared:
                _require(entry.get("restartPolicy", "Never") == "Never"
                         and entry.get("restartPolicyRules", []) == [],
                         "fixed Pod member must not enable container restarts")
                name, image = entry["name"], entry["image"]
                installed = status_by_name[name]
                container_id = installed.get("containerID")
                _require(isinstance(container_id, str) and bool(container_id),
                         "runtime container identity unavailable")
                _require(matches_pinned_runtime_image(
                    image=image, runtime_image_id=installed.get("imageID"), node=spec.get("nodeName"),
                    node_uid=owner_images.node_uid if owner_images is not None else None,
                    pod_uid=uid, container_id=container_id, owner_images=owner_images,
                )
                         and type(installed.get("restartCount")) is int and installed["restartCount"] == 0,
                         "member incarnation or running image is not proven")
                if label == "INIT":
                    state = installed.get("state", {}).get("terminated", {})
                    _require(type(state.get("exitCode")) is int and state["exitCode"] == 0,
                             "init container has not completed successfully")
                else:
                    _require(isinstance(installed.get("state", {}).get("running"), dict),
                             "application container is not running")
                members[(label, name)] = image
                incarnations[(pod, label, name)] = (uid, installed["containerID"])
        _require(members == expected[pod], "live app/init member roster differs from pinned plan")
    _require(bool(expected) and observed == set(expected), "live fixed Pod roster is incomplete")
    return incarnations


def verify_immutable_projected_inputs(expected: dict[tuple[str, str], dict],
                                      live: Iterable[dict], namespace: str) -> dict[tuple[str, str], str]:
    """Verify exact immutable Secret/ConfigMap objects without returning their values.

    The renderer must enumerate and independently resolve every reference.
    PVCs, host paths, external materials and token projections require a
    separate owner implementation and are not admitted by this verifier.
    """
    installed = {}
    for item in live:
        metadata = item["metadata"]
        identity = item.get("kind"), metadata.get("name")
        uid = metadata.get("uid")
        _require(identity[0] in ("ConfigMap", "Secret") and item.get("apiVersion") == "v1"
                 and identity in expected and identity not in installed
                 and metadata.get("namespace") == namespace
                 and isinstance(uid, str) and bool(uid)
                 and not metadata.get("ownerReferences") and not metadata.get("deletionTimestamp")
                 and item.get("immutable") is True,
                 "input is not an immutable run-owned Secret or ConfigMap")
        keys = ("data", "binaryData", "type")
        current = {key: item[key] for key in keys if key in item}
        _require(current == expected[identity], "immutable input differs from pinned content")
        installed[identity] = uid
    _require(installed.keys() == expected.keys(), "immutable input roster is incomplete")
    return installed


def require_closed_mounts(live: Iterable[dict], pinned_inputs: set[tuple[str, str]]) -> None:
    """Refuse mounted inputs outside the closed immutable projection subset."""
    def require_source(kind: str, source: dict, name_key: str) -> None:
        _require(source.get("optional") is not True
                 and (kind, source.get(name_key)) in pinned_inputs,
                 "mount must use a required independently pinned input")

    for item in live:
        spec = item["spec"]
        volumes = set()
        for volume in spec.get("volumes", []):
            name = volume.get("name")
            sources = set(volume) - {"name"}
            _require(isinstance(name, str) and bool(name) and name not in volumes
                     and len(sources) == 1,
                     "mount volume name or source is ambiguous")
            volumes.add(name)
            source = next(iter(sources))
            if source == "secret":
                require_source("Secret", volume[source], "secretName")
            elif source == "configMap":
                require_source("ConfigMap", volume[source], "name")
            elif source == "projected":
                projected = volume[source].get("sources", [])
                _require(bool(projected), "empty mounted projection is unsupported")
                for projection in projected:
                    if projection.keys() == {"secret"}:
                        require_source("Secret", projection["secret"], "name")
                    elif projection.keys() == {"configMap"}:
                        require_source("ConfigMap", projection["configMap"], "name")
                    else:
                        raise FixtureCustodyUnavailable("mounted projection has an unowned source")
            else:
                raise FixtureCustodyUnavailable("mount backing requires a separate custody witness")
        for container in [*spec["containers"], *spec.get("initContainers", [])]:
            _require(not container.get("volumeDevices"), "raw volume devices are unsupported")
            for mount in container.get("volumeMounts", []):
                _require(mount.get("name") in volumes and mount.get("readOnly") is True
                         and mount.get("mountPropagation") in (None, "None"),
                         "mount must be a read-only independently pinned projection")
