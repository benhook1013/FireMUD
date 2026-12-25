"""Qualify and serve first-region custody only from the active disposable installer."""

import json
import os
import subprocess
import sys
from contextlib import ExitStack, contextmanager
from hashlib import sha256
from threading import Event, Lock, Thread

from kind_initial_account_barrier_owner import (
    provision_installed_capacity_evidence_budget,
    read_installed_original_new_receipt,
)
from kind_installation_hold import KindInstallationHold, publish_hold_digest
from kind_installed_actor_assignment import _read_owner, read_installed_fixture_actor
from kind_installed_region_incarnation import read_installed_region_observation
from kind_login_coordination_hold import private_coordination_socket, serve_coordination_during_play
from kind_native_backing import require, run
from kind_serial_hold import post_open_read_seconds
from kind_smoke_scope import RetainedPod

_PROFILE = "firemud-installed-kind-fresh-region/v1"
_REGISTRY = "installed-kind-region-admission-scripts/v1"


def _encode(value):
    return json.dumps(value, sort_keys=True, separators=(",", ":"), ensure_ascii=True).encode("ascii")


def _digest(value):
    return sha256(_encode(value)).hexdigest()


def _requested_region(scope, actor_grant, actor):
    target = actor_grant["expectedTarget"]
    region = _read_owner(
        scope, "world_management_service", """SELECT to_json(ri.operational_region_id)
        FROM world_management_service.character_location cl
        JOIN world_management_service.room_instance r
          ON r.room_instance_row_id = cl.runtime_room_instance_id
        JOIN world_management_service.region_instance ri ON ri.id = r.region_instance_id
        WHERE cl.canonical_tenant_id = :'tenant'::uuid AND cl.canonical_game_instance_id = :'game'::uuid
            AND cl.character_id = :'character'::uuid AND cl.entity_assignment_operation_id = :'assignment'::uuid
            AND cl.initial_location_operation_id = :'placement'::uuid
            AND cl.canonical_account_id = :'account'::uuid
            AND cl.runtime_room_instance_id = cl.initial_runtime_room_instance_id;""",
        post_open_read_seconds(8), tenant=target["canonicalTenantUuid"], game=target["gameInstanceId"],
        character=actor["actor"]["characterUuid"], assignment=actor["assignmentUuid"],
        placement=actor["location"]["operationId"], account=actor_grant["canonicalAccountUuid"],
    )
    ids = target["canonicalTenantUuid"], target["gameInstanceId"], region
    return dict(zip(
        ("tenantId", "gameInstanceId", "regionId", "tenantRegionTag"),
        (*ids, "r1-" + "-".join(item.replace("-", "") for item in ids)),
        strict=True,
    ))


def _require_recovery_workers_absent(backing):
    jobs = json.loads(run(backing.kube + ["get", "jobs,cronjobs", "-o", "json"], timeout=post_open_read_seconds(8)))
    require(jobs.get("items") == [], "Installed region scope contains a recovery-capable job")


def _record(scope, requested, observed):
    require(
        all(value == "none" for _, value in (*observed.coordination_key_types, *observed.cache_key_types))
        and all(value is False for _, value in observed.durable_work)
        and len(observed.redis_recovery_exclusion) == 2,
        "Installed region initialization requires clean native work custody and effective reset exclusion",
    )
    current = observed.coordination
    target = current.deployment_evidence(_REGISTRY)
    deployment = {
        "scope": requested, "profile": _PROFILE, "cluster": scope.name,
        "namespaceUid": scope.namespace_uid, "nodeUid": scope.node_uid, "target": target,
        "postgresGenesis": observed.postgres_genesis, "redisAofProbe": current.durable_probe_digest,
        "cacheProcess": observed.cache_process, "worldPlacement": observed.world_region,
    }
    stable = {
        "schema": "firemud.gs.region-stable-incarnation/v1", "scope": requested,
        "attestorBinding": "firemud-kind-first-region:" + scope.name,
        "acceptedAttestationDigest": _digest(deployment),
        "targetDeploymentEvidence": target,
        "coordOpsRoAclDigest": current.ops_acl_digest.removeprefix("sha256:"),
        "coordRedisConfigObservedDigest": current.observed_config_digest.removeprefix("sha256:"),
    }
    qualification = {
        "scope": requested, "stableIncarnationDigest": _digest(stable),
        "qualifiedNonResetProfile": True, "qualifiedNonResetProfileId": _PROFILE,
        "qualifiedNonResetProfileEvidenceDigest": _digest(deployment),
        "recoveryInactive": True,
        "recoveryInactiveEvidenceDigest": _digest(
            (scope.node_uid, current.generation, observed.redis_recovery_exclusion, observed.postgres_genesis)
        ),
        "noUnfinishedPriorWork": True,
        "noUnfinishedPriorWorkEvidenceDigest": _digest(
            (observed.durable_work, observed.coordination_key_types, observed.cache_process, observed.cache_key_types)
        ),
    }
    return _encode({**stable, "qualifiedNonResetProfile": True, "timelineInitializationQualification": qualification})


def _require_current_work(initial, live, *, released):
    """Repeat clean-work checks without treating PLAY's own three region keys as legacy work."""
    require(
        live.cache_key_types == initial.cache_key_types
        and all(value == "none" for _, value in live.cache_key_types)
        and live.durable_work == initial.durable_work
        and all(value is False for _, value in live.durable_work),
        "Installed region currentness found legacy or durable work",
    )
    # Native readback names the exact region meta, executor lease and selected actor binding,
    # in that order. Only these keys may change after publication; the Game Session
    # owner scripts independently verify their actual contents and lease validity.
    require(
        len(live.coordination_key_types) == 3
        and tuple(key for key, _ in live.coordination_key_types)
        == tuple(key for key, _ in initial.coordination_key_types),
        "Installed region currentness changed its scoped Coordination keys",
    )
    meta, lease, binding = (value for _, value in live.coordination_key_types)
    if not released:
        require((meta, lease, binding) == ("none", "none", "none"),
                "Installed region found work before its qualification was released")
        return
    require(
        meta in ("none", "hash") and lease in ("none", "string") and binding in ("none", "hash")
        and (meta == "hash" or (lease == "none" and binding == "none")),
        "Installed region currentness found unexpected Coordination work",
    )


class _RegionWindowQualification:
    """Use the pre-PLAY check once; any subsequent generation needs its own complete check."""

    def __init__(self, window, complete_check, local_check):
        self.window = window
        self.complete_check = complete_check
        self.local_check = local_check
        self.qualified_generation = None
        self.lock = Lock()

    def __call__(self):
        with self.lock:
            generation = self.window.open_generation() if self.window is not None else None
            if generation is None:
                self.complete_check()
                return
            if self.qualified_generation not in (None, generation):
                self.complete_check()
            # Remember the checked generation even if joining or local verification fails.
            # A later answer may not treat that older check as its first qualification.
            self.qualified_generation = generation
            require(
                self.window.join("region", self.complete_check, generation=generation),
                "The PLAY check window changed during region qualification",
            )
            self.local_check()
            self.window.require_open(generation=generation)


class _ReadinessCheck:
    """Check fully around the first readiness answer, then only this owner's private socket.

    TCP Proxy asks again a second after every answer for as long as the player is
    connected. Readiness admits no one, PLAY's own owners check custody again, and the
    complete check runs once more when the hold ends. Repeating it per poll only takes
    CPU from the PLAY being timed.
    """

    def __init__(self, complete_check, local_check):
        self.complete_check = complete_check
        self.local_check = local_check
        self.complete_checks = 0

    def __call__(self):
        # One exchange asks twice: before its answer and on CLOSE.
        if self.complete_checks < 2:
            self.complete_check()
            self.complete_checks += 1
        else:
            self.local_check()


@contextmanager
def _serve_tcp_readiness(scope, backing, owner, directory, require_custody):
    from kind_serial_hold import bind_post_open_owner_read

    directory.mkdir(mode=0o700)
    evidence = json.loads((scope.root / "authored-source-owner-receipt.json").read_bytes())["sourceEvidence"]
    selector = f"{evidence['tenantSlug']}/{evidence['worldSlug']}"
    role = json.loads((scope.root / "game-session/final-admission-runtime-role.json").read_bytes())
    postgres = json.loads((scope.root / "postgres-installation-receipt.json").read_bytes())
    require(
        role == {
            "postgresPodUid": postgres["podUid"], "role": "game_session_fixture_final_admission",
            "legacyDisposition": "VERIFIED",
        },
        "Installed TCP readiness requires the exact final-admission database role",
    )
    record = _encode({
        "schema": "firemud.installed-fixture-tcp-readiness/v1", "runId": scope.name,
        "selector": selector,
    })
    pin = "sha256:" + sha256(record).hexdigest()
    with private_coordination_socket(directory / "coordination.sock") as endpoint:
        def require_current():
            endpoint.require_current()
            require_custody()
            owner.require_exclusion()
            backing.check_pod("postgres", postgres["podUid"], postgres["image"])

        owner.read_verified_current()
        require_current()
        endpoint.publish_digest(pin)
        hold = KindInstallationHold(
            record, pin,
            _ReadinessCheck(bind_post_open_owner_read(require_current), endpoint.require_current),
            diagnostic_scope="tcp-readiness",
        )
        with serve_coordination_during_play(
            endpoint, hold, exchange_seconds=20, wait_for_owner_completion=True,
        ):
            yield
        require_current()


def _await_placed_actor(scope, actor_grant, stop):
    """Return the JOIN placement, so region facts can be read before an admission lease exists."""
    while not stop.is_set():
        try:
            return read_installed_fixture_actor(scope, actor_grant, post_open_read_seconds)
        except RuntimeError:
            stop.wait(0.25)
    return None


def _await_installed_provisional(scope, actor_grant, require_custody, stop):
    def read_candidate():
        actor = read_installed_fixture_actor(scope, actor_grant, post_open_read_seconds)
        provisional = read_installed_original_new_receipt(scope, actor_grant, actor, post_open_read_seconds(8))
        return actor, provisional

    while not stop.is_set():
        try:
            signal = read_candidate()
        except RuntimeError:
            if stop.wait(0.25):
                return None
            continue
        if stop.is_set():
            return None
        # The polling result is only a signal. Qualify the same exact candidate under
        # fresh custody before any region proof or capacity write can use it.
        require_custody()
        if stop.is_set():
            return None
        current = read_candidate()
        require(current == signal, "Installed original candidate changed before region qualification")
        return None if stop.is_set() else current[0]
    return None


@contextmanager
def serve_installed_region_hold(scope, actor_grant, backing, owner, repo, require_custody, *, window=None):
    """Read one placed region in full, then release it only for the real provisional candidate."""
    from kind_serial_hold import bind_post_open_owner_read, post_open_read_deadline

    require(post_open_read_deadline() is not None, "Installed region hold requires its bounded post-OPEN receiver")
    require_custody()
    require(owner.read_installed_region_custody is not None, "Installed region custody is unavailable")
    retained_cache = RetainedPod.read(scope, "redis-cache", cap_timeout=post_open_read_seconds)
    directory = scope.root / "coordination-hold/region"
    directory.mkdir(mode=0o700)
    stop = Event()
    failures = []

    def serve():
        try:
            actor = _await_placed_actor(scope, actor_grant, stop)
            if actor is None or stop.is_set():
                return
            require_custody()
            if stop.is_set():
                return
            requested = _requested_region(scope, actor_grant, actor)
            if stop.is_set():
                return
            _require_recovery_workers_absent(backing)
            if stop.is_set():
                return
            observed = read_installed_region_observation(
                scope, backing, owner, actor_grant, requested, retained_cache=retained_cache,
                repo=repo, require_custody=require_custody, deadline_seconds=post_open_read_seconds,
            )
            if stop.is_set():
                return
            record = _record(scope, requested, observed)
            pin = "sha256:" + sha256(record).hexdigest()
            with private_coordination_socket(directory / "coordination.sock") as endpoint:
                released = Event()

                def require_current():
                    released_at_start = released.is_set()
                    endpoint.require_current()
                    require_custody()
                    _require_recovery_workers_absent(backing)
                    live = read_installed_region_observation(
                        scope, backing, owner, actor_grant, requested, retained_cache=retained_cache,
                        repo=repo, require_custody=require_custody, deadline_seconds=post_open_read_seconds,
                    )
                    require(
                        live.postgres_genesis == observed.postgres_genesis
                        and live.coordination == observed.coordination
                        and live.world_region == observed.world_region
                        and live.cache_process == observed.cache_process
                        and live.redis_recovery_exclusion == observed.redis_recovery_exclusion,
                        "Installed sealed region currentness changed",
                    )
                    _require_current_work(observed, live, released=released_at_start)

                complete_check = bind_post_open_owner_read(require_current)
                require_served_current = _RegionWindowQualification(
                    window, complete_check, endpoint.require_current,
                )

                # PLAY waits for this marker before it opens a window or asks for its lease.
                if stop.is_set():
                    return
                publish_hold_digest(directory / "prepared", pin)
                provisional = _await_installed_provisional(scope, actor_grant, require_served_current, stop)
                if provisional is None or stop.is_set():
                    return
                require(provisional == actor, "Installed actor changed after its region was read")
                provision_installed_capacity_evidence_budget(
                    scope, backing, actor_grant, actor, require_served_current, post_open_read_seconds,
                )
                if stop.is_set():
                    return
                require_served_current()
                if stop.is_set():
                    return
                # From the first possible publication onward, the region scripts may create
                # their exact three keys. A prepublication currentness check must still be clean.
                released.set()
                endpoint.publish_digest(pin)
                hold = KindInstallationHold(record, pin, bind_post_open_owner_read(require_served_current))
                with serve_coordination_during_play(
                    endpoint, hold, exchange_seconds=12, wait_for_owner_completion=True,
                ):
                    stop.wait(post_open_read_seconds(450))
        except (OSError, RuntimeError, ValueError) as failure:
            failures.append(failure)

    bounded_serve = bind_post_open_owner_read(serve)

    def run_bound():
        try:
            bounded_serve()
        except (OSError, RuntimeError, ValueError, subprocess.SubprocessError) as failure:
            failures.append(failure)

    worker = Thread(target=run_bound, name="installed-region-owner", daemon=True)
    with ExitStack() as context:
        if os.environ.get("FIREMUD_SMOKE_INSTALLED_POSITIVE_TRANSPORT") == "telnet":
            context.enter_context(_serve_tcp_readiness(scope, backing, owner, directory / "readiness", require_custody))
        worker.start()
        try:
            yield
        finally:
            stop.set()
            # Cleanup must still join after the post-OPEN receiver has stopped or expired.
            failure = sys.exc_info()[1]
            worker.join(10)
            if worker.is_alive():
                # This is a diagnostic threshold, not permission to abandon
                # custody. All active owner calls inherit the original post-OPEN
                # deadline; no new phase starts once the stop is observed.
                worker.join()
                message = "Installed region owner did not release its scoped wait"
                if failure is not None:
                    failure.add_note(message)
                else:
                    require(False, message)
    if failures:
        raise RuntimeError("Installed first-region owner refused its current native qualification") from failures[0]
