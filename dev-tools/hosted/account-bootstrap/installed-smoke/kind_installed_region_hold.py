"""Qualify and serve first-region custody only from the active disposable installer."""

import json
import os
import subprocess
import sys
from contextlib import ExitStack, contextmanager
from hashlib import sha256
from threading import Event, Thread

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
            record, pin, bind_post_open_owner_read(require_current), diagnostic_scope="tcp-readiness",
        )
        # ACQUIRE and CLOSE both recheck custody around the Game Session directory read.
        with serve_coordination_during_play(
            endpoint, hold, exchange_seconds=20, wait_for_owner_completion=True,
        ):
            yield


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
                def require_current():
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

                complete_check = bind_post_open_owner_read(require_current)

                def require_served_current():
                    if window is not None and window.join("region", complete_check):
                        endpoint.require_current()
                        window.require_open()
                    else:
                        complete_check()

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
